package com.superterm.tunnel;

import android.graphics.Color;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Lightweight 2D VT100/xterm terminal emulator for Android KitKat.
 * Supports cursor addressing, scroll regions, alternate screen buffer,
 * SGR 16-color fg/bg + reverse video, and DEC line-drawing characters.
 */
public class VtScreen {

    private static final int[] PALETTE = new int[]{
            Color.parseColor("#111318"), // 0 black
            Color.parseColor("#EF4444"), // 1 red
            Color.parseColor("#22C55E"), // 2 green
            Color.parseColor("#EAB308"), // 3 yellow
            Color.parseColor("#3B82F6"), // 4 blue
            Color.parseColor("#A855F7"), // 5 magenta
            Color.parseColor("#06B6D4"), // 6 cyan
            Color.parseColor("#E5E7EB"), // 7 white
            Color.parseColor("#6B7280"), // 8 bright black
            Color.parseColor("#F87171"), // 9 bright red
            Color.parseColor("#4ADE80"), // 10 bright green
            Color.parseColor("#FDE047"), // 11 bright yellow
            Color.parseColor("#60A5FA"), // 12 bright blue
            Color.parseColor("#C084FC"), // 13 bright magenta
            Color.parseColor("#22D3EE"), // 14 bright cyan
            Color.parseColor("#FFFFFF")  // 15 bright white
    };

    public static final int DEFAULT_FG = PALETTE[7];
    public static final int DEFAULT_BG = PALETTE[0];

    private int cols;
    private int rows;

    private char[][] chars;
    private int[][] fgs;
    private int[][] bgs;

    private char[][] altChars;
    private int[][] altFgs;
    private int[][] altBgs;
    private boolean usingAlt = false;

    private final List<String> scrollback = new ArrayList<>();
    private static final int MAX_SCROLLBACK = 300;

    private int curR = 0;
    private int curC = 0;
    private int savedR = 0;
    private int savedC = 0;

    private int scrollTop = 0;
    private int scrollBot;

    private int curFg = DEFAULT_FG;
    private int curBg = DEFAULT_BG;
    private boolean bold = false;
    private boolean reverse = false;
    private boolean decLineDrawing = false;
    private boolean appCursorKeys = false;
    private boolean mouseEnabled = false;
    private boolean sgrMouse = false;

    // Parser state
    private static final int ST_TEXT = 0;
    private static final int ST_ESC = 1;
    private static final int ST_CSI = 2;
    private static final int ST_OSC = 3;
    private static final int ST_CHARSET = 4;
    private int state = ST_TEXT;
    private final StringBuilder seqBuf = new StringBuilder();
    private boolean oscEscSeen = false;

    public VtScreen(int cols, int rows) {
        this.cols = Math.max(20, cols);
        this.rows = Math.max(8, rows);
        this.scrollBot = this.rows - 1;
        this.chars = new char[this.rows][this.cols];
        this.fgs = new int[this.rows][this.cols];
        this.bgs = new int[this.rows][this.cols];
        clearGrid(this.chars, this.fgs, this.bgs);
    }

    public synchronized int getCols() { return cols; }
    public synchronized int getRows() { return rows; }
    public synchronized int getCurR() { return curR; }
    public synchronized int getCurC() { return curC; }
    public synchronized boolean isAppCursorKeys() { return appCursorKeys; }
    public synchronized boolean isMouseEnabled() { return mouseEnabled; }
    public synchronized boolean isSgrMouse() { return sgrMouse; }
    public synchronized char[][] getChars() { return chars; }
    public synchronized int[][] getFgs() { return fgs; }
    public synchronized int[][] getBgs() { return bgs; }

