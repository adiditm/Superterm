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

import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;

import java.io.File;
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

    public static class TunnelState {
        public volatile Status status = Status.STOPPED;
        public volatile String message = "";
        public volatile Session session;
        public volatile boolean stopRequested = false;
    }

    public interface Listener {
        void onStateChanged();
    }

    private static final int NOTIF_ID = 1001;
    private static final String CHANNEL_ID = "superterm_tunnel";
    private static final int MAX_LOGS = 200;

    private final IBinder binder = new LocalBinder();
    private final Map<String, TunnelState> states = new ConcurrentHashMap<>();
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
        stopAllTunnels();
        executor.shutdownNow();
        super.onDestroy();
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public TunnelState getState(String key) {
        TunnelState st = states.get(key);
        return st != null ? st : new TunnelState();
    }

    public int getLiveCount() {
        int count = 0;
        for (TunnelState st : states.values()) {
            if (st.status == Status.LIVE) count++;
        }
        return count;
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

    public void startTunnel(final TunnelModels.HostProfile profile, final TunnelModels.TunnelConfig tunnel) {
        final String key = new TunnelModels.TunnelItem(profile, tunnel).key();
        TunnelState existing = states.get(key);
        if (existing != null && (existing.status == Status.CONNECTING || existing.status == Status.LIVE)) {
            return;
        }

        final TunnelState state = new TunnelState();
        state.status = Status.CONNECTING;
        state.message = "Connecting...";
        state.stopRequested = false;
        states.put(key, state);

        // Ensure service is started in foreground so KitKat keeps tunnels alive
        startService(new Intent(this, TunnelService.class));
        updateNotification();
        notifyListener();

        executor.submit(new Runnable() {
            @Override
            public void run() {
                Session session = null;
                try {
                    log("Starting [" + tunnel.name + "] via " + profile.username + "@" + profile.host + ":" + profile.port);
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
                    config.put("PreferredAuthentications", "publickey,keyboard-interactive,password");
                    session.setConfig(config);

                    int keepaliveMs = (profile.keepaliveSecs > 0 ? profile.keepaliveSecs : 15) * 1000;
                    session.setServerAliveInterval(keepaliveMs);
                    session.setServerAliveCountMax(4);
                    session.connect(15000);

                    if (state.stopRequested) {
                        session.disconnect();
                        state.status = Status.STOPPED;
                        state.message = "Stopped";
                        notifyListener();
                        return;
                    }

                    String bindHost = (tunnel.bindHost == null || tunnel.bindHost.isEmpty()) ? "127.0.0.1" : tunnel.bindHost;
                    String remoteHost = (tunnel.remoteHost == null || tunnel.remoteHost.isEmpty()) ? "127.0.0.1" : tunnel.remoteHost;

                    if ("remote".equalsIgnoreCase(tunnel.tunnelType)) {
                        session.setPortForwardingR(bindHost, tunnel.bindPort, remoteHost, tunnel.remotePort);
                    } else if ("dynamic".equalsIgnoreCase(tunnel.tunnelType)) {
                        throw new UnsupportedOperationException("Dynamic SOCKS not supported in KitKat JSch mode; use local/remote forwarding.");
                    } else {
                        session.setPortForwardingL(bindHost, tunnel.bindPort, remoteHost, tunnel.remotePort);
                    }

                    state.session = session;
                    state.status = Status.LIVE;
                    state.message = tunnel.summary();
                    log("LIVE [" + tunnel.name + "] " + tunnel.summary());
                    updateNotification();
                    notifyListener();

                    while (!state.stopRequested && session.isConnected()) {
                        Thread.sleep(1000);
                    }

                    if (!state.stopRequested) {
                        state.status = Status.ERROR;
                        state.message = "Disconnected";
                        log("Disconnected [" + tunnel.name + "]");
                    } else {
                        state.status = Status.STOPPED;
                        state.message = "Stopped";
                        log("Stopped [" + tunnel.name + "]");
                    }
                } catch (Exception e) {
                    if (!state.stopRequested) {
                        state.status = Status.ERROR;
                        state.message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                        log("ERROR [" + tunnel.name + "]: " + state.message);
                    } else {
                        state.status = Status.STOPPED;
                        state.message = "Stopped";
                    }
                } finally {
                    if (session != null && session.isConnected()) {
                        try {
                            session.disconnect();
                        } catch (Exception ignored) {
                        }
                    }
                    state.session = null;
                    updateNotification();
                    notifyListener();
                }
            }
        });
    }

    public void stopTunnel(String key) {
        TunnelState state = states.get(key);
        if (state == null) return;
        state.stopRequested = true;
        Session s = state.session;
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
        state.status = Status.STOPPED;
        state.message = "Stopped";
        updateNotification();
        notifyListener();
    }

    public void stopAllTunnels() {
        for (String key : states.keySet()) {
            stopTunnel(key);
        }
        stopForeground(true);
    }

    @SuppressWarnings("deprecation")
    private void updateNotification() {
        int live = getLiveCount();
        String text = live > 0
                ? live + " SSH tunnel(s) active"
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
                .setOngoing(live > 0)
                .build();

        if (live > 0) {
            startForeground(NOTIF_ID, notif);
        } else {
            stopForeground(false);
            if (nm != null) {
                nm.notify(NOTIF_ID, notif);
            }
        }
    }
}
