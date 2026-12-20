package com.superterm.tunnel;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SqlSafetyChecker {

    private static final Pattern WORD_TRUNCATE = Pattern.compile("\\bTRUNCATE\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern WORD_UPDATE = Pattern.compile("^\\s*UPDATE\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern WORD_DELETE = Pattern.compile("^\\s*DELETE\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern WORD_SELECT = Pattern.compile("^\\s*SELECT\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern WORD_WHERE = Pattern.compile("\\bWHERE\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern WORD_LIMIT = Pattern.compile("\\b(LIMIT|FETCH\\s+(FIRST|NEXT)|FOR\\s+UPDATE|INTO\\s+OUTFILE)\\b", Pattern.CASE_INSENSITIVE);

    public static List<String> splitStatements(String sql) {
        List<String> out = new ArrayList<>();
        if (sql == null || sql.trim().isEmpty()) return out;

        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;

        int n = sql.length();
        for (int i = 0; i < n; i++) {
            char c = sql.charAt(i);
            char next = (i + 1 < n) ? sql.charAt(i + 1) : '\0';

            if (inLineComment) {
                cur.append(c);
                if (c == '\n') inLineComment = false;
                continue;
            }
            if (inBlockComment) {
                cur.append(c);
                if (c == '*' && next == '/') {
                    cur.append(next);
                    i++;
                    inBlockComment = false;
                }
                continue;
            }
            if (inSingle) {
                cur.append(c);
                if (c == '\'' && next == '\'') {
                    cur.append(next);
                    i++;
                } else if (c == '\\' && next != '\0') {
                    cur.append(next);
                    i++;
                } else if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                cur.append(c);
                if (c == '"' && next == '"') {
                    cur.append(next);
                    i++;
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }

            if (c == '-' && next == '-') {
                cur.append(c).append(next);
                i++;
                inLineComment = true;
                continue;
            }
            if (c == '/' && next == '*') {
                cur.append(c).append(next);
                i++;
                inBlockComment = true;
                continue;
            }
            if (c == '\'') {
                cur.append(c);
                inSingle = true;
                continue;
            }
            if (c == '"') {
                cur.append(c);
                inDouble = true;
                continue;
            }
            if (c == ';') {
                String trimmed = cur.toString().trim();
                if (!trimmed.isEmpty()) out.add(trimmed);
                cur.setLength(0);
                continue;
            }
            cur.append(c);
        }

        String tail = cur.toString().trim();
        if (!tail.isEmpty()) out.add(tail);
        return out;
    }

    public static String stripCommentsAndStrings(String sql) {
        if (sql == null) return "";
        String noBlock = sql.replaceAll("/\\*[\\s\\S]*?\\*/", " ");
        String noLine = noBlock.replaceAll("--[^\\n]*", " ");
        return noLine.replaceAll("'(?:[^']|'')*'", "''");
    }

    /**
     * Returns a human-readable warning reason if any statement is TRUNCATE,
     * UPDATE without WHERE, or DELETE without WHERE; otherwise null.
     */
    public static String findDangerousReason(List<String> statements) {
        for (String raw : statements) {
            String clean = stripCommentsAndStrings(raw).trim();
            if (clean.isEmpty()) continue;

            if (WORD_TRUNCATE.matcher(clean).find()) {
                return "TRUNCATE statement detected:\n\n" + preview(raw);
            }
            if (WORD_UPDATE.matcher(clean).find() && !WORD_WHERE.matcher(clean).find()) {
                return "UPDATE without WHERE clause detected:\n\n" + preview(raw);
            }
            if (WORD_DELETE.matcher(clean).find() && !WORD_WHERE.matcher(clean).find()) {
                return "DELETE without WHERE clause detected:\n\n" + preview(raw);
            }
        }
        return null;
    }

    public static String detectVerb(String stmt) {
        String clean = stripCommentsAndStrings(stmt).trim().toUpperCase(Locale.US);
        if (clean.isEmpty()) return "OTHER";
        Matcher m = Pattern.compile("^([A-Z]+)").matcher(clean);
        if (m.find()) {
            return m.group(1);
        }
        return "OTHER";
    }

    public static String applyDefaultSelectLimit(String stmt, int defaultLimit) {
        String clean = stripCommentsAndStrings(stmt).trim();
        if (WORD_SELECT.matcher(clean).find() && !WORD_LIMIT.matcher(clean).find()) {
            return stmt.trim() + " LIMIT " + defaultLimit;
        }
        return stmt;
    }

    private static String preview(String s) {
        String t = s.trim();
        return t.length() > 160 ? t.substring(0, 160) + "..." : t;
    }
}
