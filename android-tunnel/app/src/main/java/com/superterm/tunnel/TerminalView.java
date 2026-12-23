package com.superterm.tunnel;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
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
import android.widget.TextView;
import android.widget.Toast;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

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
        VtScreen screen;
        boolean closed = false;
    }

    private final Context ctx;
    private final HostProvider provider;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<TermTab> tabs = new ArrayList<>();
    private int activeTabIndex = -1;

    private LinearLayout tabBar;
    private TerminalScreenView screenView;
    private int termCols = 100;
    private int termRows = 28;

    public TerminalView(Context context, HostProvider provider) {
        super(context);
        this.ctx = context;
        this.provider = provider;

        setOrientation(VERTICAL);
        setBackgroundColor(Color.parseColor("#111318"));

        buildUi();
        refreshTabs();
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
        tab.screen = new VtScreen(termCols, termRows);
        tab.screen.feed("Opening SSH shell to " + profile.username + "@" + profile.host + "...\r\n");
        tabs.add(tab);
        activeTabIndex = tabs.size() - 1;
        provider.onTerminalCountChanged(tabs.size());
        refreshTabs();
        screenView.invalidate();

        svc.openShell(profile.id, termCols, termRows, new TunnelService.ShellListener() {
            @Override
            public void onOutput(final String text) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        tab.screen.feed(text);
                        if (isActiveTab(tab)) {
                            screenView.invalidate();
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
                        int idx = tabs.indexOf(tab);
                        if (idx >= 0) {
                            tabs.remove(idx);
                            if (activeTabIndex >= tabs.size()) {
                                activeTabIndex = tabs.size() - 1;
                            }
                            provider.onTerminalCountChanged(tabs.size());
                            refreshTabs();
                            screenView.invalidate();
                            Toast.makeText(ctx, tab.title + " closed (" + reason + ")", Toast.LENGTH_SHORT).show();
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
                        handle.resize(termCols, termRows, screenView.getWidth(), screenView.getHeight());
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
        if (BuildConfig.PHONE_UI) {
            b.setPadding(dp(8), 0, dp(8), 0);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            b.setMinWidth(dp(40));
            b.setMinimumWidth(dp(40));
            b.setMinHeight(dp(36));
            b.setMinimumHeight(dp(36));
        } else {
            b.setPadding(dp(10), dp(6), dp(10), dp(6));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        }
        b.setFocusable(false);
        b.setFocusableInTouchMode(false);
        return b;
    }

    public void focusTerminal() {
        if (screenView != null) {
            screenView.requestFocus();
        }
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
        tabScroll.setPadding(0, 0, 0, dp(BuildConfig.PHONE_UI ? 2 : 6));
        tabBar = new LinearLayout(ctx);
        tabBar.setOrientation(HORIZONTAL);
        tabBar.setGravity(Gravity.CENTER_VERTICAL);
        tabScroll.addView(tabBar);
        addView(tabScroll, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. 2D VT100/xterm Canvas Terminal Screen (tap anywhere to open keyboard & type directly)
        screenView = new TerminalScreenView(ctx);
        addView(screenView, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 3. Quick Keys Bar (Ctrl+C/D/Z, Tab, Esc, Arrows, F1-F10 for mc, Paste, Copy, Clear)
        HorizontalScrollView keyScroll = new HorizontalScrollView(ctx);
        keyScroll.setHorizontalScrollBarEnabled(false);
        keyScroll.setPadding(0, dp(BuildConfig.PHONE_UI ? 2 : 6), 0, dp(2));
        LinearLayout keyBar = new LinearLayout(ctx);
        keyBar.setOrientation(HORIZONTAL);

        if (BuildConfig.PHONE_UI) {
            // Phone: most-used keys first, rarely used (Ctrl+D/Z, F-keys) pushed to the right
            addKeyBtn(keyBar, "Esc", new byte[]{27});
            addKeyBtn(keyBar, "Tab", new byte[]{9});
            addKeyBtn(keyBar, "Ctrl+C", new byte[]{3});
        } else {
            addKeyBtn(keyBar, "Ctrl+C", new byte[]{3});
            addKeyBtn(keyBar, "Ctrl+D", new byte[]{4});
            addKeyBtn(keyBar, "Ctrl+Z", new byte[]{26});
            addKeyBtn(keyBar, "Tab", new byte[]{9});
            addKeyBtn(keyBar, "Esc", new byte[]{27});
        }
        addArrowBtn(keyBar, "↑", 'A');
        addArrowBtn(keyBar, "↓", 'B');
        addArrowBtn(keyBar, "←", 'D');
        addArrowBtn(keyBar, "→", 'C');
        if (BuildConfig.PHONE_UI) {
            addKeyBtn(keyBar, "Ctrl+D", new byte[]{4});
            addKeyBtn(keyBar, "Ctrl+Z", new byte[]{26});
        }
        addKeyBtn(keyBar, "F1", new byte[]{27, 'O', 'P'});
        addKeyBtn(keyBar, "F2", new byte[]{27, 'O', 'Q'});
        addKeyBtn(keyBar, "F3", new byte[]{27, 'O', 'R'});
        addKeyBtn(keyBar, "F4", new byte[]{27, 'O', 'S'});
        addKeyBtn(keyBar, "F5", new byte[]{27, '[', '1', '5', '~'});
        addKeyBtn(keyBar, "F6", new byte[]{27, '[', '1', '7', '~'});
        addKeyBtn(keyBar, "F7", new byte[]{27, '[', '1', '8', '~'});
        addKeyBtn(keyBar, "F8", new byte[]{27, '[', '1', '9', '~'});
        addKeyBtn(keyBar, "F9", new byte[]{27, '[', '2', '0', '~'});
        addKeyBtn(keyBar, "F10", new byte[]{27, '[', '2', '1', '~'});

        Button btnKbd = makeButton("Kbd", "#2563EB");
        btnKbd.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                screenView.requestFocus();
                screenView.post(new Runnable() {
                    @Override
                    public void run() {
                        InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                        if (imm != null) {
                            imm.showSoftInput(screenView, InputMethodManager.SHOW_FORCED);
                        }
                    }
                });
            }
        });
        keyBar.addView(btnKbd);
        keyBar.addView(makeSpacer(4));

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
                        cm.setPrimaryClip(ClipData.newPlainText("Superterm Terminal", tabs.get(activeTabIndex).screen.getPlainText()));
                        Toast.makeText(ctx, "Terminal screen copied.", Toast.LENGTH_SHORT).show();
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
                    tabs.get(activeTabIndex).screen.clearAll();
                    screenView.invalidate();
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

    private void addArrowBtn(LinearLayout bar, String label, final char dir) {
        Button b = makeButton(label, "#1F2937");
        b.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                sendBytes(arrowSeq(dir));
            }
        });
        bar.addView(b);
        bar.addView(makeSpacer(4));
    }

    private byte[] arrowSeq(char dir) {
        boolean app = false;
        if (activeTabIndex >= 0 && activeTabIndex < tabs.size()) {
            app = tabs.get(activeTabIndex).screen.isAppCursorKeys();
        }
        return new byte[]{27, (byte) (app ? 'O' : '['), (byte) dir};
    }

    private void sendBytes(byte[] bytes) {
        if (activeTabIndex < 0 || activeTabIndex >= tabs.size()) return;
        TermTab tab = tabs.get(activeTabIndex);
        if (tab.handle == null || tab.closed) return;
        tab.handle.write(bytes);
    }

    private boolean isHandledTerminalKey(int keyCode, KeyEvent event) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_DEL:
            case KeyEvent.KEYCODE_FORWARD_DEL:
            case KeyEvent.KEYCODE_TAB:
            case KeyEvent.KEYCODE_ESCAPE:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MOVE_HOME:
            case KeyEvent.KEYCODE_MOVE_END:
            case KeyEvent.KEYCODE_PAGE_UP:
            case KeyEvent.KEYCODE_PAGE_DOWN:
            case KeyEvent.KEYCODE_F1:
            case KeyEvent.KEYCODE_F2:
            case KeyEvent.KEYCODE_F3:
            case KeyEvent.KEYCODE_F4:
            case KeyEvent.KEYCODE_F5:
            case KeyEvent.KEYCODE_F6:
            case KeyEvent.KEYCODE_F7:
            case KeyEvent.KEYCODE_F8:
            case KeyEvent.KEYCODE_F9:
            case KeyEvent.KEYCODE_F10:
                return true;
            default:
                return event.getUnicodeChar() != 0;
        }
    }

    private boolean handleKeyToShell(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            sendBytes(new byte[]{'\r'});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DEL) {
            sendBytes(new byte[]{0x7f});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_FORWARD_DEL) {
            sendBytes(new byte[]{27, '[', '3', '~'});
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
            sendBytes(arrowSeq('A'));
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            sendBytes(arrowSeq('B'));
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            sendBytes(arrowSeq('C'));
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            sendBytes(arrowSeq('D'));
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_MOVE_HOME) {
            sendBytes(new byte[]{27, '[', 'H'});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_MOVE_END) {
            sendBytes(new byte[]{27, '[', 'F'});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_PAGE_UP) {
            sendBytes(new byte[]{27, '[', '5', '~'});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
            sendBytes(new byte[]{27, '[', '6', '~'});
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_F1) { sendBytes(new byte[]{27, 'O', 'P'}); return true; }
        if (keyCode == KeyEvent.KEYCODE_F2) { sendBytes(new byte[]{27, 'O', 'Q'}); return true; }
        if (keyCode == KeyEvent.KEYCODE_F3) { sendBytes(new byte[]{27, 'O', 'R'}); return true; }
        if (keyCode == KeyEvent.KEYCODE_F4) { sendBytes(new byte[]{27, 'O', 'S'}); return true; }
        if (keyCode == KeyEvent.KEYCODE_F5) { sendBytes(new byte[]{27, '[', '1', '5', '~'}); return true; }
        if (keyCode == KeyEvent.KEYCODE_F6) { sendBytes(new byte[]{27, '[', '1', '7', '~'}); return true; }
        if (keyCode == KeyEvent.KEYCODE_F7) { sendBytes(new byte[]{27, '[', '1', '8', '~'}); return true; }
        if (keyCode == KeyEvent.KEYCODE_F8) { sendBytes(new byte[]{27, '[', '1', '9', '~'}); return true; }
        if (keyCode == KeyEvent.KEYCODE_F9) { sendBytes(new byte[]{27, '[', '2', '0', '~'}); return true; }
        if (keyCode == KeyEvent.KEYCODE_F10) { sendBytes(new byte[]{27, '[', '2', '1', '~'}); return true; }
        int uni = event.getUnicodeChar();
        if (uni != 0) {
            if (event.isCtrlPressed() && uni >= 'a' && uni <= 'z') {
                sendBytes(new byte[]{(byte) (uni - 'a' + 1)});
                return true;
            }
            if (event.isCtrlPressed() && uni >= 'A' && uni <= 'Z') {
                sendBytes(new byte[]{(byte) (uni - 'A' + 1)});
                return true;
            }
            String ch = new String(Character.toChars(uni));
            if ("\n".equals(ch)) ch = "\r";
            sendBytes(ch.getBytes(StandardCharsets.UTF_8));
            return true;
        }
        return false;
    }

    private class TerminalScreenView extends View {
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bgPaint = new Paint();
        private final Paint cursorPaint = new Paint();
        private float charW;
        private float lineH;
        private float baselineOffset;

        TerminalScreenView(Context context) {
            super(context);
            setFocusable(true);
            setFocusableInTouchMode(true);

            textPaint.setTypeface(Typeface.MONOSPACE);
            textPaint.setTextSize(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, BuildConfig.PHONE_UI ? 11 : 15, getResources().getDisplayMetrics()));
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            charW = textPaint.measureText("M");
            lineH = (float) Math.ceil(fm.descent - fm.ascent + fm.leading);
            baselineOffset = -fm.ascent;

            cursorPaint.setColor(Color.parseColor("#60A5FA"));
            cursorPaint.setAlpha(180);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w <= 0 || h <= 0 || charW <= 0 || lineH <= 0) return;
            int newCols = Math.max(20, (int) ((w - dp(8)) / charW));
            int newRows = Math.max(8, (int) ((h - dp(8)) / lineH));
            if (newCols != termCols || newRows != termRows) {
                termCols = newCols;
                termRows = newRows;
                for (TermTab t : tabs) {
                    t.screen.resize(termCols, termRows);
                    if (t.handle != null) {
                        t.handle.resize(termCols, termRows, w, h);
                    }
                }
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawColor(VtScreen.DEFAULT_BG);
            if (activeTabIndex < 0 || activeTabIndex >= tabs.size()) {
                textPaint.setColor(VtScreen.DEFAULT_FG);
                canvas.drawText("No open terminal. Connect a host in SSH Tunnels or tap '+ Terminal'.",
                        dp(8), dp(8) + baselineOffset, textPaint);
                return;
            }

            VtScreen scr = tabs.get(activeTabIndex).screen;
            float padX = dp(4);
            float padY = dp(4);

            synchronized (scr) {
                int rCount = scr.getRows();
                int cCount = scr.getCols();
                char[][] ch = scr.getChars();
                int[][] fgs = scr.getFgs();
                int[][] bgs = scr.getBgs();

                for (int r = 0; r < rCount; r++) {
                    float top = padY + r * lineH;
                    float base = top + baselineOffset;

                    // Draw non-default background runs
                    int c = 0;
                    while (c < cCount) {
                        int bg = bgs[r][c];
                        int runEnd = c + 1;
                        while (runEnd < cCount && bgs[r][runEnd] == bg) runEnd++;
                        if (bg != VtScreen.DEFAULT_BG) {
                            bgPaint.setColor(bg);
                            canvas.drawRect(padX + c * charW, top, padX + runEnd * charW, top + lineH, bgPaint);
                        }
                        c = runEnd;
                    }

                    // Draw foreground text runs
                    c = 0;
                    while (c < cCount) {
                        int fg = fgs[r][c];
                        int runEnd = c + 1;
                        while (runEnd < cCount && fgs[r][runEnd] == fg) runEnd++;
                        boolean allSpace = true;
                        for (int k = c; k < runEnd; k++) {
                            if (ch[r][k] != ' ') {
                                allSpace = false;
                                break;
                            }
                        }
                        if (!allSpace) {
                            textPaint.setColor(fg);
                            canvas.drawText(ch[r], c, runEnd - c, padX + c * charW, base, textPaint);
                        }
                        c = runEnd;
                    }
                }

                // Draw cursor
                int cr = scr.getCurR();
                int cc = scr.getCurC();
                float cx = padX + cc * charW;
                float cy = padY + cr * lineH;
                canvas.drawRect(cx, cy, cx + charW, cy + lineH, cursorPaint);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if (event.getAction() == MotionEvent.ACTION_UP) {
                requestFocus();
                boolean sentMouse = false;
                if (activeTabIndex >= 0 && activeTabIndex < tabs.size()) {
                    VtScreen scr = tabs.get(activeTabIndex).screen;
                    if (scr.isMouseEnabled() && charW > 0 && lineH > 0) {
                        int col = Math.max(1, Math.min(scr.getCols(), (int) ((event.getX() - dp(4)) / charW) + 1));
                        int row = Math.max(1, Math.min(scr.getRows(), (int) ((event.getY() - dp(4)) / lineH) + 1));
                        sendMouseClick(col, row, scr.isSgrMouse());
                        sentMouse = true;
                    }
                }
                if (!sentMouse) {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                            if (imm != null) {
                                imm.showSoftInput(TerminalScreenView.this, InputMethodManager.SHOW_IMPLICIT);
                            }
                        }
                    });
                }
            }
            return true;
        }

        private void sendMouseClick(int col, int row, boolean sgr) {
            if (sgr) {
                String seq = "\u001B[<0;" + col + ";" + row + "M\u001B[<0;" + col + ";" + row + "m";
                sendBytes(seq.getBytes(StandardCharsets.US_ASCII));
            } else {
                int cx = Math.min(255, 32 + col);
                int cy = Math.min(255, 32 + row);
                sendBytes(new byte[]{
                        27, '[', 'M', 32, (byte) cx, (byte) cy,
                        27, '[', 'M', 35, (byte) cx, (byte) cy
                });
            }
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
                        String s = text.toString().replace('\n', '\r');
                        sendBytes(s.getBytes(StandardCharsets.UTF_8));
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
                    if (TerminalScreenView.this.dispatchKeyEvent(event)) {
                        return true;
                    }
                    return super.sendKeyEvent(event);
                }
            };
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            int keyCode = event.getKeyCode();
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                return super.dispatchKeyEvent(event);
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (handleKeyToShell(keyCode, event)) {
                    return true;
                }
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                if (isHandledTerminalKey(keyCode, event)) {
                    return true;
                }
            }
            return super.dispatchKeyEvent(event);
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
                    screenView.invalidate();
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
                    screenView.invalidate();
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
}