    public synchronized void resize(int newCols, int newRows) {
        newCols = Math.max(20, newCols);
        newRows = Math.max(8, newRows);
        if (newCols == cols && newRows == rows) return;

        char[][] nc = new char[newRows][newCols];
        int[][] nf = new int[newRows][newCols];
        int[][] nb = new int[newRows][newCols];
        clearGrid(nc, nf, nb);

        int copyR = Math.min(rows, newRows);
        int copyC = Math.min(cols, newCols);
        for (int r = 0; r < copyR; r++) {
            System.arraycopy(chars[r], 0, nc[r], 0, copyC);
            System.arraycopy(fgs[r], 0, nf[r], 0, copyC);
            System.arraycopy(bgs[r], 0, nb[r], 0, copyC);
        }
        chars = nc;
        fgs = nf;
        bgs = nb;
        cols = newCols;
        rows = newRows;
        scrollTop = 0;
        scrollBot = rows - 1;
        curR = clamp(curR, 0, rows - 1);
        curC = clamp(curC, 0, cols - 1);
    }

    public synchronized void clearAll() {
        clearGrid(chars, fgs, bgs);
        curR = 0;
        curC = 0;
    }

    public synchronized String getPlainText() {
        StringBuilder sb = new StringBuilder();
        for (String line : scrollback) {
            sb.append(line).append('\n');
        }
        for (int r = 0; r < rows; r++) {
            int last = cols - 1;
            while (last >= 0 && chars[r][last] == ' ') last--;
            for (int c = 0; c <= last; c++) sb.append(chars[r][c]);
            if (r < rows - 1) sb.append('\n');
        }
        return sb.toString();
    }

    private void clearGrid(char[][] c, int[][] f, int[][] b) {
        for (int r = 0; r < c.length; r++) {
            Arrays.fill(c[r], ' ');
            Arrays.fill(f[r], DEFAULT_FG);
            Arrays.fill(b[r], DEFAULT_BG);
        }
    }

    public synchronized void feed(String input) {
        if (input == null) return;
        for (int i = 0; i < input.length(); i++) {
            char ch = input.charAt(i);
            switch (state) {
                case ST_TEXT:
                    handleText(ch);
                    break;
                case ST_ESC:
                    handleEsc(ch);
                    break;
                case ST_CSI:
                    handleCsi(ch);
                    break;
                case ST_OSC:
                    if (ch == 7) {
                        state = ST_TEXT;
                    } else if (oscEscSeen && ch == '\\') {
                        state = ST_TEXT;
                    } else {
                        oscEscSeen = (ch == 27);
                    }
                    break;
                case ST_CHARSET:
                    decLineDrawing = (ch == '0');
                    state = ST_TEXT;
                    break;
            }
        }
    }

    private void handleText(char ch) {
        if (ch == 27) {
            state = ST_ESC;
            seqBuf.setLength(0);
            return;
        }
        if (ch == '\r') {
            curC = 0;
            return;
        }
        if (ch == '\n' || ch == 11 || ch == 12) {
            lineFeed();
            return;
        }
        if (ch == '\b') {
            if (curC > 0) curC--;
            return;
        }
        if (ch == '\t') {
            int nextTab = ((curC / 8) + 1) * 8;
            curC = Math.min(cols - 1, nextTab);
            return;
        }
        if (ch < 32) {
            return;
        }

        if (decLineDrawing) {
            ch = mapDecChar(ch);
        }
        if (curC >= cols) {
            curC = 0;
            lineFeed();
        }
        int effFg = reverse ? curBg : (bold ? brighten(curFg) : curFg);
        int effBg = reverse ? curFg : curBg;
        chars[curR][curC] = ch;
        fgs[curR][curC] = effFg;
        bgs[curR][curC] = effBg;
        curC++;
    }

    private void handleEsc(char ch) {
        if (ch == '[') {
            state = ST_CSI;
            seqBuf.setLength(0);
        } else if (ch == ']') {
            state = ST_OSC;
            oscEscSeen = false;
        } else if (ch == '(' || ch == ')') {
            state = ST_CHARSET;
        } else if (ch == '7') {
            savedR = curR;
            savedC = curC;
            state = ST_TEXT;
        } else if (ch == '8') {
            curR = clamp(savedR, 0, rows - 1);
            curC = clamp(savedC, 0, cols - 1);
            state = ST_TEXT;
        } else if (ch == 'D') {
            lineFeed();
            state = ST_TEXT;
        } else if (ch == 'E') {
            curC = 0;
            lineFeed();
            state = ST_TEXT;
        } else if (ch == 'M') {
            reverseIndex();
            state = ST_TEXT;
        } else if (ch == 'c') {
            resetAttrs();
            appCursorKeys = false;
            mouseEnabled = false;
            sgrMouse = false;
            clearAll();
            state = ST_TEXT;
        } else {
            state = ST_TEXT;
        }
    }

