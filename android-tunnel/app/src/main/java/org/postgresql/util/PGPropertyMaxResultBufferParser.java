package org.postgresql.util;

/**
 * Android-compatible replacement for pgjdbc's PGPropertyMaxResultBufferParser
 * that uses Runtime.getRuntime().maxMemory() instead of java.lang.management.ManagementFactory.
 */
public class PGPropertyMaxResultBufferParser {

    public static long parseProperty(String value) throws PSQLException {
        if (value == null || value.trim().isEmpty()) {
            return Long.MAX_VALUE;
        }
        String v = value.trim().toLowerCase();
        long maxHeap = Runtime.getRuntime().maxMemory();
        try {
            if (v.endsWith("%") || v.endsWith("p") || v.endsWith("pct") || v.endsWith("percent")) {
                String num = v.replaceAll("[^0-9.]", "");
                double pct = Double.parseDouble(num);
                return (long) (maxHeap * (pct / 100.0));
            }
            long mult = 1L;
            if (v.endsWith("k") || v.endsWith("kb")) {
                mult = 1024L;
                v = v.replaceAll("[^0-9]", "");
            } else if (v.endsWith("m") || v.endsWith("mb")) {
                mult = 1024L * 1024L;
                v = v.replaceAll("[^0-9]", "");
            } else if (v.endsWith("g") || v.endsWith("gb")) {
                mult = 1024L * 1024L * 1024L;
                v = v.replaceAll("[^0-9]", "");
            } else if (v.endsWith("t") || v.endsWith("tb")) {
                mult = 1024L * 1024L * 1024L * 1024L;
                v = v.replaceAll("[^0-9]", "");
            }
            long result = Long.parseLong(v) * mult;
            if (result > maxHeap * 0.9) {
                result = (long) (maxHeap * 0.9);
            }
            return result;
        } catch (Exception e) {
            throw new PSQLException("Invalid maxResultBuffer value: " + value, PSQLState.SYNTAX_ERROR);
        }
    }
}
