package org.gorpipe.gor.driver.linkfile;

import org.gorpipe.util.Strings;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The INFO field of a V1 link file entry: {@code key=value;key2=value2}.
 *
 * Info that is not in that form (e.g. free text written before the format, or passed by the user) is read as
 * {@code INFO=<text>}.  INFO is always formatted last and takes the rest of the field, so its value may contain ';'.
 */
public final class LinkFileEntryInfo {

    /** Free text info. */
    public static final String KEY_INFO = "INFO";
    /** Serial the entry had before identical updates (REUSE) raised it.  Absent if never raised. */
    public static final String KEY_ORIGINAL_SERIAL = "ORIGINAL_SERIAL";
    /** Number of identical updates (REUSE) since ORIGINAL_SERIAL.  Serials can have gaps, so not their difference. */
    public static final String KEY_IDENTICAL_UPDATES = "IDENTICAL_UPDATES";

    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]*");

    private LinkFileEntryInfo() {}

    /**
     * Parse an info field.
     *
     * @return the key values, in field order; INFO holds the whole field if it is not in key=value form.
     */
    public static Map<String, String> parse(String info) {
        var map = new LinkedHashMap<String, String>();
        if (Strings.isNullOrEmpty(info)) {
            return map;
        }
        var parts = info.split(";", -1);
        for (int i = 0; i < parts.length; i++) {
            var part = parts[i];
            if (part.isEmpty()) {
                continue;
            }
            int eq = part.indexOf('=');
            var key = eq > 0 ? part.substring(0, eq).trim() : "";
            if (!KEY_PATTERN.matcher(key).matches()) {
                map.clear();
                map.put(KEY_INFO, info);
                return map;
            }
            if (key.equals(KEY_INFO)) {
                // INFO is free text, it takes the rest of the field.
                var rest = new StringBuilder(part.substring(eq + 1));
                for (int j = i + 1; j < parts.length; j++) {
                    rest.append(';').append(parts[j]);
                }
                map.put(KEY_INFO, rest.toString());
                return map;
            }
            map.put(key, part.substring(eq + 1));
        }
        return map;
    }

    /**
     * Format key values as an info field, INFO last.
     */
    public static String format(Map<String, String> map) {
        var sb = new StringBuilder();
        for (var e : map.entrySet()) {
            if (!e.getKey().equals(KEY_INFO)) {
                append(sb, e.getKey(), e.getValue());
            }
        }
        if (map.containsKey(KEY_INFO)) {
            append(sb, KEY_INFO, map.get(KEY_INFO));
        }
        return sb.toString();
    }

    /**
     * Normalize info passed by a user to key=value form.  ORIGINAL_SERIAL and IDENTICAL_UPDATES are managed by the
     * link file and dropped.
     */
    public static String normalizeUserInfo(String info) {
        var map = parse(info);
        map.remove(KEY_ORIGINAL_SERIAL);
        map.remove(KEY_IDENTICAL_UPDATES);
        return format(map);
    }

    private static void append(StringBuilder sb, String key, String value) {
        if (!sb.isEmpty()) {
            sb.append(';');
        }
        sb.append(key).append('=').append(value != null ? value : "");
    }
}