    private void handleCsi(char ch) {
        if (ch >= 0x40 && ch <= 0x7E) {
            execCsi(seqBuf.toString(), ch);
            state = ST_TEXT;
        } else {
            seqBuf.append(ch);
        }
    }

    private void execCsi(String rawParams, char cmd) {
        boolean priv = rawParams.startsWith("?");
        String clean = priv ? rawParams.substring(1) : rawParams;
        int[] p = parseParams(clean);

        if (priv) {
            if (cmd == 'h' || cmd == 'l') {
                boolean enable = (cmd == 'h');
                for (int code : p) {
                    if (code == 1) {
                        appCursorKeys = enable;
                    } else if (code == 1000 || code == 1002 || code == 1003) {
                        mouseEnabled = enable;
                    } else if (code == 1006) {
                        sgrMouse = enable;
                    } else if (code == 1049 || code == 1047 || code == 47) {
                        switchAltScreen(enable);
                    }
                }
            }
            return;
        }

        switch (cmd) {
            case 'A': // CUU
                curR = Math.max(scrollTop, curR - param(p, 0, 1));
                break;
            case 'B': // CUD
                curR = Math.min(scrollBot, curR + param(p, 0, 1));
                break;
            case 'C': // CUF
                curC = Math.min(cols - 1, curC + param(p, 0, 1));
                break;
            case 'D': // CUB
                curC = Math.max(0, curC - param(p, 0, 1));
                break;
            case 'E': // CNL
                curC = 0;
                curR = Math.min(scrollBot, curR + param(p, 0, 1));
                break;
            case 'F': // CPL
                curC = 0;
                curR = Math.max(scrollTop, curR - param(p, 0, 1));
                break;
            case 'G': // CHA
                curC = clamp(param(p, 0, 1) - 1, 0, cols - 1);
                break;
            case 'd': // VPA
                curR = clamp(param(p, 0, 1) - 1, 0, rows - 1);
                break;
            case 'H':
            case 'f': // CUP
                curR = clamp(param(p, 0, 1) - 1, 0, rows - 1);
                curC = clamp(param(p, 1, 1) - 1, 0, cols - 1);
                break;
            case 'J': // ED
                eraseDisplay(param(p, 0, 0));
                break;
            case 'K': // EL
                eraseLine(param(p, 0, 0));
                break;
            case 'X': // ECH
                int cnt = Math.min(cols - curC, param(p, 0, 1));
                for (int i = 0; i < cnt; i++) {
                    chars[curR][curC + i] = ' ';
                    fgs[curR][curC + i] = curFg;
                    bgs[curR][curC + i] = curBg;
                }
                break;
            case 'L': // IL
                insertLines(param(p, 0, 1));
                break;
            case 'M': // DL
                deleteLines(param(p, 0, 1));
                break;
            case '@': // ICH
                insertChars(param(p, 0, 1));
                break;
            case 'P': // DCH
                deleteChars(param(p, 0, 1));
                break;
            case 'S': // SU
                scrollUp(scrollTop, scrollBot, param(p, 0, 1));
                break;
            case 'T': // SD
                scrollDown(scrollTop, scrollBot, param(p, 0, 1));
                break;
            case 'r': // DECSTBM
                int top = param(p, 0, 1) - 1;
                int bot = (p.length >= 2 && p[1] > 0) ? (p[1] - 1) : (rows - 1);
                scrollTop = clamp(top, 0, rows - 1);
                scrollBot = clamp(bot, scrollTop, rows - 1);
                curR = 0;
                curC = 0;
                break;
            case 's':
                savedR = curR;
                savedC = curC;
                break;
            case 'u':
                curR = clamp(savedR, 0, rows - 1);
                curC = clamp(savedC, 0, cols - 1);
                break;
            case 'm':
                applySgr(p);
                break;
        }
    }

