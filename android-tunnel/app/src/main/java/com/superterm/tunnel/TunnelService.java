package com.superterm.tunnel;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;

import com.jcraft.jsch.ChannelShell;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class TunnelService extends Service {

    public enum Status {
        STOPPED,
        CONNECTING,
        LIVE,
        ERROR
    }

    public static class ConnState {
        public volatile Status status = Status.STOPPED;
        public volatile String message = "";
        public volatile Session session;
        public volatile boolean stopRequested = false;
        public volatile int bindPort = 0;
        public volatile String tunnelType = "";
        public volatile String tunnelName = "";
    }

    public interface Listener {
        void onStateChanged();
        void onHostConnected(TunnelModels.HostProfile profile);
    }

    public interface ShellListener {
        void onOutput(String text);
        void onClosed(String reason);
    }

    public static class ShellHandle {
        private final ChannelShell channel;
        private final OutputStream out;
        private final ExecutorService executor;
        private volatile boolean closed = false;

        ShellHandle(ChannelShell channel, OutputStream out, ExecutorService executor) {
            this.channel = channel;
            this.out = out;
            this.executor = executor;
        }

        public void write(final byte[] bytes) {
            if (closed || bytes == null) return;
            executor.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        out.write(bytes);
                        out.flush();
                    } catch (Throwable ignored) {
                    }
                }
            });
        }

        public void resize(final int cols, final int rows, final int wPx, final int hPx) {
            if (closed) return;
            executor.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        channel.setPtySize(cols, rows, wPx, hPx);
                    } catch (Throwable ignored) {
                    }
                }
            });
        }

        public void close() {
            closed = true;
            executor.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        channel.disconnect();
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
    }

    private static final int NOTIF_ID = 1001;
    private static final String CHANNEL_ID = "superterm_tunnel";
    private static final int MAX_LOGS = 200;

    private final IBinder binder = new LocalBinder();
    private final Map<String, ConnState> hostStates = new ConcurrentHashMap<>();
    private final Map<String, ConnState> tunnelStates = new ConcurrentHashMap<>();
    private final List<String> logs = Collections.synchronizedList(new ArrayList<String>());
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private volatile Listener listener;

    public class LocalBinder extends Binder {
        public TunnelService getService() {
            return TunnelService.this;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        updateNotification();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopAll();
        executor.shutdownNow();
        super.onDestroy();
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public ConnState getHostState(String profileId) {
        ConnState st = hostStates.get(profileId);
        return st != null ? st : new ConnState();
    }

    public ConnState getTunnelState(String key) {
        ConnState st = tunnelStates.get(key);
        return st != null ? st : new ConnState();
    }

    public int getLiveTunnelCount() {
        int count = 0;
        for (ConnState st : tunnelStates.values()) {
            if (st.status == Status.LIVE) count++;
        }
        return count;
    }

    public int getLiveHostCount() {
        int count = 0;
        for (ConnState st : hostStates.values()) {
            if (st.status == Status.LIVE) count++;
        }
        return count;
    }

    public java.util.List<TunnelModels.TunnelConfig> getLiveLocalTunnels() {
        java.util.List<TunnelModels.TunnelConfig> list = new java.util.ArrayList<>();
        for (ConnState st : tunnelStates.values()) {
            if (st.status == Status.LIVE && !"remote".equalsIgnoreCase(st.tunnelType) && st.bindPort > 0) {
                TunnelModels.TunnelConfig t = new TunnelModels.TunnelConfig();
                t.name = st.tunnelName != null ? st.tunnelName : ("Port " + st.bindPort);
                t.bindPort = st.bindPort;
                t.bindHost = "127.0.0.1";
                list.add(t);
            }
        }
        return list;
    }

    public java.util.Set<Integer> getLiveLocalPorts() {
        java.util.Set<Integer> ports = new java.util.HashSet<>();
        for (ConnState st : tunnelStates.values()) {
            if (st.status == Status.LIVE && !"remote".equalsIgnoreCase(st.tunnelType) && st.bindPort > 0) {
                ports.add(st.bindPort);
            }
        }
        return ports;
    }

    public List<String> getLogs() {
        synchronized (logs) {
            return new ArrayList<>(logs);
        }
    }

    public void clearLogs() {
        logs.clear();
        notifyListener();
    }

    private void log(String msg) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String line = "[" + ts + "] " + msg;
        synchronized (logs) {
            logs.add(line);
            while (logs.size() > MAX_LOGS) {
                logs.remove(0);
            }
        }
        notifyListener();
    }

    private void notifyListener() {
        Listener l = this.listener;
        if (l != null) {
            l.onStateChanged();
        }
    }

    private void notifyHostConnected(TunnelModels.HostProfile profile) {
        Listener l = this.listener;
        if (l != null) {
            l.onHostConnected(profile);
        }
    }

    public void openShell(final String profileId, final int initCols, final int initRows, final ShellListener shellListener, final ShellReadyCallback readyCallback) {
        final ConnState hst = hostStates.get(profileId);
        if (hst == null || hst.status != Status.LIVE || hst.session == null || !hst.session.isConnected()) {
            shellListener.onClosed("Host is not connected.");
            return;
        }
        final Session session = hst.session;
        executor.submit(new Runnable() {
            @Override
            public void run() {
                ChannelShell ch = null;
                try {
                    ch = (ChannelShell) session.openChannel("shell");
                    ch.setPty(true);
                    ch.setPtyType("xterm");
                    ch.setPtySize(Math.max(20, initCols), Math.max(8, initRows), 0, 0);
                    InputStream in = ch.getInputStream();
                    OutputStream out = ch.getOutputStream();
                    ch.connect(10000);

                    ShellHandle handle = new ShellHandle(ch, out, executor);
                    readyCallback.onReady(handle);

                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (n > 0) {
                            shellListener.onOutput(new String(buf, 0, n, StandardCharsets.UTF_8));
                        }
                    }
                    shellListener.onClosed("Shell closed.");
                } catch (Throwable e) {
                    shellListener.onClosed("Shell error: " + (e.getMessage() != null ? e.getMessage() : e.toString()));
                } finally {
                    if (ch != null && ch.isConnected()) {
                        try {
                            ch.disconnect();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        });
    }

    public interface ShellReadyCallback {
        void onReady(ShellHandle handle);
    }

    public void connectHost(final TunnelModels.HostProfile profile, final boolean startAutoTunnels) {
        connectHostInternal(profile, startAutoTunnels, null);
    }

    public void startTunnel(final TunnelModels.HostProfile profile, final TunnelModels.TunnelConfig tunnel) {
        ConnState hst = hostStates.get(profile.id);
        if (hst != null && hst.status == Status.LIVE && hst.session != null && hst.session.isConnected()) {
            executor.submit(new Runnable() {
                @Override
                public void run() {
                    activateTunnelOnSession(profile, tunnel, hst.session);
                }
            });
            return;
        }
        // Connect host first, then start this tunnel
        connectHostInternal(profile, false, tunnel);
    }

    private void connectHostInternal(
            final TunnelModels.HostProfile profile,
            final boolean startAutoTunnels,
            final TunnelModels.TunnelConfig singleTunnelAfterConnect) {

        ConnState existing = hostStates.get(profile.id);
        if (existing != null && (existing.status == Status.CONNECTING || existing.status == Status.LIVE)) {
            return;
        }

        final ConnState hState = new ConnState();
        hState.status = Status.CONNECTING;
        hState.message = "Connecting...";
        hState.stopRequested = false;
        hostStates.put(profile.id, hState);

        startService(new Intent(this, TunnelService.class));
        updateNotification();
        notifyListener();

        executor.submit(new Runnable() {
            @Override
            public void run() {
                Session session = null;
                try {
                    log("Connecting to " + profile.name + " (" + profile.username + "@" + profile.host + ":" + profile.port + ")");
                    JSch jsch = new JSch();

                    if ("private_key".equalsIgnoreCase(profile.authType)
                            && profile.keyPath != null && !profile.keyPath.isEmpty()) {
                        File kf = new File(profile.keyPath);
                        if (kf.exists()) {
                            if (profile.passphrase != null && !profile.passphrase.isEmpty()) {
                                jsch.addIdentity(kf.getAbsolutePath(), profile.passphrase);
                            } else {
                                jsch.addIdentity(kf.getAbsolutePath());
                            }
                        } else {
                            log("WARN: Key file not found at " + profile.keyPath + ", trying password fallback.");
                        }
                    }

                    session = jsch.getSession(profile.username, profile.host, profile.port);
                    if (profile.password != null && !profile.password.isEmpty()) {
                        session.setPassword(profile.password);
                    }

                    Properties config = new Properties();
                    config.put("StrictHostKeyChecking", "no");
                    config.put("GSSAPIAuthentication", "no");
                    config.put("compression.s2c", "none");
                    config.put("compression.c2s", "none");
                    config.put("kex", "ecdh-sha2-nistp256,ecdh-sha2-nistp384,curve25519-sha256,curve25519-sha256@libssh.org,diffie-hellman-group14-sha256,diffie-hellman-group14-sha1");
                    if ("private_key".equalsIgnoreCase(profile.authType)) {
                        config.put("PreferredAuthentications", "publickey,password");
                    } else {
                        config.put("PreferredAuthentications", "password,keyboard-interactive,publickey");
                    }
                    session.setConfig(config);

                    int keepaliveMs = (profile.keepaliveSecs > 0 ? profile.keepaliveSecs : 15) * 1000;
                    session.setServerAliveInterval(keepaliveMs);
                    session.setServerAliveCountMax(4);
                    session.connect(15000);

                    if (hState.stopRequested) {
                        session.disconnect();
                        hState.status = Status.STOPPED;
                        hState.message = "Disconnected";
                        notifyListener();
                        return;
                    }

                    hState.session = session;
                    hState.status = Status.LIVE;
                    hState.message = "Connected";
                    log("CONNECTED [" + profile.name + "]");
                    updateNotification();
                    notifyListener();
                    notifyHostConnected(profile);

                    if (singleTunnelAfterConnect != null) {
                        activateTunnelOnSession(profile, singleTunnelAfterConnect, session);
                    } else if (startAutoTunnels) {
                        for (TunnelModels.TunnelConfig t : profile.tunnels) {
                            if (t.autoStart) {
                                activateTunnelOnSession(profile, t, session);
                            }
                        }
                    }

                    while (!hState.stopRequested && session.isConnected()) {
                        Thread.sleep(1000);
                    }

                    if (!hState.stopRequested) {
                        hState.status = Status.ERROR;
                        hState.message = "Disconnected";
                        log("Disconnected [" + profile.name + "]");
                    } else {
                        hState.status = Status.STOPPED;
                        hState.message = "Disconnected";
                        log("Disconnected [" + profile.name + "]");
                    }
                } catch (Exception e) {
                    if (!hState.stopRequested) {
                        hState.status = Status.ERROR;
                        hState.message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                        log("ERROR [" + profile.name + "]: " + hState.message);
                    } else {
                        hState.status = Status.STOPPED;
                        hState.message = "Disconnected";
                    }
                } finally {
                    if (session != null && session.isConnected()) {
                        try {
                            session.disconnect();
                        } catch (Exception ignored) {
                        }
                    }
                    hState.session = null;
                    markHostTunnelsStopped(profile);
                    updateNotification();
                    notifyListener();
                }
            }
        });
    }

    private void activateTunnelOnSession(
            TunnelModels.HostProfile profile,
            TunnelModels.TunnelConfig tunnel,
            Session session) {
        String key = new TunnelModels.TunnelItem(profile, tunnel).key();
        ConnState tState = new ConnState();
        tState.status = Status.CONNECTING;
        tState.session = session;
        tState.bindPort = tunnel.bindPort;
        tState.tunnelType = tunnel.tunnelType != null ? tunnel.tunnelType : "local";
        tState.tunnelName = tunnel.name;
        tunnelStates.put(key, tState);
        notifyListener();

        try {
            String bindHost = (tunnel.bindHost == null || tunnel.bindHost.isEmpty()) ? "127.0.0.1" : tunnel.bindHost;
            String remoteHost = (tunnel.remoteHost == null || tunnel.remoteHost.isEmpty()) ? "127.0.0.1" : tunnel.remoteHost;

            if ("remote".equalsIgnoreCase(tunnel.tunnelType)) {
                session.setPortForwardingR(bindHost, tunnel.bindPort, remoteHost, tunnel.remotePort);
            } else if ("dynamic".equalsIgnoreCase(tunnel.tunnelType)) {
                throw new UnsupportedOperationException("Dynamic SOCKS not supported in KitKat JSch mode.");
            } else {
                session.setPortForwardingL(bindHost, tunnel.bindPort, remoteHost, tunnel.remotePort);
            }

            tState.status = Status.LIVE;
            tState.message = tunnel.summary();
            log("TUNNEL LIVE [" + tunnel.name + "] " + tunnel.summary());
        } catch (Exception e) {
            tState.status = Status.ERROR;
            tState.message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            log("TUNNEL ERROR [" + tunnel.name + "]: " + tState.message);
        }
        updateNotification();
        notifyListener();
    }

    public void stopTunnel(final TunnelModels.HostProfile profile, final TunnelModels.TunnelConfig tunnel) {
        final String key = new TunnelModels.TunnelItem(profile, tunnel).key();
        final ConnState tState = tunnelStates.get(key);
        if (tState == null) return;
        final Session s = tState.session;
        tState.status = Status.STOPPED;
        tState.message = "Stopped";
        tState.session = null;
        updateNotification();
        notifyListener();

        if (s != null && s.isConnected()) {
            executor.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        String bindHost = (tunnel.bindHost == null || tunnel.bindHost.isEmpty()) ? "127.0.0.1" : tunnel.bindHost;
                        if ("remote".equalsIgnoreCase(tunnel.tunnelType)) {
                            s.delPortForwardingR(bindHost, tunnel.bindPort);
                        } else {
                            s.delPortForwardingL(bindHost, tunnel.bindPort);
                        }
                        log("TUNNEL STOPPED [" + tunnel.name + "]");
                    } catch (Exception e) {
                        log("WARN stop tunnel [" + tunnel.name + "]: " + e.getMessage());
                    }
                }
            });
        }
    }

    public void disconnectHost(TunnelModels.HostProfile profile) {
        ConnState hState = hostStates.get(profile.id);
        if (hState != null) {
            hState.stopRequested = true;
            final Session s = hState.session;
            if (s != null) {
                executor.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            s.disconnect();
                        } catch (Exception ignored) {
                        }
                    }
                });
            }
            hState.status = Status.STOPPED;
            hState.message = "Disconnected";
        }
        markHostTunnelsStopped(profile);
        updateNotification();
        notifyListener();
    }

    private void markHostTunnelsStopped(TunnelModels.HostProfile profile) {
        for (TunnelModels.TunnelConfig t : profile.tunnels) {
            String key = new TunnelModels.TunnelItem(profile, t).key();
            ConnState ts = tunnelStates.get(key);
            if (ts != null) {
                ts.status = Status.STOPPED;
                ts.message = "Stopped";
                ts.session = null;
            }
        }
    }

    public void stopAll() {
        for (ConnState hs : hostStates.values()) {
            hs.stopRequested = true;
            final Session s = hs.session;
            if (s != null) {
                executor.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            s.disconnect();
                        } catch (Exception ignored) {
                        }
                    }
                });
            }
            hs.status = Status.STOPPED;
            hs.message = "Disconnected";
        }
        for (ConnState ts : tunnelStates.values()) {
            ts.status = Status.STOPPED;
            ts.message = "Stopped";
            ts.session = null;
        }
        stopForeground(true);
        notifyListener();
    }

    @SuppressWarnings("deprecation")
    private void updateNotification() {
        int liveHosts = getLiveHostCount();
        int liveTunnels = getLiveTunnelCount();
        String text = (liveHosts > 0 || liveTunnels > 0)
                ? liveHosts + " host(s), " + liveTunnels + " tunnel(s) live"
                : "Superterm Tunnel ready";

        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Superterm Tunnels", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder builder = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        Notification notif = builder
                .setContentTitle("Superterm Tunnel")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentIntent(pi)
                .setOngoing(liveHosts > 0 || liveTunnels > 0)
                .build();

        if (liveHosts > 0 || liveTunnels > 0) {
            startForeground(NOTIF_ID, notif);
        } else {
            stopForeground(false);
            if (nm != null) {
                nm.notify(NOTIF_ID, notif);
            }
        }
    }
}
