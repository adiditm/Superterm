use crate::core::ssh::{ActiveSshSession, SshEvent};
use crate::core::vault::TunnelConfig;
use parking_lot::Mutex;
use std::collections::HashMap;
use std::net::{Ipv4Addr, Ipv6Addr};
use std::sync::atomic::{AtomicU64, AtomicU8, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{copy_bidirectional, AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use tokio::sync::mpsc;

/// Hard ceiling on how long a single `channel_open_direct_tcpip` may take.
///
/// russh's `wait_channel_confirmation` awaits the server's reply with no
/// timeout of its own and only gives up when the session task has fully died.
/// On a half-open TCP connection (NAT dropped the flow, peer rebooted, laptop
/// slept) that task is still alive waiting on a read, so the await never
/// returns. Without this bound the lock below would be held forever and every
/// later connection through the tunnel would queue behind it until the app was
/// restarted.
const CHANNEL_OPEN_TIMEOUT: Duration = Duration::from_secs(10);

/// Most channel opens that may be in flight at once for one tunnel.
///
/// A target that black-holes connections produces one stuck open per client
/// retry, and each of those holds a read guard until the session notices the
/// transport is gone. Refuse past this point instead of piling them up.
const MAX_PENDING_OPENS: usize = 32;

/// Why a direct-tcpip channel could not be opened.
enum OpenError {
    /// The server answered, and said no.
    Refused(russh::Error),
    /// The server never answered within `CHANNEL_OPEN_TIMEOUT`.
    TimedOut,
    /// Too many opens are already stuck waiting for this tunnel.
    TooManyPending,
}

/// Turn a channel-open error into something a human can act on.
fn describe_open_error(e: &russh::Error) -> String {
    match e {
        russh::Error::ChannelOpenFailure(reason) => match reason {
            russh::ChannelOpenFailure::AdministrativelyProhibited => {
                "administratively prohibited (check AllowTcpForwarding / PermitOpen on the SSH server)".to_string()
            }
            russh::ChannelOpenFailure::ConnectFailed => {
                "connect failed (the SSH server could not reach the target)".to_string()
            }
            russh::ChannelOpenFailure::ResourceShortage => {
                "resource shortage on the SSH server".to_string()
            }
            russh::ChannelOpenFailure::UnknownChannelType => "unknown channel type".to_string(),
            russh::ChannelOpenFailure::Unknown => "unspecified reason".to_string(),
        },
        russh::Error::Disconnect => "SSH session disconnected".to_string(),
        other => format!("{:?}", other),
    }
}

/// Open a direct-tcpip channel, giving up after `CHANNEL_OPEN_TIMEOUT`.
///
/// Dropping a pending `channel_open_direct_tcpip` future is NOT a cancel.
/// russh has already put CHANNEL_OPEN on the wire, and it only drops a channel
/// from its table when the server sends CHANNEL_CLOSE or CHANNEL_OPEN_FAILURE.
/// Walk away from the future and a confirmation that lands afterwards leaves
/// the channel open on both ends for good -- and with it the TCP connection
/// the server made to the target. Enough of those and the target starts
/// turning new connections away, which comes back as ChannelOpenFailure on
/// every later attempt.
///
/// So the future is never dropped: it runs in its own task, and if the channel
/// does turn up late, a second task closes it properly. `read_owned` is what
/// lets the guard outlive this call.
async fn open_direct_tcpip(
    session: &Arc<ActiveSshSession>,
    pending: &Arc<AtomicUsize>,
    host: String,
    port: u32,
) -> Result<russh::Channel<russh::client::Msg>, OpenError> {
    if pending.load(Ordering::Relaxed) >= MAX_PENDING_OPENS {
        return Err(OpenError::TooManyPending);
    }
    pending.fetch_add(1, Ordering::Relaxed);

    let handle = session.ssh_handle.clone();
    let counter = pending.clone();
    let mut task = tokio::spawn(async move {
        let guard = handle.read_owned().await;
        let res = guard
            .channel_open_direct_tcpip(host, port, "127.0.0.1", 0)
            .await;
        counter.fetch_sub(1, Ordering::Relaxed);
        res
    });

    match tokio::time::timeout(CHANNEL_OPEN_TIMEOUT, &mut task).await {
        Ok(Ok(Ok(channel))) => Ok(channel),
        Ok(Ok(Err(e))) => Err(OpenError::Refused(e)),
        // The task itself died; treat it as a dead session rather than panic.
        Ok(Err(_)) => Err(OpenError::Refused(russh::Error::Disconnect)),
        Err(_) => {
            tokio::spawn(async move {
                if let Ok(Ok(channel)) = task.await {
                    let _ = channel.close().await;
                }
            });
            Err(OpenError::TimedOut)
        }
    }
}

/// Cooldown window for identical per-connection tunnel error messages so a
/// retrying client cannot flood the host's terminal scrollback while idle.
const TUNNEL_ERR_THROTTLE: Duration = Duration::from_secs(60);

struct TunnelLogEntry {
    last_logged: Instant,
    suppressed: u64,
}

/// Cloneable log sink, so each spawned per-connection task can report its own
/// failures instead of dropping the socket silently.
#[derive(Clone)]
struct TunnelLogger {
    host_id: String,
    tx_events: mpsc::UnboundedSender<SshEvent>,
    egui_ctx: eframe::egui::Context,
    throttle: Arc<Mutex<HashMap<String, TunnelLogEntry>>>,
}

impl TunnelLogger {
    fn new(
        host_id: String,
        tx_events: mpsc::UnboundedSender<SshEvent>,
        egui_ctx: eframe::egui::Context,
    ) -> Self {
        Self {
            host_id,
            tx_events,
            egui_ctx,
            throttle: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    fn log(&self, message: String) {
        let _ = self.tx_events.send(SshEvent::TunnelLog {
            host_id: self.host_id.clone(),
            message,
        });
        self.egui_ctx.request_repaint();
    }

    /// Emit at most once per `TUNNEL_ERR_THROTTLE` for an identical `key`,
    /// folding any suppressed repeats into the next message once the window elapses.
    fn log_throttled(&self, key: String, message: String) {
        let now = Instant::now();
        let emit_msg = {
            let mut map = self.throttle.lock();
            if map.len() > 64 {
                map.retain(|_, v| now.duration_since(v.last_logged) < TUNNEL_ERR_THROTTLE * 5);
            }
            match map.get_mut(&key) {
                Some(entry) if now.duration_since(entry.last_logged) < TUNNEL_ERR_THROTTLE => {
                    entry.suppressed = entry.suppressed.saturating_add(1);
                    None
                }
                Some(entry) => {
                    let suppressed = entry.suppressed;
                    entry.last_logged = now;
                    entry.suppressed = 0;
                    if suppressed > 0 {
                        Some(format!("{} (repeated {} more times)", message, suppressed))
                    } else {
                        Some(message)
                    }
                }
                None => {
                    map.insert(
                        key,
                        TunnelLogEntry {
                            last_logged: now,
                            suppressed: 0,
                        },
                    );
                    Some(message)
                }
            }
        };

        if let Some(msg) = emit_msg {
            self.log(msg);
        }
    }
}

/// What a spawned tunnel has managed to do so far.
///
/// `spawn_tunnel` has to hand a handle back before the listener is bound --
/// binding happens inside the task -- so the caller cannot tell a working
/// tunnel from one that lost a port race without asking.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum TunnelState {
    /// Spawned, not yet listening (or forwarding, for a remote tunnel).
    Starting,
    /// Bound and serving.
    Live,
    /// Gave up: the port was taken, or the server refused the forward.
    Failed,
}

impl TunnelState {
    fn from_u8(v: u8) -> Self {
        match v {
            1 => TunnelState::Live,
            2 => TunnelState::Failed,
            _ => TunnelState::Starting,
        }
    }
}

pub struct TunnelRuntimeHandle {
    #[allow(dead_code)]
    pub tunnel_id: String,
    pub bytes_counter: Arc<AtomicU64>,
    pub abort_tx: tokio::sync::watch::Sender<bool>,
    state: Arc<AtomicU8>,
}

impl TunnelRuntimeHandle {
    pub fn stop(&self) {
        let _ = self.abort_tx.send(true);
    }

    /// Whether the tunnel actually came up. A `Failed` tunnel is not listening
    /// and never will be; it must not be shown or counted as live.
    pub fn state(&self) -> TunnelState {
        TunnelState::from_u8(self.state.load(Ordering::Relaxed))
    }

    pub fn bytes_transferred(&self) -> u64 {
        self.bytes_counter.load(Ordering::Relaxed)
    }
}

pub fn spawn_tunnel(
    rt: &tokio::runtime::Handle,
    session: Arc<ActiveSshSession>,
    config: TunnelConfig,
    tx_events: mpsc::UnboundedSender<SshEvent>,
    egui_ctx: eframe::egui::Context,
) -> TunnelRuntimeHandle {
    let bytes_counter = Arc::new(AtomicU64::new(0));
    let (abort_tx, mut abort_rx) = tokio::sync::watch::channel(false);

    let tunnel_id = config.id.clone();
    let host_id = session.host_id.clone();
    let counter_clone = bytes_counter.clone();
    // Opens still waiting for the server, shared by every connection this
    // tunnel accepts, so a dead target cannot pile them up without bound.
    let pending_opens = Arc::new(AtomicUsize::new(0));
    let state = Arc::new(AtomicU8::new(TunnelState::Starting as u8));
    let task_state = state.clone();

    let logger = TunnelLogger::new(host_id, tx_events, egui_ctx);

    rt.spawn(async move {
        let emit_log = |msg: String| logger.log(msg);

        match config.tunnel_type.as_str() {
            "local" => {
                let bind_addr = format!("{}:{}", config.bind_host, config.bind_port);
                let remote_host = config.remote_host.unwrap_or_else(|| "127.0.0.1".to_string());
                let remote_port = config.remote_port.unwrap_or(3306) as u32;

                let listener = match TcpListener::bind(&bind_addr).await {
                    Ok(l) => l,
                    Err(e) => {
                        emit_log(format!("[!] Failed to bind Local Tunnel {}: {}", bind_addr, e));
                        task_state.store(TunnelState::Failed as u8, Ordering::Relaxed);
                        return;
                    }
                };
                task_state.store(TunnelState::Live as u8, Ordering::Relaxed);
                emit_log(format!(
                    "[*] Local Tunnel ACTIVE: {} -> {}:{}",
                    bind_addr, remote_host, remote_port
                ));

                loop {
                    tokio::select! {
                        // Err means the handle was dropped without stop(). Treat it
                        // as a stop: ignoring it would spin this loop at full speed
                        // forever, and the listener would keep the port.
                        changed = abort_rx.changed() => {
                            if changed.is_err() || *abort_rx.borrow() {
                                emit_log(format!("[*] Local Tunnel STOPPED & connections closed: {}", bind_addr));
                                break;
                            }
                        }
                        accept_res = listener.accept() => {
                            if let Ok((mut local_stream, _)) = accept_res {
                                let sess = session.clone();
                                let r_host = remote_host.clone();
                                let bytes_cnt = counter_clone.clone();
                                let mut child_abort = abort_rx.clone();
                                let child_logger = logger.clone();
                                let bind_for_log = bind_addr.clone();
                                let child_pending = pending_opens.clone();
                                tokio::spawn(async move {
                                    let child_log = |key: String, m: String| child_logger.log_throttled(key, m);
                                    if *child_abort.borrow() {
                                        let _ = local_stream.shutdown().await;
                                        return;
                                    }
                                    match open_direct_tcpip(&sess, &child_pending, r_host.clone(), remote_port).await {
                                        Ok(channel) => {
                                            let mut ssh_stream = channel.into_stream();
                                            tokio::select! {
                                                _ = child_abort.changed() => {
                                                    let _ = local_stream.shutdown().await;
                                                }
                                                res = copy_bidirectional(&mut local_stream, &mut ssh_stream) => {
                                                    if let Ok((tx, rx)) = res {
                                                        bytes_cnt.fetch_add(tx + rx, Ordering::Relaxed);
                                                    }
                                                }
                                            }
                                            // Close the SSH side whichever way the copy ended:
                                            // russh only drops the channel once the server
                                            // closes it, and the server waits for our EOF first.
                                            let _ = ssh_stream.shutdown().await;
                                        }
                                        Err(OpenError::Refused(e)) => {
                                            let msg = format!(
                                                "[!] Tunnel {}: {}:{} refused \u{2014} {}",
                                                bind_for_log, r_host, remote_port, describe_open_error(&e)
                                            );
                                            child_log(msg.clone(), msg);
                                            let _ = local_stream.shutdown().await;
                                        }
                                        Err(OpenError::TimedOut) => {
                                            let msg = format!(
                                                "[!] Tunnel {}: timed out after {}s opening channel to {}:{} \u{2014} SSH session looks dead",
                                                bind_for_log, CHANNEL_OPEN_TIMEOUT.as_secs(), r_host, remote_port
                                            );
                                            child_log(msg.clone(), msg);
                                            let _ = local_stream.shutdown().await;
                                        }
                                        Err(OpenError::TooManyPending) => {
                                            let msg = format!(
                                                "[!] Tunnel {}: {} opens to {}:{} already stuck; refusing new connections until they clear",
                                                bind_for_log, MAX_PENDING_OPENS, r_host, remote_port
                                            );
                                            child_log(msg.clone(), msg);
                                            let _ = local_stream.shutdown().await;
                                        }
                                    }
                                });
                            }
                        }
                    }
                }
            }
            "dynamic" => {
                let bind_addr = format!("{}:{}", config.bind_host, config.bind_port);
                let listener = match TcpListener::bind(&bind_addr).await {
                    Ok(l) => l,
                    Err(e) => {
                        emit_log(format!("[!] Failed to bind SOCKS5 Proxy {}: {}", bind_addr, e));
                        task_state.store(TunnelState::Failed as u8, Ordering::Relaxed);
                        return;
                    }
                };
                task_state.store(TunnelState::Live as u8, Ordering::Relaxed);
                emit_log(format!("[*] Dynamic SOCKS5 Proxy ACTIVE on {}", bind_addr));

                loop {
                    tokio::select! {
                        // See the local tunnel above: Err is a dropped sender.
                        changed = abort_rx.changed() => {
                            if changed.is_err() || *abort_rx.borrow() {
                                emit_log(format!("[*] Dynamic SOCKS5 Proxy STOPPED & connections closed: {}", bind_addr));
                                break;
                            }
                        }
                        accept_res = listener.accept() => {
                            if let Ok((mut socket, _)) = accept_res {
                                let sess = session.clone();
                                let bytes_cnt = counter_clone.clone();
                                let mut child_abort = abort_rx.clone();
                                let child_logger = logger.clone();
                                let child_pending = pending_opens.clone();
                                tokio::spawn(async move {
                                    if *child_abort.borrow() {
                                        let _ = socket.shutdown().await;
                                        return;
                                    }
                                    let _ = handle_socks5_client(
                                        &mut socket,
                                        sess,
                                        bytes_cnt,
                                        &mut child_abort,
                                        &child_logger,
                                        &child_pending,
                                    )
                                    .await;
                                    let _ = socket.shutdown().await;
                                });
                            }
                        }
                    }
                }
            }
            "remote" => {
                let bind_host = config.bind_host.clone();
                let bind_port = config.bind_port as u32;
                let remote_host = config.remote_host.unwrap_or_else(|| "127.0.0.1".to_string());
                let remote_port = config.remote_port.unwrap_or(3000);

                {
                    let mut map = session.remote_forwards.lock();
                    map.insert(bind_port, (remote_host.clone(), remote_port, abort_rx.clone()));
                }

                // write(): tcpip_forward is the one call here that needs &mut self.
                let fwd_res = {
                    let mut guard = session.ssh_handle.write().await;
                    match tokio::time::timeout(
                        CHANNEL_OPEN_TIMEOUT,
                        guard.tcpip_forward(bind_host.clone(), bind_port),
                    )
                    .await
                    {
                        Ok(r) => r,
                        Err(_) => Err(russh::Error::Disconnect),
                    }
                };

                match fwd_res {
                    Ok(_) => {
                        task_state.store(TunnelState::Live as u8, Ordering::Relaxed);
                        emit_log(format!(
                            "[*] Remote Tunnel ACTIVE: {}:{} -> {}:{}",
                            bind_host, bind_port, remote_host, remote_port
                        ));
                    }
                    Err(e) => {
                        emit_log(format!("[!] Failed to start Remote Forward {}:{}: {:?}", bind_host, bind_port, e));
                        // Drop the routing entry again, or a later forward on the
                        // same port would be handed this dead tunnel's target.
                        session.remote_forwards.lock().remove(&bind_port);
                        task_state.store(TunnelState::Failed as u8, Ordering::Relaxed);
                        return;
                    }
                }

                let _ = abort_rx.changed().await;
                {
                    let guard = session.ssh_handle.read().await;
                    let _ = tokio::time::timeout(
                        CHANNEL_OPEN_TIMEOUT,
                        guard.cancel_tcpip_forward(bind_host.clone(), bind_port),
                    )
                    .await;
                }
                {
                    let mut map = session.remote_forwards.lock();
                    map.remove(&bind_port);
                }
                emit_log(format!("[*] Remote Tunnel STOPPED & connections closed: {}:{}", bind_host, bind_port));
            }
            _ => {}
        }
    });

    TunnelRuntimeHandle {
        tunnel_id,
        bytes_counter,
        abort_tx,
        state,
    }
}

async fn handle_socks5_client(
    socket: &mut tokio::net::TcpStream,
    session: Arc<ActiveSshSession>,
    bytes_cnt: Arc<AtomicU64>,
    child_abort: &mut tokio::sync::watch::Receiver<bool>,
    logger: &TunnelLogger,
    pending: &Arc<AtomicUsize>,
) -> anyhow::Result<()> {
    let log = |key: String, m: String| logger.log_throttled(key, m);
    // 1. Greeting: VER, NMETHODS, METHODS
    let mut header = [0u8; 2];
    socket.read_exact(&mut header).await?;
    if header[0] != 0x05 {
        return Ok(());
    }
    let n_methods = header[1] as usize;
    let mut methods = vec![0u8; n_methods];
    socket.read_exact(&mut methods).await?;

    // Reply: VER=5, METHOD=0 (NO AUTH)
    socket.write_all(&[0x05, 0x00]).await?;

    // 2. Request: VER, CMD, RSV, ATYP
    let mut req = [0u8; 4];
    socket.read_exact(&mut req).await?;
    if req[0] != 0x05 || req[1] != 0x01 {
        socket.write_all(&[0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;
        return Ok(());
    }

    let target_host = match req[3] {
        0x01 => {
            let mut ip = [0u8; 4];
            socket.read_exact(&mut ip).await?;
            Ipv4Addr::from(ip).to_string()
        }
        0x03 => {
            let len = socket.read_u8().await? as usize;
            let mut domain = vec![0u8; len];
            socket.read_exact(&mut domain).await?;
            String::from_utf8_lossy(&domain).to_string()
        }
        0x04 => {
            let mut ip = [0u8; 16];
            socket.read_exact(&mut ip).await?;
            Ipv6Addr::from(ip).to_string()
        }
        _ => return Ok(()),
    };

    let target_port = socket.read_u16().await? as u32;

    // 3. Open SSH direct-tcpip channel to target
    match open_direct_tcpip(&session, pending, target_host.clone(), target_port).await {
        Ok(channel) => {
            socket.write_all(&[0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await?;
            let mut ssh_stream = channel.into_stream();
            tokio::select! {
                _ = child_abort.changed() => {
                    let _ = socket.shutdown().await;
                }
                res = copy_bidirectional(socket, &mut ssh_stream) => {
                    if let Ok((tx, rx)) = res {
                        bytes_cnt.fetch_add(tx + rx, Ordering::Relaxed);
                    }
                }
            }
            // Close the SSH side whichever way the copy ended, so the server
            // tears its end of the channel down instead of holding the
            // forwarded connection open.
            let _ = ssh_stream.shutdown().await;
        }
        Err(OpenError::Refused(e)) => {
            let msg = format!(
                "[!] SOCKS5: {}:{} refused \u{2014} {}",
                target_host, target_port, describe_open_error(&e)
            );
            log(msg.clone(), msg);
            // 0x05 = connection refused by destination host
            let _ = socket.write_all(&[0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await;
        }
        Err(OpenError::TimedOut) => {
            let msg = format!(
                "[!] SOCKS5: timed out after {}s opening channel to {}:{} \u{2014} SSH session looks dead",
                CHANNEL_OPEN_TIMEOUT.as_secs(),
                target_host,
                target_port
            );
            log(msg.clone(), msg);
            // 0x04 = host unreachable
            let _ = socket.write_all(&[0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await;
        }
        Err(OpenError::TooManyPending) => {
            let msg = format!(
                "[!] SOCKS5: {} opens already stuck on this proxy; refusing new connections until they clear",
                MAX_PENDING_OPENS
            );
            log(msg.clone(), msg);
            // 0x04 = host unreachable
            let _ = socket.write_all(&[0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0]).await;
        }
    }
    Ok(())
}
