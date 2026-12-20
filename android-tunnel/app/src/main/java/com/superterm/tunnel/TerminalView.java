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
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

public class TerminalView extends LinearLayout {

    public interface HostProvider {
        TunnelService getTunnelService();
        List<TunnelModels.HostProfile> getConnectedHosts();
        void onTerminalCountChanged(int count);
    }

    private static class TermTab {
        String title;
        TunnelModels.HostProfile profile;
        TunnelService.ShellHandle handle;
        final StringBuilder buffer = new StringBuilder();
        boolean closed = false;
    }

    private static final int MAX_BUFFER_CHARS = 16000;
    private static final Pattern ANSI_OSC = Pattern.compile("\\u001B\\][^\\u0007\\u001B]*(?:\\u0007|\\u001B\\\\)");
    private static final Pattern ANSI_CSI = Pattern.compile("\\u001B\\[[0-9;?]*[ -/]*[@-~]");
    private static final Pattern ANSI_OTHER = Pattern.compile("\\u001B[@-Z\\\\-_]");

    private final Context ctx;
    private final HostProvider provider;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<TermTab> tabs = new ArrayList<>();
    private int activeTabIndex = -1;

    private LinearLayout tabBar;
    private ScrollView outScroll;
    private TerminalScreenView outView;

    public TerminalView(Context context, HostProvider provider) {
        super(context);
        this.ctx = context;
        this.provider = provider;

        setOrientation(VERTICAL);
        setBackgroundColor(Color.parseColor("#111318"));

        buildUi();
        refreshTabs();
        refreshOutput();
    }

    public int getTabCount() {
        return tabs.size();
    }

