package org.postgresql.util;

import java.text.MessageFormat;

/**
 * Android KitKat (API 19) compatible replacement for pgjdbc's GT,
 * avoiding java.util.Locale.Category (which requires Android API 24+).
 */
public class GT {

    private static final Object[] noargs = new Object[0];

    private GT() {
    }

    public static String tr(String message, Object... args) {
        if (message == null) {
            return "";
        }
        if (args == null || args.length == 0) {
            args = noargs;
        }
        try {
            return MessageFormat.format(message, args);
        } catch (IllegalArgumentException e) {
            return message;
        }
    }
}