    private void switchAltScreen(boolean toAlt) {
        if (toAlt == usingAlt) return;
        if (toAlt) {
            altChars = chars;
            altFgs = fgs;
            altBgs = bgs;
            chars = new char[rows][cols];
            fgs = new int[rows][cols];
            bgs = new int[rows][cols];
            clearGrid(chars, fgs, bgs);
            usingAlt = true;
        } else {
            if (altChars != null) {
                chars = altChars;
                fgs = altFgs;
                bgs = altBgs;
                if (chars.length != rows || chars[0].length != cols) {
                    int tr = rows, tc = cols;
                    rows = chars.length;
                    cols = chars[0].length;
                    resize(tc, tr);
                }
            }
            altChars = null;
            altFgs = null;
            altBgs = null;
            usingAlt = false;
        }
        curR = clamp(curR, 0, rows - 1);
        curC = clamp(curC, 0, cols - 1);
    }

    private void applySgr(int[] p) {
        if (p.length == 0) {
            resetAttrs();
            return;
        }
        for (int i = 0; i < p.length; i++) {
            int code = p[i];
            if (code == 0) resetAttrs();
            else if (code == 1) bold = true;
            else if (code == 22) bold = false;
            else if (code == 7) reverse = true;
            else if (code == 27) reverse = false;
            else if (code >= 30 && code <= 37) curFg = PALETTE[code - 30];
            else if (code == 39) curFg = DEFAULT_FG;
            else if (code >= 40 && code <= 47) curBg = PALETTE[code - 40];
            else if (code == 49) curBg = DEFAULT_BG;
            else if (code >= 90 && code <= 97) curFg = PALETTE[code - 90 + 8];
            else if (code >= 100 && code <= 107) curBg = PALETTE[code - 100 + 8];
            else if (code == 38 || code == 48) {
                boolean isFg = (code == 38);
                if (i + 2 < p.length && p[i + 1] == 5) {
                    int idx = p[i + 2];
                    int col = color256(idx);
                    if (isFg) curFg = col; else curBg = col;
                    i += 2;
                } else if (i + 4 < p.length && p[i + 1] == 2) {
                    int col = Color.rgb(clamp(p[i + 2], 0, 255), clamp(p[i + 3], 0, 255), clamp(p[i + 4], 0, 255));
                    if (isFg) curFg = col; else curBg = col;
                    i += 4;
                }
            }
        }
    }

    private void resetAttrs() {
        curFg = DEFAULT_FG;
        curBg = DEFAULT_BG;
        bold = false;
        reverse = false;
    }

    private void lineFeed() {
        if (curR == scrollBot) {
            scrollUp(scrollTop, scrollBot, 1);
        } else if (curR < rows - 1) {
            curR++;
        }
    }

    private void reverseIndex() {
        if (curR == scrollTop) {
            scrollDown(scrollTop, scrollBot, 1);
        } else if (curR > 0) {
            curR--;
        }
    }

    private void scrollUp(int top, int bot, int n) {
        n = Math.min(n, bot - top + 1);
        for (int k = 0; k < n; k++) {
            if (!usingAlt && top == 0) {
                scrollback.add(new String(chars[0]).replaceFirst("\\s+$", ""));
                if (scrollback.size() > MAX_SCROLLBACK) scrollback.remove(0);
            }
            for (int r = top; r < bot; r++) {
                chars[r] = chars[r + 1];
                fgs[r] = fgs[r + 1];
                bgs[r] = bgs[r + 1];
            }
            chars[bot] = new char[cols];
            fgs[bot] = new int[cols];
            bgs[bot] = new int[cols];
            Arrays.fill(chars[bot], ' ');
            Arrays.fill(fgs[bot], DEFAULT_FG);
            Arrays.fill(bgs[bot], DEFAULT_BG);
        }
    }

    private void scrollDown(int top, int bot, int n) {
        n = Math.min(n, bot - top + 1);
        for (int k = 0; k < n; k++) {
            for (int r = bot; r > top; r--) {
                chars[r] = chars[r - 1];
                fgs[r] = fgs[r - 1];
                bgs[r] = bgs[r - 1];
            }
            chars[top] = new char[cols];
            fgs[top] = new int[cols];
            bgs[top] = new int[cols];
            Arrays.fill(chars[top], ' ');
            Arrays.fill(fgs[top], DEFAULT_FG);
            Arrays.fill(bgs[top], DEFAULT_BG);
        }
    }

