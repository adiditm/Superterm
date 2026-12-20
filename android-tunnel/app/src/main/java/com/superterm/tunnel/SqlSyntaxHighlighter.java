package com.superterm.tunnel;

import android.graphics.Color;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.Spannable;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.widget.EditText;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SqlSyntaxHighlighter {

    private static final int COLOR_KEYWORD = Color.parseColor("#60A5FA");
    private static final int COLOR_FUNCTION = Color.parseColor("#C084FC");
    private static final int COLOR_STRING = Color.parseColor("#34D399");
    private static final int COLOR_NUMBER = Color.parseColor("#FBBF24");
    private static final int COLOR_COMMENT = Color.parseColor("#6B7280");

    private static final Pattern KEYWORDS = Pattern.compile(
            "\\b(SELECT|FROM|WHERE|INSERT|INTO|VALUES|UPDATE|SET|DELETE|CREATE|ALTER|DROP|TRUNCATE|"
                    + "TABLE|INDEX|VIEW|DATABASE|SCHEMA|JOIN|INNER|LEFT|RIGHT|FULL|OUTER|CROSS|ON|USING|"
                    + "GROUP|BY|ORDER|ASC|DESC|HAVING|LIMIT|OFFSET|FETCH|AS|AND|OR|NOT|IN|IS|NULL|"
                    + "TRUE|FALSE|DISTINCT|UNION|ALL|EXCEPT|INTERSECT|EXISTS|BETWEEN|LIKE|ILIKE|"
                    + "CASE|WHEN|THEN|ELSE|END|BEGIN|COMMIT|ROLLBACK|SHOW|DESCRIBE|EXPLAIN|USE|WITH|RETURNING)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern FUNCTIONS = Pattern.compile(
            "\\b(COUNT|SUM|AVG|MIN|MAX|COALESCE|NULLIF|CAST|CONCAT|SUBSTRING|TRIM|UPPER|LOWER|LENGTH|NOW|CURRENT_TIMESTAMP|DATE|YEAR|MONTH|DAY)\\b",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern NUMBERS = Pattern.compile("\\b\\d+(\\.\\d+)?\\b");
    private static final Pattern STRINGS = Pattern.compile("'(?:[^']|'')*'");
    private static final Pattern LINE_COMMENT = Pattern.compile("--[^\\n]*");
    private static final Pattern BLOCK_COMMENT = Pattern.compile("/\\*[\\s\\S]*?\\*/");

    public static void attach(final EditText editor) {
        editor.addTextChangedListener(new TextWatcher() {
            private boolean updating = false;

            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (updating) return;
                updating = true;
                try {
                    highlight(s);
                } finally {
                    updating = false;
                }
            }
        });
        highlight(editor.getText());
    }

    public static void highlight(Editable s) {
        if (s == null || s.length() == 0) return;

        ForegroundColorSpan[] oldFg = s.getSpans(0, s.length(), ForegroundColorSpan.class);
        for (ForegroundColorSpan span : oldFg) {
            s.removeSpan(span);
        }
        StyleSpan[] oldStyle = s.getSpans(0, s.length(), StyleSpan.class);
        for (StyleSpan span : oldStyle) {
            s.removeSpan(span);
        }

        String text = s.toString();

        applyPattern(s, KEYWORDS, text, COLOR_KEYWORD, true);
        applyPattern(s, FUNCTIONS, text, COLOR_FUNCTION, false);
        applyPattern(s, NUMBERS, text, COLOR_NUMBER, false);
        // Apply strings and comments last so they override keywords inside quotes/comments
        applyPattern(s, STRINGS, text, COLOR_STRING, false);
        applyPattern(s, LINE_COMMENT, text, COLOR_COMMENT, false);
        applyPattern(s, BLOCK_COMMENT, text, COLOR_COMMENT, false);
    }

    private static void applyPattern(Editable s, Pattern p, String text, int color, boolean bold) {
        Matcher m = p.matcher(text);
        while (m.find()) {
            s.setSpan(new ForegroundColorSpan(color), m.start(), m.end(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (bold) {
                s.setSpan(new StyleSpan(Typeface.BOLD), m.start(), m.end(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
    }
}
