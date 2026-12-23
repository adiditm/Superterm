package com.superterm.tunnel;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class SqlClientView extends LinearLayout {

    public interface VaultSaveCallback {
        void onSqlConnectionsChanged();
    }

    public interface LivePortsProvider {
        java.util.Set<Integer> getLiveLocalPorts();
        java.util.List<TunnelModels.TunnelConfig> getLiveLocalTunnels();
        java.util.Set<Integer> getSshJumpPorts();
    }

    private static class QueryResultTab {
        String title;
        String summary;
        boolean isError;
        List<String> columns = new ArrayList<>();
        List<List<String>> rows = new ArrayList<>();
    }

    private static class ConnTabState {
        String title;
        String selectedConnId = "";
        String sqlText = "SELECT 1;\n";
        final List<QueryResultTab> results = new ArrayList<>();
        int activeResultIndex = 0;
        Connection cachedConn;
        String cachedConnKey;
    }

    private final Context ctx;
    private final List<TunnelModels.SqlConfig> sqlConnections;
    private final List<TunnelModels.SqlConfig> visibleConnections = new ArrayList<>();
    private final VaultSaveCallback saveCallback;
    private final LivePortsProvider livePortsProvider;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newCachedThreadPool();

    private final List<ConnTabState> connTabs = new ArrayList<>();
    private int activeConnTabIndex = 0;

    private LinearLayout connTabBar;
    private Spinner connSpinner;
    private SqlEditText sqlEditor;
    private LinearLayout resultTabBar;
    private TextView resultSummaryView;
    private LinearLayout resultActionBar;
    private LinearLayout resultHeaderRow;
    private ListView resultListView;
    private ResultGridAdapter resultAdapter;
    private int[] colWidthsPx = new int[0];
    private boolean suppressingSpinner = false;
    private boolean filterLiveOnly = true;
    private Button btnFilterLive;

    public SqlClientView(
            Context context,
            List<TunnelModels.SqlConfig> sqlConnections,
            VaultSaveCallback saveCallback,
            LivePortsProvider livePortsProvider) {
        super(context);
        this.ctx = context;
        this.sqlConnections = sqlConnections;
        this.saveCallback = saveCallback;
        this.livePortsProvider = livePortsProvider;

        setOrientation(VERTICAL);
        setBackgroundColor(Color.parseColor("#111318"));

        ConnTabState first = new ConnTabState();
        first.title = "Query 1";
        connTabs.add(first);

        buildUi();
        refreshAll();
    }

    public void onConnectionsReloaded() {
        refreshSpinner();
    }

    public void shutdown() {
        for (ConnTabState tab : connTabs) {
            closeQuietly(tab.cachedConn);
            tab.cachedConn = null;
        }
        executor.shutdownNow();
    }

    private void closeQuietly(Connection c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private Button makeButton(String text, String bgHex) {
        Button b = new Button(ctx);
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
            b.setPadding(dp(11), dp(7), dp(11), dp(7));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        }
        return b;
    }

    private void buildUi() {
        // 1. Connection Tabs Bar
        HorizontalScrollView tabScroll = new HorizontalScrollView(ctx);
        tabScroll.setHorizontalScrollBarEnabled(false);
        connTabBar = new LinearLayout(ctx);
        connTabBar.setOrientation(HORIZONTAL);
        connTabBar.setGravity(Gravity.CENTER_VERTICAL);
        tabScroll.addView(connTabBar);
        addView(tabScroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. Connection Picker & Action Toolbar
        LinearLayout toolbar = new LinearLayout(ctx);
        toolbar.setOrientation(HORIZONTAL);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(0, dp(6), 0, dp(6));

        connSpinner = new Spinner(ctx);
        connSpinner.setBackgroundColor(Color.parseColor("#1E2433"));
        connSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (suppressingSpinner) return;
                ConnTabState tab = currentTab();
                if (position >= 0 && position < visibleConnections.size()) {
                    TunnelModels.SqlConfig chosen = visibleConnections.get(position);
                    tab.selectedConnId = chosen.id;
                    tab.title = chosen.name;
                    refreshConnTabs();
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        toolbar.addView(connSpinner, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Phone: row 1 = spinner + Execute, row 2 = DB management buttons (scrollable)
        final boolean phone = BuildConfig.PHONE_UI;
        final LinearLayout dbBar = phone ? new LinearLayout(ctx) : null;
        final LinearLayout dbTarget = phone ? dbBar : toolbar;

        View sp1 = new View(ctx);
        toolbar.addView(sp1, new LayoutParams(dp(6), 1));

        Button btnAddDb = makeButton("+ DB", "#1F2937");
        btnAddDb.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                showAddConnectionDialog();
            }
        });
        dbTarget.addView(btnAddDb);

        View spEdit = new View(ctx);
        dbTarget.addView(spEdit, new LayoutParams(dp(4), 1));

        Button btnEditDb = makeButton("Edit", "#374151");
        btnEditDb.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                showEditConnectionDialog();
            }
        });
        dbTarget.addView(btnEditDb);

        View spF = new View(ctx);
        dbTarget.addView(spF, new LayoutParams(dp(4), 1));

        btnFilterLive = makeButton("Live", "#2563EB");
        btnFilterLive.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                filterLiveOnly = !filterLiveOnly;
                btnFilterLive.setText(filterLiveOnly ? "Live" : "All");
                btnFilterLive.setBackgroundColor(Color.parseColor(filterLiveOnly ? "#2563EB" : "#374151"));
                refreshSpinner();
            }
        });
        dbTarget.addView(btnFilterLive);

        View sp2 = new View(ctx);
        dbTarget.addView(sp2, new LayoutParams(dp(4), 1));

        Button btnDelDb = makeButton("- DB", "#7F1D1D");
        btnDelDb.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmRemoveConnection();
            }
        });
        dbTarget.addView(btnDelDb);

        View sp3 = new View(ctx);
        toolbar.addView(sp3, new LayoutParams(dp(6), 1));

        Button btnExec = makeButton("▶ Execute", "#059669");
        btnExec.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                onExecuteClicked();
            }
        });
        toolbar.addView(btnExec);

        toolbar.setPadding(0, dp(phone ? 2 : 6), 0, dp(phone ? 2 : 6));
        addView(toolbar);
        if (phone) {
            HorizontalScrollView dbScroll = new HorizontalScrollView(ctx);
            dbScroll.setHorizontalScrollBarEnabled(false);
            dbScroll.addView(dbBar);
            addView(dbScroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        // Scrollable workspace for Editor + Results so soft keyboard never crushes the SQL editor
        ScrollView bodyScroll = new ScrollView(ctx);
        bodyScroll.setFillViewport(true);
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(VERTICAL);

        // Editor clipboard toolbar (Copy, Cut, Paste, Select All, Clear)
        LinearLayout editBar = new LinearLayout(ctx);
        editBar.setOrientation(HORIZONTAL);
        editBar.setGravity(Gravity.CENTER_VERTICAL);
        editBar.setPadding(0, dp(2), 0, dp(4));

        Button btnCopySql = makeButton("Copy", "#374151");
        btnCopySql.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                copyOrCutSelection(false);
            }
        });
        editBar.addView(btnCopySql);
        editBar.addView(makeSpacer(4));

        Button btnCutSql = makeButton("Cut", "#374151");
        btnCutSql.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                copyOrCutSelection(true);
            }
        });
        editBar.addView(btnCutSql);
        editBar.addView(makeSpacer(4));

        Button btnPasteSql = makeButton("Paste", "#374151");
        btnPasteSql.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                pasteIntoEditor();
            }
        });
        editBar.addView(btnPasteSql);
        editBar.addView(makeSpacer(4));

        Button btnSelAllSql = makeButton("Select All", "#374151");
        btnSelAllSql.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                sqlEditor.requestFocus();
                sqlEditor.selectAll();
            }
        });
        editBar.addView(btnSelAllSql);
        editBar.addView(makeSpacer(4));

        Button btnClearSql = makeButton("Clear", "#374151");
        btnClearSql.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                sqlEditor.setText("");
                sqlEditor.clearPreservedSelection();
            }
        });
        editBar.addView(btnClearSql);

        if (phone) {
            HorizontalScrollView editScroll = new HorizontalScrollView(ctx);
            editScroll.setHorizontalScrollBarEnabled(false);
            editScroll.addView(editBar);
            body.addView(editScroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        } else {
            body.addView(editBar);
        }

        // 3. Colored SQL Editor (guaranteed min height + internal scroll + preserves selection on keyboard hide)
        sqlEditor = new SqlEditText(ctx);
        sqlEditor.setBackgroundColor(Color.parseColor("#0B0D11"));
        sqlEditor.setTextColor(Color.parseColor("#E5E7EB"));
        sqlEditor.setHintTextColor(Color.parseColor("#6B7280"));
        sqlEditor.setHint("Write SQL here... (Select text to run selection, or leave unselected to run all)");
        sqlEditor.setTextSize(TypedValue.COMPLEX_UNIT_SP, phone ? 14 : 16);
        sqlEditor.setTypeface(Typeface.MONOSPACE);
        sqlEditor.setGravity(Gravity.TOP | Gravity.START);
        sqlEditor.setPadding(dp(10), dp(10), dp(10), dp(10));
        sqlEditor.setVerticalScrollBarEnabled(true);
        sqlEditor.setSingleLine(false);
        sqlEditor.setMinLines(phone ? 3 : 5);
        sqlEditor.setMaxLines(phone ? 8 : 12);
        sqlEditor.setMinHeight(dp(phone ? 84 : 140));
        sqlEditor.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        sqlEditor.setText(currentTab().sqlText);
        SqlSyntaxHighlighter.attach(sqlEditor);

        body.addView(sqlEditor, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 4. Result Tabs Bar + Copy CSV / Copy Text
        LinearLayout resHeader = new LinearLayout(ctx);
        resHeader.setOrientation(HORIZONTAL);
        resHeader.setGravity(Gravity.CENTER_VERTICAL);
        resHeader.setPadding(0, dp(6), 0, dp(4));

        HorizontalScrollView resTabScroll = new HorizontalScrollView(ctx);
        resTabScroll.setHorizontalScrollBarEnabled(false);
        resultTabBar = new LinearLayout(ctx);
        resultTabBar.setOrientation(HORIZONTAL);
        resTabScroll.addView(resultTabBar);
        resHeader.addView(resTabScroll, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        resultActionBar = new LinearLayout(ctx);
        resultActionBar.setOrientation(HORIZONTAL);

        Button btnCopyCsv = makeButton("Copy CSV", "#374151");
        btnCopyCsv.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                copyActiveResult(true);
            }
        });
        resultActionBar.addView(btnCopyCsv);

        View sp4 = new View(ctx);
        resultActionBar.addView(sp4, new LayoutParams(dp(4), 1));

        Button btnCopyText = makeButton("Copy Text", "#374151");
        btnCopyText.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                copyActiveResult(false);
            }
        });
        resultActionBar.addView(btnCopyText);

        resHeader.addView(resultActionBar);
        body.addView(resHeader);

        // 5. Result Summary + Virtualized 2D Grid (pinned header + recycled ListView rows)
        resultSummaryView = new TextView(ctx);
        resultSummaryView.setText("No query executed yet.");
        resultSummaryView.setTextColor(Color.parseColor("#9CA3AF"));
        resultSummaryView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        resultSummaryView.setPadding(dp(4), dp(2), dp(4), dp(4));
        body.addView(resultSummaryView);

        HorizontalScrollView hScroll = new HorizontalScrollView(ctx);
        hScroll.setBackgroundColor(Color.parseColor("#0B0D11"));

        LinearLayout gridWrap = new LinearLayout(ctx);
        gridWrap.setOrientation(VERTICAL);

        resultHeaderRow = new LinearLayout(ctx);
        resultHeaderRow.setOrientation(HORIZONTAL);
        resultHeaderRow.setBackgroundColor(Color.parseColor("#1E293B"));
        gridWrap.addView(resultHeaderRow, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        resultListView = new ListView(ctx);
        resultListView.setDividerHeight(1);
        resultAdapter = new ResultGridAdapter();
        resultListView.setAdapter(resultAdapter);
        gridWrap.addView(resultListView, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(phone ? 320 : 280)));

        hScroll.addView(gridWrap, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        body.addView(hScroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        bodyScroll.addView(body);
        addView(bodyScroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    }

    private ConnTabState currentTab() {
        if (activeConnTabIndex < 0 || activeConnTabIndex >= connTabs.size()) {
            activeConnTabIndex = 0;
        }
        return connTabs.get(activeConnTabIndex);
    }

    private void saveCurrentEditorToTab() {
        if (sqlEditor != null) {
            currentTab().sqlText = sqlEditor.getText().toString();
        }
    }

    private void refreshAll() {
        refreshConnTabs();
        refreshSpinner();
        refreshResultTabs();
        refreshResultTable();
    }

    private void refreshConnTabs() {
        connTabBar.removeAllViews();
        for (int i = 0; i < connTabs.size(); i++) {
            final int idx = i;
            ConnTabState tab = connTabs.get(i);
            boolean active = (i == activeConnTabIndex);

            LinearLayout pill = new LinearLayout(ctx);
            pill.setOrientation(HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setBackgroundColor(Color.parseColor(active ? "#2563EB" : "#1F2937"));
            pill.setPadding(dp(10), dp(6), dp(8), dp(6));

            TextView tv = new TextView(ctx);
            tv.setText(tab.title);
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            tv.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            tv.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (idx == activeConnTabIndex) return;
                    saveCurrentEditorToTab();
                    activeConnTabIndex = idx;
                    sqlEditor.setText(currentTab().sqlText);
                    refreshAll();
                }
            });
            pill.addView(tv);

            if (connTabs.size() > 1) {
                TextView close = new TextView(ctx);
                close.setText("  ×");
                close.setTextColor(Color.parseColor("#E5E7EB"));
                close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                close.setTypeface(null, Typeface.BOLD);
                close.setOnClickListener(new OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        saveCurrentEditorToTab();
                        ConnTabState removed = connTabs.remove(idx);
                        closeQuietly(removed.cachedConn);
                        if (activeConnTabIndex >= connTabs.size()) {
                            activeConnTabIndex = connTabs.size() - 1;
                        }
                        sqlEditor.setText(currentTab().sqlText);
                        refreshAll();
                    }
                });
                pill.addView(close);
            }

            LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            connTabBar.addView(pill, lp);
        }

        Button btnNewTab = makeButton("+ Tab", "#374151");
        btnNewTab.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                saveCurrentEditorToTab();
                ConnTabState nt = new ConnTabState();
                nt.title = "Query " + (connTabs.size() + 1);
                connTabs.add(nt);
                activeConnTabIndex = connTabs.size() - 1;
                sqlEditor.setText(nt.sqlText);
                refreshAll();
            }
        });
        connTabBar.addView(btnNewTab);
    }

    private void refreshSpinner() {
        suppressingSpinner = true;
        try {
            java.util.Set<Integer> livePorts = livePortsProvider != null
                    ? livePortsProvider.getLiveLocalPorts()
                    : java.util.Collections.<Integer>emptySet();
            java.util.Set<Integer> sshJumpPorts = livePortsProvider != null
                    ? livePortsProvider.getSshJumpPorts()
                    : java.util.Collections.<Integer>emptySet();
            java.util.List<TunnelModels.TunnelConfig> liveTunnels = livePortsProvider != null
                    ? livePortsProvider.getLiveLocalTunnels()
                    : java.util.Collections.<TunnelModels.TunnelConfig>emptyList();

            visibleConnections.clear();
            java.util.Set<Integer> coveredLocalPorts = new java.util.HashSet<>();
            for (TunnelModels.SqlConfig c : sqlConnections) {
                boolean isLocalhost = "127.0.0.1".equals(c.host) || "localhost".equalsIgnoreCase(c.host);
                if (!filterLiveOnly || !isLocalhost || livePorts.contains(c.port)) {
                    visibleConnections.add(c);
                    if (isLocalhost) {
                        coveredLocalPorts.add(c.port);
                    }
                }
            }

            // Also surface LIVE non-SSH tunnels that don't have a saved SqlConfig yet
            for (TunnelModels.TunnelConfig lt : liveTunnels) {
                if (!coveredLocalPorts.contains(lt.bindPort) && !sshJumpPorts.contains(lt.bindPort)) {
                    TunnelModels.SqlConfig stub = new TunnelModels.SqlConfig();
                    stub.id = "__tunnel_stub__:" + lt.bindPort;
                    stub.name = lt.name;
                    stub.host = "127.0.0.1";
                    stub.port = lt.bindPort;
                    stub.dbType = (lt.bindPort == 3306) ? "MySQL" : "PostgreSQL";
                    stub.user = "";
                    stub.pass = "";
                    stub.database = "";
                    visibleConnections.add(stub);
                    coveredLocalPorts.add(lt.bindPort);
                }
            }

            List<String> labels = new ArrayList<>();
            if (visibleConnections.isEmpty()) {
                labels.add(sqlConnections.isEmpty()
                        ? "(No SQL connections — tap + DB or Import .stvault)"
                        : "(No live tunnel matches saved DBs — tap 'All' or '+ DB')");
            } else {
                for (TunnelModels.SqlConfig c : visibleConnections) {
                    if (c.id != null && c.id.startsWith("__tunnel_stub__:")) {
                        labels.add("[Setup DB] " + c.name + " (127.0.0.1:" + c.port + ")");
                    } else {
                        boolean isLocalhost = "127.0.0.1".equals(c.host) || "localhost".equalsIgnoreCase(c.host);
                        String tag = (isLocalhost && !livePorts.contains(c.port)) ? "[OFFLINE] " : "";
                        labels.add(tag + c.name + " [" + c.summary() + "]");
                    }
                }
            }
            ArrayAdapter<String> ad = new ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, labels) {
                private View shrink(View v) {
                    if (BuildConfig.PHONE_UI && v instanceof TextView) {
                        TextView tv = (TextView) v;
                        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                        tv.setSingleLine(true);
                        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                        tv.setMinHeight(dp(36));
                        tv.setGravity(Gravity.CENTER_VERTICAL);
                    }
                    return v;
                }

                @Override
                public View getView(int position, View convertView, ViewGroup parent) {
                    return shrink(super.getView(position, convertView, parent));
                }

                @Override
                public View getDropDownView(int position, View convertView, ViewGroup parent) {
                    return shrink(super.getDropDownView(position, convertView, parent));
                }
            };
            ad.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            connSpinner.setAdapter(ad);

            ConnTabState tab = currentTab();
            if (!visibleConnections.isEmpty()) {
                int matchIdx = 0;
                if (tab.selectedConnId != null && !tab.selectedConnId.isEmpty()) {
                    for (int i = 0; i < visibleConnections.size(); i++) {
                        if (tab.selectedConnId.equals(visibleConnections.get(i).id)) {
                            matchIdx = i;
                            break;
                        }
                    }
                }
                connSpinner.setSelection(matchIdx);
                TunnelModels.SqlConfig active = visibleConnections.get(matchIdx);
                tab.selectedConnId = active.id;
                tab.title = active.name;
                refreshConnTabs();
            }
        } finally {
            suppressingSpinner = false;
        }
    }

    private void refreshResultTabs() {
        resultTabBar.removeAllViews();
        final ConnTabState tab = currentTab();
        for (int i = 0; i < tab.results.size(); i++) {
            final int idx = i;
            QueryResultTab rt = tab.results.get(i);
            boolean active = (i == tab.activeResultIndex);

            LinearLayout pill = new LinearLayout(ctx);
            pill.setOrientation(HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setBackgroundColor(Color.parseColor(active ? "#4F46E5" : "#1F2937"));
            pill.setPadding(dp(10), dp(5), dp(8), dp(5));

            TextView tv = new TextView(ctx);
            tv.setText(rt.title);
            tv.setTextColor(rt.isError ? Color.parseColor("#FCA5A5") : Color.WHITE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            tv.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            tv.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    tab.activeResultIndex = idx;
                    refreshResultTabs();
                    refreshResultTable();
                }
            });
            pill.addView(tv);

            TextView close = new TextView(ctx);
            close.setText("  ×");
            close.setTextColor(Color.parseColor("#D1D5DB"));
            close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            close.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    tab.results.remove(idx);
                    if (tab.activeResultIndex >= tab.results.size()) {
                        tab.activeResultIndex = Math.max(0, tab.results.size() - 1);
                    }
                    refreshResultTabs();
                    refreshResultTable();
                }
            });
            pill.addView(close);

            LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            resultTabBar.addView(pill, lp);
        }
    }

    private void refreshResultTable() {
        resultHeaderRow.removeAllViews();
        ConnTabState tab = currentTab();
        if (tab.results.isEmpty()) {
            resultSummaryView.setText("No query executed yet.");
            resultSummaryView.setTextColor(Color.parseColor("#9CA3AF"));
            colWidthsPx = new int[0];
            resultAdapter.setData(null);
            return;
        }
        if (tab.activeResultIndex < 0 || tab.activeResultIndex >= tab.results.size()) {
            tab.activeResultIndex = 0;
        }
        QueryResultTab rt = tab.results.get(tab.activeResultIndex);
        resultSummaryView.setText(rt.summary);
        resultSummaryView.setTextColor(Color.parseColor(rt.isError ? "#F87171" : "#34D399"));

        if (rt.columns.isEmpty()) {
            colWidthsPx = new int[0];
            resultAdapter.setData(null);
            return;
        }

        int cols = rt.columns.size();
        colWidthsPx = new int[cols];
        int charPx = dp(9);
        int padPx = dp(22);
        int minW = dp(70);
        int maxW = dp(260);
        for (int c = 0; c < cols; c++) {
            int maxChars = rt.columns.get(c).length();
            int sampleRows = Math.min(rt.rows.size(), 50);
            for (int r = 0; r < sampleRows; r++) {
                String v = rt.rows.get(r).get(c);
                if (v != null && v.length() > maxChars) {
                    maxChars = v.length();
                }
            }
            int w = maxChars * charPx + padPx;
            if (w < minW) w = minW;
            if (w > maxW) w = maxW;
            colWidthsPx[c] = w;

            TextView tv = makeCell(rt.columns.get(c), true, "#93C5FD", w);
            resultHeaderRow.addView(tv);
        }

        resultAdapter.setData(rt);
    }

    private TextView makeCell(String text, boolean bold, String colorHex, int widthPx) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(colorHex));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(Typeface.MONOSPACE, bold ? Typeface.BOLD : Typeface.NORMAL);
        tv.setPadding(dp(8), dp(6), dp(8), dp(6));
        tv.setSingleLine(true);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tv.setLayoutParams(new LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT));
        return tv;
    }

    private class SqlEditText extends EditText {
        int preservedStart = -1;
        int preservedEnd = -1;
        private long preserveWindowUntilMs = 0L;
        private boolean restoring = false;

        SqlEditText(Context context) {
            super(context);
        }

        boolean hasPreservedSelection() {
            int len = getText() != null ? getText().length() : 0;
            return preservedStart >= 0 && preservedEnd > preservedStart && preservedEnd <= len;
        }

        void clearPreservedSelection() {
            preservedStart = -1;
            preservedEnd = -1;
        }

        @Override
        public boolean onKeyPreIme(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_BACK && hasPreservedSelection()) {
                preserveWindowUntilMs = SystemClock.uptimeMillis() + 800L;
            }
            return super.onKeyPreIme(keyCode, event);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                preserveWindowUntilMs = 0L;
            }
            return super.onTouchEvent(event);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            // Soft keyboard closed -> window grew taller; keep selection alive if we had one
            if (oldh > 0 && h > oldh + dp(40) && hasPreservedSelection()) {
                preserveWindowUntilMs = SystemClock.uptimeMillis() + 800L;
                restoreSelectionSoon();
            }
        }

        @Override
        protected void onSelectionChanged(int selStart, int selEnd) {
            super.onSelectionChanged(selStart, selEnd);
            if (restoring) return;
            int a = Math.min(selStart, selEnd);
            int b = Math.max(selStart, selEnd);
            if (a != b) {
                preservedStart = a;
                preservedEnd = b;
            } else if (SystemClock.uptimeMillis() <= preserveWindowUntilMs && hasPreservedSelection()) {
                restoreSelectionSoon();
            } else {
                clearPreservedSelection();
            }
        }

        private void restoreSelectionSoon() {
            post(new Runnable() {
                @Override
                public void run() {
                    if (!hasPreservedSelection()) return;
                    restoring = true;
                    try {
                        requestFocus();
                        setSelection(preservedStart, preservedEnd);
                    } finally {
                        restoring = false;
                    }
                }
            });
        }
    }

    private class ResultGridAdapter extends android.widget.BaseAdapter {
        private QueryResultTab data;

        void setData(QueryResultTab data) {
            this.data = data;
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return (data == null) ? 0 : data.rows.size();
        }

        @Override
        public List<String> getItem(int position) {
            return data.rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout rowLayout;
            int cols = colWidthsPx.length;
            if (convertView instanceof LinearLayout && ((LinearLayout) convertView).getChildCount() == cols) {
                rowLayout = (LinearLayout) convertView;
            } else {
                rowLayout = new LinearLayout(ctx);
                rowLayout.setOrientation(HORIZONTAL);
                for (int c = 0; c < cols; c++) {
                    rowLayout.addView(makeCell("", false, "#E5E7EB", colWidthsPx[c]));
                }
            }
            rowLayout.setBackgroundColor(Color.parseColor(position % 2 == 0 ? "#111318" : "#161A22"));
            List<String> rowVals = getItem(position);
            for (int c = 0; c < cols; c++) {
                TextView cell = (TextView) rowLayout.getChildAt(c);
                cell.setText(c < rowVals.size() ? rowVals.get(c) : "");
            }
            return rowLayout;
        }
    }

    private TunnelModels.SqlConfig getSelectedConfig() {
        if (visibleConnections.isEmpty()) return null;
        ConnTabState tab = currentTab();
        for (TunnelModels.SqlConfig c : visibleConnections) {
            if (c.id.equals(tab.selectedConnId)) return c;
        }
        return visibleConnections.get(0);
    }

    private void onExecuteClicked() {
        final TunnelModels.SqlConfig cfg = getSelectedConfig();
        if (cfg == null) {
            Toast.makeText(ctx, "Connect an SSH tunnel first or add a direct DB.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (cfg.id != null && cfg.id.startsWith("__tunnel_stub__:")) {
            showAddConnectionDialog(cfg.name, cfg.host, cfg.port, cfg.dbType);
            return;
        }

        int selStart = Math.max(0, sqlEditor.getSelectionStart());
        int selEnd = Math.max(0, sqlEditor.getSelectionEnd());
        if (selStart > selEnd) {
            int tmp = selStart;
            selStart = selEnd;
            selEnd = tmp;
        }
        if (selStart == selEnd && sqlEditor.hasPreservedSelection()) {
            selStart = sqlEditor.preservedStart;
            selEnd = sqlEditor.preservedEnd;
        }
        String fullText = sqlEditor.getText().toString();
        String targetSql = (selStart != selEnd) ? fullText.substring(selStart, selEnd) : fullText;

        final List<String> statements = SqlSafetyChecker.splitStatements(targetSql);
        if (statements.isEmpty()) {
            Toast.makeText(ctx, "No SQL statement to execute.", Toast.LENGTH_SHORT).show();
            return;
        }

        String danger = SqlSafetyChecker.findDangerousReason(statements);
        if (danger != null) {
            new AlertDialog.Builder(ctx)
                    .setTitle("Dangerous SQL Warning")
                    .setMessage(danger + "\n\nAre you sure you want to execute?")
                    .setPositiveButton("Yes, Execute", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialog, int which) {
                            executeStatements(cfg, statements);
                        }
                    })
                    .setNegativeButton("No", null)
                    .show();
        } else {
            executeStatements(cfg, statements);
        }
    }

    private void executeStatements(final TunnelModels.SqlConfig cfg, final List<String> statements) {
        final ConnTabState targetTab = currentTab();
        resultSummaryView.setText("Executing " + statements.size() + " statement(s)...");
        resultSummaryView.setTextColor(Color.parseColor("#FBBF24"));

        executor.submit(new Runnable() {
            @Override
            public void run() {
                final List<QueryResultTab> newResults = new ArrayList<>();
                try {
                    String connKey = cfg.dbType + "|" + cfg.host + ":" + cfg.port + "/" + cfg.database + "|" + cfg.user;
                    Connection conn = null;
                    if (targetTab.cachedConn != null && connKey.equals(targetTab.cachedConnKey)) {
                        try {
                            if (!targetTab.cachedConn.isClosed()) {
                                conn = targetTab.cachedConn;
                            }
                        } catch (Throwable ignored) {
                        }
                        if (conn == null) {
                            closeQuietly(targetTab.cachedConn);
                            targetTab.cachedConn = null;
                        }
                    } else if (targetTab.cachedConn != null) {
                        closeQuietly(targetTab.cachedConn);
                        targetTab.cachedConn = null;
                    }

                    if (conn == null) {
                        Properties props = new Properties();
                        props.setProperty("user", cfg.user != null ? cfg.user : "");
                        props.setProperty("password", cfg.pass != null ? cfg.pass : "");

                        if ("PostgreSQL".equalsIgnoreCase(cfg.dbType)) {
                            String url = "jdbc:postgresql://" + cfg.host + ":" + cfg.port + "/"
                                    + (cfg.database == null ? "" : cfg.database)
                                    + "?ssl=false&sslmode=disable&connectTimeout=10&socketTimeout=30";
                            conn = new org.postgresql.Driver().connect(url, props);
                        } else {
                            String url = "jdbc:mysql://" + cfg.host + ":" + cfg.port + "/"
                                    + (cfg.database == null ? "" : cfg.database)
                                    + "?useSSL=false&connectTimeout=10000&socketTimeout=30000&characterEncoding=UTF-8";
                            conn = new com.mysql.jdbc.Driver().connect(url, props);
                        }

                        if (conn == null) {
                            throw new IllegalStateException("JDBC driver returned null connection.");
                        }
                        targetTab.cachedConn = conn;
                        targetTab.cachedConnKey = connKey;
                    }

                    try (Statement stmt = conn.createStatement()) {

                        for (int i = 0; i < statements.size(); i++) {
                            String rawSql = statements.get(i);
                            String sql = SqlSafetyChecker.applyDefaultSelectLimit(rawSql, 500);
                            QueryResultTab rt = new QueryResultTab();
                            rt.title = "Result " + (targetTab.results.size() + newResults.size() + 1);
                            long t0 = System.nanoTime();
                            try {
                                boolean hasRs = stmt.execute(sql);
                                double secs = (System.nanoTime() - t0) / 1_000_000_000.0;
                                if (hasRs) {
                                    try (ResultSet rs = stmt.getResultSet()) {
                                        ResultSetMetaData md = rs.getMetaData();
                                        int cols = md.getColumnCount();
                                        for (int col = 1; col <= cols; col++) {
                                            rt.columns.add(md.getColumnLabel(col));
                                        }
                                        int count = 0;
                                        while (rs.next()) {
                                            count++;
                                            if (rt.rows.size() < 1000) {
                                                List<String> row = new ArrayList<>(cols);
                                                for (int col = 1; col <= cols; col++) {
                                                    String v = rs.getString(col);
                                                    row.add(v != null ? v : "NULL");
                                                }
                                                rt.rows.add(row);
                                            }
                                        }
                                        rt.summary = String.format(Locale.US,
                                                "%d record(s) selected in %.3f seconds%s",
                                                count, secs, count > 1000 ? " (showing first 1000)" : "");
                                    }
                                } else {
                                    int upd = Math.max(0, stmt.getUpdateCount());
                                    String verb = SqlSafetyChecker.detectVerb(sql);
                                    String action;
                                    if ("INSERT".equals(verb)) action = "inserted";
                                    else if ("UPDATE".equals(verb)) action = "updated";
                                    else if ("DELETE".equals(verb)) action = "deleted";
                                    else action = "affected";
                                    rt.summary = String.format(Locale.US,
                                            "%d record(s) %s in %.3f seconds", upd, action, secs);
                                }
                            } catch (Throwable qErr) {
                                android.util.Log.e("SupertermSQL", "Query error", qErr);
                                rt.isError = true;
                                rt.summary = "SQL Error (" + qErr.getClass().getSimpleName() + "): "
                                        + (qErr.getMessage() != null ? qErr.getMessage() : qErr.toString());
                            }
                            newResults.add(rt);
                        }
                    }
                } catch (Throwable connErr) {
                    android.util.Log.e("SupertermSQL", "Connection error", connErr);
                    QueryResultTab errTab = new QueryResultTab();
                    errTab.title = "Error";
                    errTab.isError = true;
                    errTab.summary = "Connection Error (" + connErr.getClass().getSimpleName() + "): "
                            + (connErr.getMessage() != null ? connErr.getMessage() : connErr.toString());
                    newResults.add(errTab);
                }

                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        targetTab.results.addAll(newResults);
                        targetTab.activeResultIndex = Math.max(0, targetTab.results.size() - 1);
                        refreshResultTabs();
                        refreshResultTable();
                    }
                });
            }
        });
    }

    private void copyActiveResult(boolean asCsv) {
        ConnTabState tab = currentTab();
        if (tab.results.isEmpty() || tab.activeResultIndex >= tab.results.size()) {
            Toast.makeText(ctx, "No result to copy.", Toast.LENGTH_SHORT).show();
            return;
        }
        QueryResultTab rt = tab.results.get(tab.activeResultIndex);
        if (rt.columns.isEmpty()) {
            copyToClipboard(rt.summary);
            Toast.makeText(ctx, "Copied summary to clipboard.", Toast.LENGTH_SHORT).show();
            return;
        }

        StringBuilder sb = new StringBuilder();
        if (asCsv) {
            appendCsvRow(sb, rt.columns);
            for (List<String> row : rt.rows) {
                appendCsvRow(sb, row);
            }
        } else {
            appendTsvRow(sb, rt.columns);
            for (List<String> row : rt.rows) {
                appendTsvRow(sb, row);
            }
        }
        copyToClipboard(sb.toString());
        Toast.makeText(ctx, asCsv ? "Copied CSV to clipboard." : "Copied text to clipboard.", Toast.LENGTH_SHORT).show();
    }

    private void appendCsvRow(StringBuilder sb, List<String> vals) {
        for (int i = 0; i < vals.size(); i++) {
            if (i > 0) sb.append(',');
            String v = vals.get(i).replace("\"", "\"\"");
            sb.append('"').append(v).append('"');
        }
        sb.append('\n');
    }

    private void appendTsvRow(StringBuilder sb, List<String> vals) {
        for (int i = 0; i < vals.size(); i++) {
            if (i > 0) sb.append('\t');
            sb.append(vals.get(i));
        }
        sb.append('\n');
    }

    private View makeSpacer(int dpVal) {
        View v = new View(ctx);
        v.setLayoutParams(new LayoutParams(dp(dpVal), 1));
        return v;
    }

    private void copyOrCutSelection(boolean cut) {
        int a = Math.max(0, sqlEditor.getSelectionStart());
        int b = Math.max(0, sqlEditor.getSelectionEnd());
        if (a > b) {
            int tmp = a;
            a = b;
            b = tmp;
        }
        if (a == b && sqlEditor.hasPreservedSelection()) {
            a = sqlEditor.preservedStart;
            b = sqlEditor.preservedEnd;
        }
        android.text.Editable ed = sqlEditor.getText();
        if (ed == null || ed.length() == 0) return;

        String textToCopy;
        if (a != b && b <= ed.length()) {
            textToCopy = ed.subSequence(a, b).toString();
            if (cut) {
                ed.delete(a, b);
                sqlEditor.clearPreservedSelection();
            }
        } else {
            textToCopy = ed.toString();
            if (cut) {
                ed.clear();
                sqlEditor.clearPreservedSelection();
            }
        }
        copyToClipboard(textToCopy);
        Toast.makeText(ctx, cut ? "Cut to clipboard." : "Copied to clipboard.", Toast.LENGTH_SHORT).show();
    }

    private void pasteIntoEditor() {
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) {
            Toast.makeText(ctx, "Clipboard is empty.", Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence clipText = cm.getPrimaryClip().getItemAt(0).coerceToText(ctx);
        if (clipText == null) return;

        int a = Math.max(0, sqlEditor.getSelectionStart());
        int b = Math.max(0, sqlEditor.getSelectionEnd());
        if (a > b) {
            int tmp = a;
            a = b;
            b = tmp;
        }
        if (a == b && sqlEditor.hasPreservedSelection()) {
            a = sqlEditor.preservedStart;
            b = sqlEditor.preservedEnd;
        }
        android.text.Editable ed = sqlEditor.getText();
        if (ed != null) {
            int len = ed.length();
            a = Math.min(a, len);
            b = Math.min(b, len);
            ed.replace(a, b, clipText);
            sqlEditor.clearPreservedSelection();
        }
    }

    private void copyToClipboard(String text) {
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Superterm SQL", text));
        }
    }

    private void showAddConnectionDialog() {
        showConnectionDialog(null, "Local DB", "127.0.0.1", 3306, "MySQL");
    }

    private void showAddConnectionDialog(String preName, String preHost, int prePort, String preType) {
        showConnectionDialog(null, preName, preHost, prePort, preType);
    }

    private void showEditConnectionDialog() {
        TunnelModels.SqlConfig cfg = getSelectedConfig();
        if (cfg == null) {
            Toast.makeText(ctx, "No DB connection selected.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (cfg.id != null && cfg.id.startsWith("__tunnel_stub__:")) {
            showConnectionDialog(null, cfg.name, cfg.host, cfg.port, cfg.dbType);
            return;
        }
        showConnectionDialog(cfg, cfg.name, cfg.host, cfg.port, cfg.dbType);
    }

    private void showConnectionDialog(final TunnelModels.SqlConfig editing, String preName, String preHost, int prePort, String preType) {
        ScrollView sv = new ScrollView(ctx);
        LinearLayout layout = new LinearLayout(ctx);
        layout.setOrientation(VERTICAL);
        layout.setPadding(dp(16), dp(12), dp(16), dp(8));

        TextView lblType = new TextView(ctx);
        lblType.setText("Database Type");
        layout.addView(lblType);

        final Spinner spType = new Spinner(ctx);
        ArrayAdapter<String> typeAd = new ArrayAdapter<>(ctx, android.R.layout.simple_spinner_item, new String[]{"MySQL", "PostgreSQL"});
        typeAd.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spType.setAdapter(typeAd);
        if ("PostgreSQL".equalsIgnoreCase(preType)) {
            spType.setSelection(1);
        }
        layout.addView(spType);

        final EditText edName = addField(layout, "Connection Name", preName);
        final EditText edHost = addField(layout, "Host", preHost);
        final EditText edPort = addField(layout, "Port", String.valueOf(prePort));
        final EditText edUser = addField(layout, "Username", editing != null ? editing.user : ("PostgreSQL".equalsIgnoreCase(preType) ? "postgres" : "root"));
        final EditText edPass = addField(layout, "Password", editing != null ? editing.pass : "");
        edPass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText edDb = addField(layout, "Database", editing != null ? editing.database : "");

        final java.util.List<TunnelModels.TunnelConfig> liveTunnels = livePortsProvider != null
                ? livePortsProvider.getLiveLocalTunnels()
                : java.util.Collections.<TunnelModels.TunnelConfig>emptyList();
        if (editing == null && !liveTunnels.isEmpty()) {
            TextView lblLive = new TextView(ctx);
            lblLive.setText("Quick-fill from Live Tunnel (optional):");
            lblLive.setPadding(0, dp(8), 0, 0);
            layout.addView(lblLive, 0);

            Spinner spLive = new Spinner(ctx);
            List<String> liveLabels = new ArrayList<>();
            liveLabels.add("(Manual entry)");
            for (TunnelModels.TunnelConfig lt : liveTunnels) {
                liveLabels.add(lt.name + " (127.0.0.1:" + lt.bindPort + ")");
            }
            ArrayAdapter<String> liveAd = new ArrayAdapter<>(ctx, android.R.layout.simple_spinner_item, liveLabels);
            liveAd.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spLive.setAdapter(liveAd);
            spLive.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override
                public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                    if (pos > 0 && pos - 1 < liveTunnels.size()) {
                        TunnelModels.TunnelConfig lt = liveTunnels.get(pos - 1);
                        edName.setText(lt.name);
                        edHost.setText("127.0.0.1");
                        edPort.setText(String.valueOf(lt.bindPort));
                    }
                }

                @Override
                public void onNothingSelected(AdapterView<?> parent) {
                }
            });
            layout.addView(spLive, 1);
        }

        spType.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                String p = edPort.getText().toString().trim();
                if (position == 1 && ("3306".equals(p) || p.isEmpty())) edPort.setText("5432");
                else if (position == 0 && ("5432".equals(p) || p.isEmpty())) edPort.setText("3306");
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        sv.addView(layout);

        new AlertDialog.Builder(ctx)
                .setTitle(editing != null ? "Edit SQL Connection" : "Add SQL Connection")
                .setView(sv)
                .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        try {
                            TunnelModels.SqlConfig c = (editing != null) ? editing : new TunnelModels.SqlConfig();
                            if (editing == null) {
                                c.id = UUID.randomUUID().toString();
                            }
                            c.dbType = spType.getSelectedItem().toString();
                            c.name = edName.getText().toString().trim();
                            if (c.name.isEmpty()) c.name = c.dbType;
                            c.host = edHost.getText().toString().trim();
                            c.port = Integer.parseInt(edPort.getText().toString().trim());
                            c.user = edUser.getText().toString().trim();
                            c.pass = edPass.getText().toString();
                            c.database = edDb.getText().toString().trim();
                            if (editing == null) {
                                sqlConnections.add(c);
                            } else {
                                for (ConnTabState t : connTabs) {
                                    if (c.id.equals(t.selectedConnId)) {
                                        closeQuietly(t.cachedConn);
                                        t.cachedConn = null;
                                    }
                                }
                            }
                            currentTab().selectedConnId = c.id;
                            refreshSpinner();
                            saveCallback.onSqlConnectionsChanged();
                        } catch (Exception e) {
                            Toast.makeText(ctx, "Invalid input: " + e.getMessage(), Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmRemoveConnection() {
        final TunnelModels.SqlConfig target = getSelectedConfig();
        if (target == null) return;

        new AlertDialog.Builder(ctx)
                .setTitle("Remove Connection")
                .setMessage("Remove '" + target.name + "' (" + target.summary() + ")?")
                .setPositiveButton("Remove", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        sqlConnections.remove(target);
                        currentTab().selectedConnId = "";
                        refreshSpinner();
                        saveCallback.onSqlConnectionsChanged();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private EditText addField(LinearLayout parent, String label, String defVal) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setPadding(0, dp(6), 0, 0);
        parent.addView(tv);
        EditText et = new EditText(ctx);
        et.setText(defVal);
        et.setSingleLine(true);
        parent.addView(et);
        return et;
    }
}
