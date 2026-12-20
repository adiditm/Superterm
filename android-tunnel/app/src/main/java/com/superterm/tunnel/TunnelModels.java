package com.superterm.tunnel;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public class TunnelModels {

    public static class TunnelConfig {
        public String id;
        public String name;
        public String tunnelType; // "local", "remote", "dynamic"
        public String bindHost;
        public int bindPort;
        public String remoteHost;
        public int remotePort;
        public boolean autoStart;

        public String summary() {
            if ("remote".equalsIgnoreCase(tunnelType)) {
                return "R: " + bindHost + ":" + bindPort + " <- " + remoteHost + ":" + remotePort;
            } else if ("dynamic".equalsIgnoreCase(tunnelType)) {
                return "D: " + bindHost + ":" + bindPort + " (SOCKS)";
            }
            return "L: " + bindHost + ":" + bindPort + " -> " + remoteHost + ":" + remotePort;
        }

        public static TunnelConfig fromJson(JSONObject obj) {
            TunnelConfig t = new TunnelConfig();
            t.id = obj.optString("id", "");
            t.name = obj.optString("name", "Tunnel");
            t.tunnelType = obj.optString("tunnel_type", "local");
            t.bindHost = obj.optString("bind_host", "127.0.0.1");
            if (t.bindHost.isEmpty()) t.bindHost = "127.0.0.1";
            t.bindPort = obj.optInt("bind_port", 0);
            t.remoteHost = obj.optString("remote_host", "127.0.0.1");
            t.remotePort = obj.optInt("remote_port", 0);
            t.autoStart = obj.optBoolean("auto_start", true);
            return t;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("id", id);
            obj.put("name", name);
            obj.put("tunnel_type", tunnelType);
            obj.put("bind_host", bindHost);
            obj.put("bind_port", bindPort);
            obj.put("remote_host", remoteHost);
            obj.put("remote_port", remotePort);
            obj.put("auto_start", autoStart);
            return obj;
        }
    }

    public static class HostProfile {
        public String id;
        public String name;
        public String folder;
        public String host;
        public int port;
        public String username;
        public String authType;
        public String password;
        public String keyPath;
        public String passphrase;
        public int keepaliveSecs;
        public List<TunnelConfig> tunnels = new ArrayList<>();

        public static HostProfile fromJson(JSONObject obj) {
            HostProfile p = new HostProfile();
            p.id = obj.optString("id", "");
            p.name = obj.optString("name", obj.optString("host", "Host"));
            p.folder = obj.optString("folder", "Production");
            p.host = obj.optString("host", "");
            p.port = obj.optInt("port", 22);
            p.username = obj.optString("username", "root");
            p.authType = obj.optString("auth_type", "password");
            p.password = obj.isNull("password") ? "" : obj.optString("password", "");
            p.keyPath = obj.isNull("key_path") ? "" : obj.optString("key_path", "");
            p.passphrase = obj.isNull("passphrase") ? "" : obj.optString("passphrase", "");
            p.keepaliveSecs = obj.optInt("keepalive_secs", 15);
            JSONArray arr = obj.optJSONArray("tunnels");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject tj = arr.optJSONObject(i);
                    if (tj != null) {
                        p.tunnels.add(TunnelConfig.fromJson(tj));
                    }
                }
            }
            return p;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("id", id);
            obj.put("name", name);
            obj.put("folder", folder);
            obj.put("host", host);
            obj.put("port", port);
            obj.put("username", username);
            obj.put("auth_type", authType);
            obj.put("password", password);
            obj.put("key_path", keyPath);
            obj.put("passphrase", passphrase);
            obj.put("keepalive_secs", keepaliveSecs);
            JSONArray arr = new JSONArray();
            for (TunnelConfig t : tunnels) {
                arr.put(t.toJson());
            }
            obj.put("tunnels", arr);
            return obj;
        }
    }

    public static class TunnelItem {
        public final HostProfile profile;
        public final TunnelConfig tunnel;

        public TunnelItem(HostProfile profile, TunnelConfig tunnel) {
            this.profile = profile;
            this.tunnel = tunnel;
        }

        public String key() {
            return profile.id + "::" + tunnel.id;
        }
    }
}
