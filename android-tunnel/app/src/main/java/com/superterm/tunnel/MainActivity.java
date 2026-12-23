package com.superterm.tunnel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public class MainActivity extends Activity {

    private static final int REQ_PICK_STVAULT = 101;
    private static final String VAULT_FILE = "vault.json";

    private static class ListRow {
        final boolean isHost;
        final TunnelModels.HostProfile profile;
        final TunnelModels.TunnelConfig tunnel;

        ListRow(TunnelModels.HostProfile profile) {
            this.isHost = true;
            this.profile = profile;
            this.tunnel = null;
        }

        ListRow(TunnelModels.HostProfile profile, TunnelModels.TunnelConfig tunnel) {
            this.isHost = false;
            this.profile = profile;
            this.tunnel = tunnel;
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<TunnelModels.HostProfile> profiles = new ArrayList<>();
    private final List<TunnelModels.SqlConfig> sqlConnections = new ArrayList<>();
    private final List<ListRow> rows = new ArrayList<>();
    private final Set<String> expandedHostIds = new HashSet<>();

    private TunnelService tunnelService;
    private boolean bound = false;

    private TextView statusHeaderView;
    private RowAdapter adapter;
    private TextView logView;
    private ScrollView logScrollView;
    private LinearLayout tunnelPane;
    private TerminalView terminalView;
    private SqlClientView sqlClientView;
    private Button btnModeTunnels;
    private Button btnModeTerm;
    private Button btnModeSql;

    private Uri pendingPickedUri;
    private EditText dialogPathInput;

    private final ServiceConnection serviceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            TunnelService.LocalBinder b = (TunnelService.LocalBinder) service;
            tunnelService = b.getService();
            bound = true;
            tunnelService.setListener(new TunnelService.Listener() {
                @Override
                public void onStateChanged() {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            refreshUi();
                        }
                    });
                }

                @Override
                public void onHostConnected(final TunnelModels.HostProfile profile) {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (terminalView != null) {
                                terminalView.openTabForHost(profile);
                            }
                        }
                    });
                }
            });
            refreshUi();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            tunnelService = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#111318"));
        int pad = dp(BuildConfig.PHONE_UI ? 6 : 12);
        root.setPadding(pad, pad, pad, pad);

        // Header bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(BuildConfig.PHONE_UI ? 4 : 8));

        statusHeaderView = new TextView(this);
        statusHeaderView.setText(BuildConfig.PHONE_UI ? "0 live" : "Superterm Tunnel — 0 live");
        statusHeaderView.setTextColor(Color.parseColor("#F3F4F6"));
        statusHeaderView.setTextSize(TypedValue.COMPLEX_UNIT_SP, BuildConfig.PHONE_UI ? 13 : 21);
        statusHeaderView.setTypeface(null, Typeface.BOLD);
        if (BuildConfig.PHONE_UI) {
            statusHeaderView.setSingleLine(true);
            statusHeaderView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        }
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(statusHeaderView, titleLp);

        Button btnImport = makeButton(BuildConfig.PHONE_UI ? "Import" : "Import .stvault", "#4F46E5");
        btnImport.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showImportDialog();
            }
        });
        header.addView(btnImport);

        View sp1 = new View(this);
        header.addView(sp1, new LinearLayout.LayoutParams(dp(6), 1));

        Button btnAdd = makeButton("+ Host", "#1F2937");
        btnAdd.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAddHostDialog();
            }
        });
        header.addView(btnAdd);

        View sp2 = new View(this);
        header.addView(sp2, new LinearLayout.LayoutParams(dp(6), 1));

        Button btnStopAll = makeButton(BuildConfig.PHONE_UI ? "Stop" : "Stop All", "#7F1D1D");
        btnStopAll.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (bound && tunnelService != null) {
                    tunnelService.stopAll();
                    refreshUi();
                }
            }
        });
        header.addView(btnStopAll);

        root.addView(header);

        // Mode switcher: Tunnels | Terminal | SQL Client
        LinearLayout modeBar = new LinearLayout(this);
        modeBar.setOrientation(LinearLayout.HORIZONTAL);
        modeBar.setPadding(0, 0, 0, dp(BuildConfig.PHONE_UI ? 4 : 8));

        btnModeTunnels = makeButton("SSH Tunnels", "#2563EB");
        btnModeTunnels.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchMode(0);
            }
        });
        modeBar.addView(btnModeTunnels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View spMode1 = new View(this);
        modeBar.addView(spMode1, new LinearLayout.LayoutParams(dp(6), 1));

        btnModeTerm = makeButton("Terminal (0)", "#1F2937");
        btnModeTerm.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchMode(1);
            }
        });
        modeBar.addView(btnModeTerm, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        View spMode2 = new View(this);
        modeBar.addView(spMode2, new LinearLayout.LayoutParams(dp(6), 1));

        btnModeSql = makeButton("SQL Client", "#1F2937");
        btnModeSql.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                switchMode(2);
            }
        });
        modeBar.addView(btnModeSql, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        root.addView(modeBar);

        // Tunnels Pane
        tunnelPane = new LinearLayout(this);
        tunnelPane.setOrientation(LinearLayout.VERTICAL);

        // Host + Tunnel list
        ListView listView = new ListView(this);
        listView.setDividerHeight(dp(4));
        adapter = new RowAdapter();
        listView.setAdapter(adapter);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.45f);
        tunnelPane.addView(listView, listLp);

        // Log header
        LinearLayout logHeader = new LinearLayout(this);
        logHeader.setOrientation(LinearLayout.HORIZONTAL);
        logHeader.setGravity(Gravity.CENTER_VERTICAL);
        logHeader.setPadding(0, dp(8), 0, dp(4));

        TextView logTitle = new TextView(this);
        logTitle.setText("Logs");
        logTitle.setTextColor(Color.parseColor("#9CA3AF"));
        logTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, BuildConfig.PHONE_UI ? 12 : 15);
        logTitle.setTypeface(null, Typeface.BOLD);
        logHeader.addView(logTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button btnClearLogs = makeButton("Clear", "#1F2937");
        btnClearLogs.setTextSize(TypedValue.COMPLEX_UNIT_SP, BuildConfig.PHONE_UI ? 12 : 14);
        btnClearLogs.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (bound && tunnelService != null) {
                    tunnelService.clearLogs();
                }
            }
        });
        logHeader.addView(btnClearLogs);
        tunnelPane.addView(logHeader);

        // Log box
        logScrollView = new ScrollView(this);
        logScrollView.setBackgroundColor(Color.parseColor("#0B0D11"));
        logScrollView.setPadding(dp(8), dp(6), dp(8), dp(6));

        logView = new TextView(this);
        logView.setTextColor(Color.parseColor("#D1D5DB"));
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, BuildConfig.PHONE_UI ? 11 : 14);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setText("Ready. Tap 'Import .stvault' to load hosts & tunnels from Superterm.");
        logScrollView.addView(logView);

        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.65f);
        tunnelPane.addView(logScrollView, logLp);

        root.addView(tunnelPane, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Terminal Pane
        terminalView = new TerminalView(this, new TerminalView.HostProvider() {
            @Override
            public TunnelService getTunnelService() {
                return bound ? tunnelService : null;
            }

            @Override
            public List<TunnelModels.HostProfile> getConnectedHosts() {
                List<TunnelModels.HostProfile> list = new ArrayList<>();
                if (bound && tunnelService != null) {
                    for (TunnelModels.HostProfile p : profiles) {
                        if (tunnelService.getHostState(p.id).status == TunnelService.Status.LIVE) {
                            list.add(p);
                        }
                    }
                }
                return list;
            }

            @Override
            public void onTerminalCountChanged(int count) {
                if (btnModeTerm != null) {
                    btnModeTerm.setText("Terminal (" + count + ")");
                }
            }
        });
        terminalView.setVisibility(View.GONE);
        root.addView(terminalView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // SQL Client Pane
        sqlClientView = new SqlClientView(this, sqlConnections, new SqlClientView.VaultSaveCallback() {
            @Override
            public void onSqlConnectionsChanged() {
                try {
                    saveCurrentProfilesAsVault();
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "Failed to save SQL config: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
        }, new SqlClientView.LivePortsProvider() {
            @Override
            public java.util.Set<Integer> getLiveLocalPorts() {
                return (bound && tunnelService != null)
                        ? tunnelService.getLiveLocalPorts()
                        : java.util.Collections.<Integer>emptySet();
            }

            @Override
            public java.util.List<TunnelModels.TunnelConfig> getLiveLocalTunnels() {
                return (bound && tunnelService != null)
                        ? tunnelService.getLiveLocalTunnels()
                        : java.util.Collections.<TunnelModels.TunnelConfig>emptyList();
            }

            @Override
            public java.util.Set<Integer> getSshJumpPorts() {
                java.util.Set<Integer> jumpPorts = new java.util.HashSet<>();
                for (TunnelModels.HostProfile p : profiles) {
                    if ("127.0.0.1".equals(p.host) || "localhost".equalsIgnoreCase(p.host)) {
                        jumpPorts.add(p.port);
                    }
                }
                return jumpPorts;
            }
        });
        sqlClientView.setVisibility(View.GONE);
        root.addView(sqlClientView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        loadSavedVault();
        Intent svcIntent = new Intent(this, TunnelService.class);
        bindService(svcIntent, serviceConn, Context.BIND_AUTO_CREATE);
    }

    private void switchMode(int mode) {
        tunnelPane.setVisibility(mode == 0 ? View.VISIBLE : View.GONE);
        terminalView.setVisibility(mode == 1 ? View.VISIBLE : View.GONE);
        sqlClientView.setVisibility(mode == 2 ? View.VISIBLE : View.GONE);
        btnModeTunnels.setBackgroundColor(Color.parseColor(mode == 0 ? "#2563EB" : "#1F2937"));
        btnModeTerm.setBackgroundColor(Color.parseColor(mode == 1 ? "#2563EB" : "#1F2937"));
        btnModeSql.setBackgroundColor(Color.parseColor(mode == 2 ? "#2563EB" : "#1F2937"));
        if (mode == 1 && terminalView != null) {
            terminalView.focusTerminal();
        } else if (mode == 2 && sqlClientView != null) {
            sqlClientView.onConnectionsReloaded();
        }
    }

    @Override
    protected void onDestroy() {
        if (terminalView != null) {
            terminalView.shutdown();
        }
        if (sqlClientView != null) {
            sqlClientView.shutdown();
        }
        if (bound) {
            if (tunnelService != null) {
                tunnelService.setListener(null);
            }
            unbindService(serviceConn);
            bound = false;
        }
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_STVAULT && resultCode == RESULT_OK && data != null && data.getData() != null) {
            pendingPickedUri = data.getData();
            if (dialogPathInput != null) {
                dialogPathInput.setText(pendingPickedUri.toString());
            }
        }
    }

    private Button makeButton(String text, String bgHex) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(Color.parseColor(bgHex));
        if (BuildConfig.PHONE_UI) {
            b.setPadding(dp(8), 0, dp(8), 0);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            b.setMinWidth(dp(40));
            b.setMinimumWidth(dp(40));
            b.setMinHeight(dp(34));
            b.setMinimumHeight(dp(34));
        } else {
            b.setPadding(dp(12), dp(9), dp(12), dp(9));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        }
        return b;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void rebuildRows() {
        rows.clear();
        for (TunnelModels.HostProfile p : profiles) {
            if (p.host == null || p.host.trim().isEmpty()) continue;
            rows.add(new ListRow(p));
            if (expandedHostIds.contains(p.id)) {
                for (TunnelModels.TunnelConfig t : p.tunnels) {
                    rows.add(new ListRow(p, t));
                }
            }
        }
        refreshUi();
    }

    private void refreshUi() {
        int liveHosts = (bound && tunnelService != null) ? tunnelService.getLiveHostCount() : 0;
        int liveTunnels = (bound && tunnelService != null) ? tunnelService.getLiveTunnelCount() : 0;
        statusHeaderView.setText(BuildConfig.PHONE_UI
                ? (liveTunnels + " tunnel live \u00b7 " + liveHosts + " host")
                : "Superterm — " + liveHosts + " host(s), " + liveTunnels + " tunnel(s) live");
        adapter.notifyDataSetChanged();
        if (sqlClientView != null) {
            sqlClientView.onConnectionsReloaded();
        }

        if (bound && tunnelService != null) {
            List<String> lines = tunnelService.getLogs();
            if (!lines.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (String l : lines) {
                    sb.append(l).append('\n');
                }
                logView.setText(sb.toString());
                logScrollView.post(new Runnable() {
                    @Override
                    public void run() {
                        logScrollView.fullScroll(View.FOCUS_DOWN);
                    }
                });
            }
        }
    }

    private File getExternalVaultBackupFile() {
        File dir = new File(android.os.Environment.getExternalStorageDirectory(), "SupertermTunnel");
        return new File(dir, VAULT_FILE);
    }

    private void loadSavedVault() {
        File internal = new File(getFilesDir(), VAULT_FILE);
        File external = getExternalVaultBackupFile();
        File source = internal.exists() ? internal : (external.exists() ? external : null);
        if (source == null) return;
        try {
            byte[] bytes = readFileBytes(source);
            String json = new String(bytes, StandardCharsets.UTF_8);
            profiles.clear();
            profiles.addAll(VaultDecryptor.parseProfiles(json));
            sqlConnections.clear();
            sqlConnections.addAll(VaultDecryptor.parseSqlConnections(json));
            if (!internal.exists()) {
                try (FileOutputStream fos = new FileOutputStream(internal)) {
                    fos.write(bytes);
                }
            }
            rebuildRows();
            if (sqlClientView != null) {
                sqlClientView.onConnectionsReloaded();
            }
        } catch (Exception e) {
            Toast.makeText(this, "Failed to load saved vault: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void saveVaultJson(String json) throws Exception {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        File f = new File(getFilesDir(), VAULT_FILE);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(bytes);
        }
        try {
            File ext = getExternalVaultBackupFile();
            File parent = ext.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            try (FileOutputStream fos = new FileOutputStream(ext)) {
                fos.write(bytes);
            }
        } catch (Exception ignored) {
            // External storage may be unavailable on some devices; internal copy is already saved.
        }
    }

    private void saveCurrentProfilesAsVault() throws Exception {
        JSONObject root = new JSONObject();
        root.put("version", 1);
        JSONArray arr = new JSONArray();
        for (TunnelModels.HostProfile p : profiles) {
            arr.put(p.toJson());
        }
        root.put("profiles", arr);
        JSONArray sqlArr = new JSONArray();
        for (TunnelModels.SqlConfig c : sqlConnections) {
            sqlArr.put(c.toJson());
        }
        root.put("sql_connections", sqlArr);
        saveVaultJson(root.toString());
    }

    private void showImportDialog() {
        pendingPickedUri = null;
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(12), dp(16), dp(8));

        TextView lblFile = new TextView(this);
        lblFile.setText(".stvault file path or picked URI:");
        layout.addView(lblFile);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        dialogPathInput = new EditText(this);
        dialogPathInput.setText("/sdcard/Download/superterm.stvault");
        dialogPathInput.setSingleLine(true);
        row.addView(dialogPathInput, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button btnBrowse = makeButton("Browse", "#374151");
        btnBrowse.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.setType("*/*");
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                startActivityForResult(Intent.createChooser(intent, "Select .stvault file"), REQ_PICK_STVAULT);
            }
        });
        row.addView(btnBrowse);
        layout.addView(row);

        TextView lblPass = new TextView(this);
        lblPass.setText("Master Password:");
        lblPass.setPadding(0, dp(10), 0, 0);
        layout.addView(lblPass);

        final EditText passInput = new EditText(this);
        passInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        passInput.setHint("Master password");
        layout.addView(passInput);

        new AlertDialog.Builder(this)
                .setTitle("Import Superterm .stvault")
                .setView(layout)
                .setPositiveButton("Decrypt & Import", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        final String pathOrUri = dialogPathInput.getText().toString().trim();
                        final String pass = passInput.getText().toString();
                        runImport(pathOrUri, pass);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void runImport(final String pathOrUri, final String masterPassword) {
        Toast.makeText(this, "Decrypting .stvault (Argon2id)...", Toast.LENGTH_SHORT).show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    byte[] raw;
                    if (pendingPickedUri != null && pathOrUri.equals(pendingPickedUri.toString())) {
                        raw = readUriBytes(pendingPickedUri);
                    } else if (pathOrUri.startsWith("content://") || pathOrUri.startsWith("file://")) {
                        raw = readUriBytes(Uri.parse(pathOrUri));
                    } else {
                        raw = readFileBytes(new File(pathOrUri));
                    }

                    final String json = VaultDecryptor.decryptStvault(raw, masterPassword);
                    final List<TunnelModels.HostProfile> parsed = VaultDecryptor.parseProfiles(json);
                    final List<TunnelModels.SqlConfig> parsedSql = VaultDecryptor.parseSqlConnections(json);
                    saveVaultJson(json);

                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            profiles.clear();
                            profiles.addAll(parsed);
                            sqlConnections.clear();
                            sqlConnections.addAll(parsedSql);
                            rebuildRows();
                            if (sqlClientView != null) {
                                sqlClientView.onConnectionsReloaded();
                            }
                            int tCount = 0;
                            for (TunnelModels.HostProfile p : profiles) tCount += p.tunnels.size();
                            Toast.makeText(MainActivity.this,
                                    "Imported " + profiles.size() + " host(s), " + tCount + " tunnel(s), " + sqlConnections.size() + " SQL conn(s).",
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                } catch (final Exception e) {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("Import Failed")
                                    .setMessage(e.getMessage() != null ? e.getMessage() : e.toString())
                                    .setPositiveButton("OK", null)
                                    .show();
                        }
                    });
                }
            }
        }).start();
    }

    private void showAddHostDialog() {
        ScrollView sv = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(12), dp(16), dp(8));

        final EditText edName = addField(layout, "Host Name", "Prod Server");
        final EditText edSshHost = addField(layout, "SSH Host", "1.2.3.4");
        final EditText edSshPort = addField(layout, "SSH Port", "22");
        final EditText edUser = addField(layout, "SSH Username", "root");
        final EditText edPass = addField(layout, "SSH Password", "");
        edPass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText edLocalPort = addField(layout, "Local Bind Port", "3306");
        final EditText edRemoteHost = addField(layout, "Target Remote Host", "127.0.0.1");
        final EditText edRemotePort = addField(layout, "Target Remote Port", "3306");

        sv.addView(layout);

        new AlertDialog.Builder(this)
                .setTitle("Add SSH Host + Local Tunnel")
                .setView(sv)
                .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            TunnelModels.HostProfile p = new TunnelModels.HostProfile();
                            p.id = UUID.randomUUID().toString();
                            p.name = edName.getText().toString().trim();
                            p.folder = "Manual";
                            p.host = edSshHost.getText().toString().trim();
                            p.port = Integer.parseInt(edSshPort.getText().toString().trim());
                            p.username = edUser.getText().toString().trim();
                            p.authType = "password";
                            p.password = edPass.getText().toString();
                            p.keepaliveSecs = 15;

                            TunnelModels.TunnelConfig t = new TunnelModels.TunnelConfig();
                            t.id = UUID.randomUUID().toString();
                            t.name = (p.name.isEmpty() ? p.host : p.name) + " Tunnel";
                            t.tunnelType = "local";
                            t.bindHost = "127.0.0.1";
                            t.bindPort = Integer.parseInt(edLocalPort.getText().toString().trim());
                            t.remoteHost = edRemoteHost.getText().toString().trim();
                            t.remotePort = Integer.parseInt(edRemotePort.getText().toString().trim());
                            t.autoStart = true;

                            p.tunnels.add(t);
                            profiles.add(p);
                            saveCurrentProfilesAsVault();
                            rebuildRows();
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this, "Invalid input: " + e.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showAddTunnelToHostDialog(final TunnelModels.HostProfile host) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(16), dp(12), dp(16), dp(8));

        final EditText edName = addField(layout, "Tunnel Name", "MySQL");
        final EditText edLocalPort = addField(layout, "Local Bind Port", "3306");
        final EditText edRemoteHost = addField(layout, "Target Remote Host", "127.0.0.1");
        final EditText edRemotePort = addField(layout, "Target Remote Port", "3306");

        new AlertDialog.Builder(this)
                .setTitle("Add Tunnel to " + host.name)
                .setView(layout)
                .setPositiveButton("Add", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            TunnelModels.TunnelConfig t = new TunnelModels.TunnelConfig();
                            t.id = UUID.randomUUID().toString();
                            t.name = edName.getText().toString().trim();
                            t.tunnelType = "local";
                            t.bindHost = "127.0.0.1";
                            t.bindPort = Integer.parseInt(edLocalPort.getText().toString().trim());
                            t.remoteHost = edRemoteHost.getText().toString().trim();
                            t.remotePort = Integer.parseInt(edRemotePort.getText().toString().trim());
                            t.autoStart = true;
                            host.tunnels.add(t);
                            expandedHostIds.add(host.id);
                            saveCurrentProfilesAsVault();
                            rebuildRows();
                        } catch (Exception e) {
                            Toast.makeText(MainActivity.this, "Invalid input: " + e.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private EditText addField(LinearLayout parent, String label, String defVal) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setPadding(0, dp(6), 0, 0);
        parent.addView(tv);
        EditText et = new EditText(this);
        et.setText(defVal);
        et.setSingleLine(true);
        parent.addView(et);
        return et;
    }

    private byte[] readFileBytes(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f)) {
            return readAll(fis);
        }
    }

    private byte[] readUriBytes(Uri uri) throws Exception {
        ContentResolver cr = getContentResolver();
        try (InputStream is = cr.openInputStream(uri)) {
            if (is == null) throw new IllegalStateException("Cannot open URI: " + uri);
            return readAll(is);
        }
    }

    private byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) != -1) {
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private void applyStatusColor(TextView tv, TunnelService.ConnState st, String stoppedLabel) {
        String label = (st.status == TunnelService.Status.STOPPED) ? stoppedLabel : st.status.name();
        if (st.message != null && !st.message.isEmpty() && st.status == TunnelService.Status.ERROR) {
            label += ": " + st.message;
        }
        tv.setText(label);
        if (st.status == TunnelService.Status.LIVE) {
            tv.setTextColor(Color.parseColor("#34D399"));
        } else if (st.status == TunnelService.Status.CONNECTING) {
            tv.setTextColor(Color.parseColor("#FBBF24"));
        } else if (st.status == TunnelService.Status.ERROR) {
            tv.setTextColor(Color.parseColor("#F87171"));
        } else {
            tv.setTextColor(Color.parseColor("#6B7280"));
        }
    }

    private class RowAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public ListRow getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final ListRow row = getItem(position);
            if (row.isHost) {
                return buildHostView(row.profile);
            }
            return buildTunnelView(row.profile, row.tunnel);
        }

        private View buildHostView(final TunnelModels.HostProfile p) {
            TunnelService.ConnState st = (bound && tunnelService != null)
                    ? tunnelService.getHostState(p.id)
                    : new TunnelService.ConnState();

            LinearLayout card = new LinearLayout(MainActivity.this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackgroundColor(Color.parseColor("#1E2433"));
            card.setPadding(dp(BuildConfig.PHONE_UI ? 8 : 12), dp(BuildConfig.PHONE_UI ? 6 : 10), dp(BuildConfig.PHONE_UI ? 8 : 12), dp(BuildConfig.PHONE_UI ? 6 : 10));

            LinearLayout info = new LinearLayout(MainActivity.this);
            info.setOrientation(LinearLayout.VERTICAL);
            final boolean isExpanded = expandedHostIds.contains(p.id);
            info.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (expandedHostIds.contains(p.id)) {
                        expandedHostIds.remove(p.id);
                    } else {
                        expandedHostIds.add(p.id);
                    }
                    rebuildRows();
                }
            });

            TextView tvTitle = new TextView(MainActivity.this);
            String arrow = p.tunnels.isEmpty() ? "• " : (isExpanded ? "▼ " : "▶ ");
            tvTitle.setText(arrow + "HOST: " + p.name + "  [" + p.folder + "]");
            tvTitle.setTextColor(Color.parseColor("#FFFFFF"));
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, BuildConfig.PHONE_UI ? 13 : 19);
            tvTitle.setTypeface(null, Typeface.BOLD);
            info.addView(tvTitle);

            TextView tvHost = new TextView(MainActivity.this);
            tvHost.setText(p.username + "@" + p.host + ":" + p.port + "  (" + p.tunnels.size() + " tunnel)");
            tvHost.setTextColor(Color.parseColor("#93C5FD"));
            tvHost.setTextSize(TypedValue.COMPLEX_UNIT_SP, BuildConfig.PHONE_UI ? 11 : 15);
            info.addView(tvHost);

            TextView tvStatus = new TextView(MainActivity.this);
            tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, BuildConfig.PHONE_UI ? 11 : 14);
            tvStatus.setTypeface(null, Typeface.BOLD);
            applyStatusColor(tvStatus, st, "DISCONNECTED");
            info.addView(tvStatus);

            card.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button btnAddT = makeButton("+ Tunnel", "#374151");
            btnAddT.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showAddTunnelToHostDialog(p);
                }
            });
            card.addView(btnAddT);

            View sp = new View(MainActivity.this);
            card.addView(sp, new LinearLayout.LayoutParams(dp(6), 1));

            boolean active = st.status == TunnelService.Status.LIVE || st.status == TunnelService.Status.CONNECTING;
            Button btnConn = makeButton(active ? "Disconnect" : "Connect", active ? "#B91C1C" : "#2563EB");
            btnConn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (!bound || tunnelService == null) return;
                    TunnelService.ConnState cur = tunnelService.getHostState(p.id);
                    if (cur.status == TunnelService.Status.LIVE || cur.status == TunnelService.Status.CONNECTING) {
                        tunnelService.disconnectHost(p);
                    } else {
                        tunnelService.connectHost(p, true);
                    }
                    refreshUi();
                }
            });
            card.addView(btnConn);
            return card;
        }

        private View buildTunnelView(final TunnelModels.HostProfile p, final TunnelModels.TunnelConfig t) {
            final String key = new TunnelModels.TunnelItem(p, t).key();
            TunnelService.ConnState st = (bound && tunnelService != null)
                    ? tunnelService.getTunnelState(key)
                    : new TunnelService.ConnState();

            LinearLayout card = new LinearLayout(MainActivity.this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackgroundColor(Color.parseColor("#161A22"));
            card.setPadding(dp(BuildConfig.PHONE_UI ? 16 : 26), dp(BuildConfig.PHONE_UI ? 5 : 8), dp(BuildConfig.PHONE_UI ? 8 : 12), dp(BuildConfig.PHONE_UI ? 5 : 8));

            LinearLayout info = new LinearLayout(MainActivity.this);
            info.setOrientation(LinearLayout.VERTICAL);

            TextView tvTitle = new TextView(MainActivity.this);
            tvTitle.setText("↳ " + t.name);
            tvTitle.setTextColor(Color.parseColor("#E5E7EB"));
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, BuildConfig.PHONE_UI ? 13 : 18);
            tvTitle.setTypeface(null, Typeface.BOLD);
            info.addView(tvTitle);

            TextView tvRule = new TextView(MainActivity.this);
            tvRule.setText(t.summary());
            tvRule.setTextColor(Color.parseColor("#9CA3AF"));
            tvRule.setTextSize(TypedValue.COMPLEX_UNIT_SP, BuildConfig.PHONE_UI ? 11 : 15);
            info.addView(tvRule);

            TextView tvStatus = new TextView(MainActivity.this);
            tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, BuildConfig.PHONE_UI ? 11 : 14);
            tvStatus.setTypeface(null, Typeface.BOLD);
            applyStatusColor(tvStatus, st, "STOPPED");
            info.addView(tvStatus);

            card.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            boolean active = st.status == TunnelService.Status.LIVE || st.status == TunnelService.Status.CONNECTING;
            Button btnAction = makeButton(active ? "Stop" : "Start", active ? "#B91C1C" : "#059669");
            btnAction.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (!bound || tunnelService == null) return;
                    TunnelService.ConnState cur = tunnelService.getTunnelState(key);
                    if (cur.status == TunnelService.Status.LIVE || cur.status == TunnelService.Status.CONNECTING) {
                        tunnelService.stopTunnel(p, t);
                    } else {
                        tunnelService.startTunnel(p, t);
                    }
                    refreshUi();
                }
            });
            card.addView(btnAction);
            return card;
        }
    }
}