    private void insertLines(int n) {
        if (curR < scrollTop || curR > scrollBot) return;
        scrollDown(curR, scrollBot, n);
    }

    private void deleteLines(int n) {
        if (curR < scrollTop || curR > scrollBot) return;
        scrollUp(curR, scrollBot, n);
    }

    private void insertChars(int n) {
        n = Math.min(n, cols - curC);
        for (int c = cols - 1; c >= curC + n; c--) {
            chars[curR][c] = chars[curR][c - n];
            fgs[curR][c] = fgs[curR][c - n];
            bgs[curR][c] = bgs[curR][c - n];
        }
        for (int c = curC; c < curC + n; c++) {
            chars[curR][c] = ' ';
            fgs[curR][c] = curFg;
            bgs[curR][c] = curBg;
        }
    }

    private void deleteChars(int n) {
        n = Math.min(n, cols - curC);
        for (int c = curC; c < cols - n; c++) {
            chars[curR][c] = chars[curR][c + n];
            fgs[curR][c] = fgs[curR][c + n];
            bgs[curR][c] = bgs[curR][c + n];
        }
        for (int c = cols - n; c < cols; c++) {
            chars[curR][c] = ' ';
            fgs[curR][c] = curFg;
            bgs[curR][c] = curBg;
        }
    }

    private void eraseDisplay(int mode) {
        if (mode == 2 || mode == 3) {
            clearGrid(chars, fgs, bgs);
        } else if (mode == 0) {
            eraseLine(0);
            for (int r = curR + 1; r < rows; r++) {
                Arrays.fill(chars[r], ' ');
                Arrays.fill(fgs[r], DEFAULT_FG);
                Arrays.fill(bgs[r], DEFAULT_BG);
            }
        } else if (mode == 1) {
            eraseLine(1);
            for (int r = 0; r < curR; r++) {
                Arrays.fill(chars[r], ' ');
                Arrays.fill(fgs[r], DEFAULT_FG);
                Arrays.fill(bgs[r], DEFAULT_BG);
            }
        }
    }

    private void eraseLine(int mode) {
        int start = (mode == 0) ? curC : 0;
        int end = (mode == 1) ? curC + 1 : cols;
        for (int c = start; c < Math.min(end, cols); c++) {
            chars[curR][c] = ' ';
            fgs[curR][c] = curFg;
            bgs[curR][c] = curBg;
        }
    }

    private int[] parseParams(String s) {
        if (s.isEmpty()) return new int[0];
        String[] parts = s.split(";", -1);
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = parts[i].isEmpty() ? 0 : Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                out[i] = 0;
            }
        }
        return out;
    }

    private int param(int[] p, int idx, int def) {
        return (idx < p.length && p[idx] > 0) ? p[idx] : def;
    }

    private int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private int brighten(int fg) {
        for (int i = 0; i < 8; i++) {
            if (fg == PALETTE[i]) return PALETTE[i + 8];
        }
        return fg;
    }

    private int color256(int idx) {
        if (idx >= 0 && idx < 16) return PALETTE[idx];
        if (idx >= 16 && idx < 232) {
            int n = idx - 16;
            int r = (n / 36) * 51;
            int g = ((n / 6) % 6) * 51;
            int b = (n % 6) * 51;
            return Color.rgb(r, g, b);
        }
        if (idx >= 232 && idx <= 255) {
            int g = 8 + (idx - 232) * 10;
            return Color.rgb(g, g, g);
        }
        return DEFAULT_FG;
    }

    private char mapDecChar(char c) {
        switch (c) {
            case 'j': return '┘';
            case 'k': return '┐';
            case 'l': return '┌';
            case 'm': return '└';
            case 'n': return '┼';
            case 'q': return '─';
            case 't': return '├';
            case 'u': return '┤';
            case 'v': return '┴';
            case 'w': return '┬';
            case 'x': return '│';
            case 'a': return '▒';
            default: return c;
        }
    }
}