    public void openTabForHost(final TunnelModels.HostProfile profile) {
        if (profile == null) return;
        TunnelService svc = provider.getTunnelService();
        if (svc == null) return;

        int sameCount = 0;
        for (TermTab t : tabs) {
            if (t.profile.id.equals(profile.id)) sameCount++;
        }

        final TermTab tab = new TermTab();
        tab.profile = profile;
        tab.title = sameCount == 0 ? profile.name : (profile.name + " #" + (sameCount + 1));
        tab.buffer.append("Opening SSH shell to ").append(profile.username).append("@").append(profile.host).append("...\n");
        tabs.add(tab);
        activeTabIndex = tabs.size() - 1;
        provider.onTerminalCountChanged(tabs.size());
        refreshTabs();
        refreshOutput();

        svc.openShell(profile.id, new TunnelService.ShellListener() {
            @Override
            public void onOutput(final String text) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        appendOutput(tab, text);
                        if (isActiveTab(tab)) {
                            refreshOutput();
                        }
                    }
                });
            }

            @Override
            public void onClosed(final String reason) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        tab.closed = true;
                        tab.handle = null;
                        appendOutput(tab, "\n[" + reason + "]\n");
                        if (isActiveTab(tab)) {
                            refreshOutput();
                        }
                    }
                });
            }
        }, new TunnelService.ShellReadyCallback() {
            @Override
            public void onReady(final TunnelService.ShellHandle handle) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        tab.handle = handle;
                    }
                });
            }
        });
    }

    public void shutdown() {
        for (TermTab t : tabs) {
            if (t.handle != null) {
                t.handle.close();
                t.handle = null;
            }
        }
        tabs.clear();
    }

    private boolean isActiveTab(TermTab tab) {
        return activeTabIndex >= 0 && activeTabIndex < tabs.size() && tabs.get(activeTabIndex) == tab;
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
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        return b;
    }

    private View makeSpacer(int dpVal) {
        View v = new View(ctx);
        v.setLayoutParams(new LayoutParams(dp(dpVal), 1));
        return v;
    }

    private void buildUi() {
        // 1. Terminal Tabs Bar
        HorizontalScrollView tabScroll = new HorizontalScrollView(ctx);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setPadding(0, 0, 0, dp(6));
        tabBar = new LinearLayout(ctx);
        tabBar.setOrientation(HORIZONTAL);
        tabBar.setGravity(Gravity.CENTER_VERTICAL);
        tabScroll.addView(tabBar);
        addView(tabScroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. Direct-Typing Terminal Output Screen (tap anywhere to open keyboard & type directly)
        outScroll = new ScrollView(ctx);
        outScroll.setBackgroundColor(Color.parseColor("#0B0D11"));
        outScroll.setFillViewport(true);
        outScroll.setPadding(dp(10), dp(8), dp(10), dp(8));

        outView = new TerminalScreenView(ctx);
        outView.setTextColor(Color.parseColor("#E5E7EB"));
        outView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        outView.setTypeface(Typeface.MONOSPACE);
        outScroll.addView(outView, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addView(outScroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 3. Quick Keys Bar (Ctrl+C, Ctrl+D, Ctrl+Z, Tab, Esc, Arrows, Paste, Copy, Clear)
        HorizontalScrollView keyScroll = new HorizontalScrollView(ctx);
        keyScroll.setHorizontalScrollBarEnabled(false);
        keyScroll.setPadding(0, dp(6), 0, dp(2));
        LinearLayout keyBar = new LinearLayout(ctx);
        keyBar.setOrientation(HORIZONTAL);

        addKeyBtn(keyBar, "Ctrl+C", new byte[]{3});
        addKeyBtn(keyBar, "Ctrl+D", new byte[]{4});
        addKeyBtn(keyBar, "Ctrl+Z", new byte[]{26});
        addKeyBtn(keyBar, "Tab", new byte[]{9});
        addKeyBtn(keyBar, "Esc", new byte[]{27});
        addKeyBtn(keyBar, "↑", new byte[]{27, '[', 'A'});
        addKeyBtn(keyBar, "↓", new byte[]{27, '[', 'B'});
        addKeyBtn(keyBar, "←", new byte[]{27, '[', 'D'});
        addKeyBtn(keyBar, "→", new byte[]{27, '[', 'C'});

        Button btnPaste = makeButton("Paste", "#374151");
        btnPaste.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
                    CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(ctx);
                    if (t != null && t.length() > 0) {
                        sendBytes(t.toString().getBytes(StandardCharsets.UTF_8));
                    }
                }
            }
        });
        keyBar.addView(btnPaste);
        keyBar.addView(makeSpacer(4));

        Button btnCopy = makeButton("Copy", "#374151");
        btnCopy.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (activeTabIndex >= 0 && activeTabIndex < tabs.size()) {
                    ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("Superterm Terminal", tabs.get(activeTabIndex).buffer.toString()));
                        Toast.makeText(ctx, "Terminal output copied.", Toast.LENGTH_SHORT).show();
                    }
                }
            }
        });
        keyBar.addView(btnCopy);
        keyBar.addView(makeSpacer(4));

        Button btnClear = makeButton("Clear", "#374151");
        btnClear.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (activeTabIndex >= 0 && activeTabIndex < tabs.size()) {
                    tabs.get(activeTabIndex).buffer.setLength(0);
                    refreshOutput();
                }
            }
        });
        keyBar.addView(btnClear);

        keyScroll.addView(keyBar);
        addView(keyScroll);
    }

    private void addKeyBtn(LinearLayout bar, String label, final byte[] seq) {
        Button b = makeButton(label, "#1F2937");
        b.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                sendBytes(seq);
            }
        });
        bar.addView(b);
        bar.addView(makeSpacer(4));
    }

    private void sendBytes(byte[] bytes) {
        if (activeTabIndex < 0 || activeTabIndex >= tabs.size()) {
            return;
        }
        TermTab tab = tabs.get(activeTabIndex);
        if (tab.handle == null || tab.closed) {
            return;
        }
        tab.handle.write(bytes);
    }

    private boolean handleKeyToShell(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_ENTER) {
            sendBytes(new byte[]{'\n'});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DEL) {
            sendBytes(new byte[]{0x7f});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_TAB) {
            sendBytes(new byte[]{'\t'});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
            sendBytes(new byte[]{27});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            sendBytes(new byte[]{27, '[', 'A'});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            sendBytes(new byte[]{27, '[', 'B'});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            sendBytes(new byte[]{27, '[', 'C'});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            sendBytes(new byte[]{27, '[', 'D'});
            return true;
        }
        int uni = event.getUnicodeChar();
        if (uni != 0) {
            if (event.isCtrlPressed() && uni >= 'a' && uni <= 'z') {
                sendBytes(new byte[]{(byte) (uni - 'a' + 1)});
                return true;
            }
            String ch = new String(Character.toChars(uni));
            sendBytes(ch.getBytes(StandardCharsets.UTF_8));
            return true;
        }
        return false;
    }

    private class TerminalScreenView extends TextView {
        TerminalScreenView(Context context) {
            super(context);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getAction() == MotionEvent.ACTION_UP) {
                requestFocus();
                InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
                }
            }
            return true;
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return true;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_ACTION_NONE;
            return new BaseInputConnection(this, false) {
                @Override
                public boolean commitText(CharSequence text, int newCursorPosition) {
                    if (text != null && text.length() > 0) {
                        sendBytes(text.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    return true;
                }

                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    for (int i = 0; i < Math.max(1, beforeLength); i++) {
                        sendBytes(new byte[]{0x7f});
                    }
                    return true;
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        if (handleKeyToShell(event.getKeyCode(), event)) {
                            return true;
                        }
                    }
                    return super.sendKeyEvent(event);
                }
            };
        }

        @Override
        public boolean onKeyDown(int keyCode, KeyEvent event) {
            if (handleKeyToShell(keyCode, event)) {
                return true;
            }
            return super.onKeyDown(keyCode, event);
        }
    }

    private void appendOutput(TermTab tab, String raw) {
        String clean = ANSI_OSC.matcher(raw).replaceAll("");
        clean = ANSI_CSI.matcher(clean).replaceAll("");
        clean = ANSI_OTHER.matcher(clean).replaceAll("");
        clean = clean.replace("\r\n", "\n");

        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            if (c == '\r') {
                int lastNl = tab.buffer.lastIndexOf("\n");
                if (lastNl >= 0) {
                    tab.buffer.setLength(lastNl + 1);
                } else {
                    tab.buffer.setLength(0);
                }
            } else if (c == '\b') {
                if (tab.buffer.length() > 0 && tab.buffer.charAt(tab.buffer.length() - 1) != '\n') {
                    tab.buffer.deleteCharAt(tab.buffer.length() - 1);
                }
            } else {
                tab.buffer.append(c);
            }
        }

        if (tab.buffer.length() > MAX_BUFFER_CHARS) {
            tab.buffer.delete(0, tab.buffer.length() - MAX_BUFFER_CHARS);
        }
    }

    private void refreshTabs() {
        tabBar.removeAllViews();
        for (int i = 0; i < tabs.size(); i++) {
            final int idx = i;
            final TermTab t = tabs.get(i);
            boolean active = (i == activeTabIndex);

            LinearLayout pill = new LinearLayout(ctx);
            pill.setOrientation(HORIZONTAL);
            pill.setGravity(Gravity.CENTER_VERTICAL);
            pill.setBackgroundColor(Color.parseColor(active ? "#2563EB" : "#1F2937"));
            pill.setPadding(dp(10), dp(6), dp(8), dp(6));

            TextView tv = new TextView(ctx);
            tv.setText(t.title + (t.closed ? " (closed)" : ""));
            tv.setTextColor(t.closed ? Color.parseColor("#FCA5A5") : Color.WHITE);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            tv.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            tv.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    activeTabIndex = idx;
                    refreshTabs();
                    refreshOutput();
                }
            });
            pill.addView(tv);

            TextView close = new TextView(ctx);
            close.setText("  ×");
            close.setTextColor(Color.parseColor("#E5E7EB"));
            close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            close.setTypeface(null, Typeface.BOLD);
            close.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (t.handle != null) {
                        t.handle.close();
                    }
                    tabs.remove(idx);
                    if (activeTabIndex >= tabs.size()) {
                        activeTabIndex = tabs.size() - 1;
                    }
                    provider.onTerminalCountChanged(tabs.size());
                    refreshTabs();
                    refreshOutput();
                }
            });
            pill.addView(close);

            LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = dp(6);
            tabBar.addView(pill, lp);
        }

        Button btnNew = makeButton("+ Terminal", "#374151");
        btnNew.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                showPickHostDialog();
            }
        });
        tabBar.addView(btnNew);
    }

    private void showPickHostDialog() {
        final List<TunnelModels.HostProfile> connected = provider.getConnectedHosts();
        if (connected.isEmpty()) {
            Toast.makeText(ctx, "Connect a host in SSH Tunnels first.", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] names = new String[connected.size()];
        for (int i = 0; i < connected.size(); i++) {
            TunnelModels.HostProfile p = connected.get(i);
            names[i] = p.name + " (" + p.username + "@" + p.host + ":" + p.port + ")";
        }
        new AlertDialog.Builder(ctx)
                .setTitle("Open New Terminal")
                .setItems(names, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        openTabForHost(connected.get(which));
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void refreshOutput() {
        if (activeTabIndex < 0 || activeTabIndex >= tabs.size()) {
            outView.setText("No open terminal.\nConnect a host in 'SSH Tunnels' to automatically open a terminal, or tap '+ Terminal'.");
            return;
        }
        outView.setText(tabs.get(activeTabIndex).buffer.toString());
        outScroll.post(new Runnable() {
            @Override
            public void run() {
                outScroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }
}
