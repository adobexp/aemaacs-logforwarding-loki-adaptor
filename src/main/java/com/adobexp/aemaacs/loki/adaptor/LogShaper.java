package com.adobexp.aemaacs.loki.adaptor;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Derives the log level of an AEMaaCS entry and reshapes its line so that forwarded logs read
 * the same in Grafana as logs pushed straight to Loki by the in-AEM appender.
 *
 * <p>Level, first match wins:
 * <ol>
 *   <li>the entry's {@code level} field: AEM ({@code INFO}, {@code WARN}) or Apache
 *       ({@code ssl:warn}, {@code core:notice}, {@code mpm_worker:trace3}); the module prefix is ignored;</li>
 *   <li>an AEM {@code *LEVEL*} marker near the start of the line;</li>
 *   <li>the HTTP status in {@code code}/{@code status}: 5xx = ERROR, 4xx = WARN, otherwise INFO
 *       (access, request and dispatcher logs carry no level);</li>
 *   <li>the configured default.</li>
 * </ol>
 * Apache's eight levels collapse onto the five AEM uses: emerg/alert/crit/error = ERROR,
 * warn = WARN, notice/info = INFO, debug = DEBUG, trace1-8 = TRACE.
 */
final class LogShaper {

    /**
     * {@code 09.12.2026 08:55:37.241 [pod-name] *INFO* } in front of {@code [thread] logger message}.
     * Timestamp and pod are optional so a bare {@code *INFO* ...} line is handled the same way.
     */
    private static final Pattern AEM_ERROR_PREFIX = Pattern.compile(
            "^(?:\\d{2}\\.\\d{2}\\.\\d{4} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} \\[[^\\]\\r\\n]*\\] )?"
            + "\\*(?:TRACE|DEBUG|INFO|WARN|ERROR)\\* ");
    private static final Pattern AEM_LEVEL_MARKER = Pattern.compile("\\*(TRACE|DEBUG|INFO|WARN|ERROR)\\*");
    private static final int MARKER_SEARCH_CHARS = 200;

    private LogShaper() {
    }

    /** Level for the entry, upper case; never null. */
    static String level(JsonNode item, String line, String fallback) {
        if (item != null && item.isObject()) {
            final String fromField = normalise(text(item, "level"));
            if (fromField != null) {
                return fromField;
            }
        }
        if (line != null) {
            final Matcher m = AEM_LEVEL_MARKER.matcher(line);
            m.region(0, Math.min(line.length(), MARKER_SEARCH_CHARS));
            if (m.find()) {
                return m.group(1);
            }
        }
        if (item != null && item.isObject()) {
            final int status = status(item);
            if (status >= 500) {
                return "ERROR";
            }
            if (status >= 400) {
                return "WARN";
            }
            if (status >= 100) {
                return "INFO";
            }
        }
        return fallback;
    }

    /** Maps an AEM or Apache level (optionally {@code module:level}) to ERROR/WARN/INFO/DEBUG/TRACE, or null. */
    static String normalise(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        final int colon = s.lastIndexOf(':');
        if (colon >= 0) {
            s = s.substring(colon + 1);
        }
        s = s.toLowerCase(Locale.ROOT);
        switch (s) {
            case "emerg":
            case "emergency":
            case "alert":
            case "crit":
            case "critical":
            case "fatal":
            case "severe":
            case "err":
            case "error":
                return "ERROR";
            case "warn":
            case "warning":
                return "WARN";
            case "notice":
            case "info":
            case "information":
                return "INFO";
            case "debug":
                return "DEBUG";
            default:
                return s.startsWith("trace") ? "TRACE" : null;
        }
    }

    /**
     * Reshapes the line taken from the entry's message field. Whatever Loki already shows next to
     * the line (time, {@code level} label, {@code host} label) is not repeated in it:
     * <ul>
     *   <li>AEM error.log: drops the leading timestamp, pod name and {@code *LEVEL*} marker,
     *       leaving {@code [thread] logger message};</li>
     *   <li>Apache error log: puts back the module, pid and client that Adobe sends as separate
     *       fields, without the level: {@code [ssl] [pid 1:tid 1] [client 1.2.3.4] message}.</li>
     * </ul>
     * Anything else is returned unchanged.
     */
    static String reshape(String sourceType, JsonNode item, String line) {
        final Matcher m = AEM_ERROR_PREFIX.matcher(line);
        if (m.find()) {
            return line.substring(m.end());
        }
        if (sourceType.endsWith("httpderror") && item != null && item.isObject()) {
            final StringBuilder b = new StringBuilder(line.length() + 64);
            appendBracketed(b, "", module(text(item, "level")));
            appendBracketed(b, "pid ", text(item, "pid"));
            appendBracketed(b, "client ", text(item, "client"));
            return b.length() == 0 ? line : b.append(line).toString();
        }
        return line;
    }

    /** {@code ssl} from {@code ssl:warn}; null when the value has no module part. */
    private static String module(String level) {
        if (level == null) {
            return null;
        }
        final int colon = level.lastIndexOf(':');
        return colon > 0 ? level.substring(0, colon) : null;
    }

    private static void appendBracketed(StringBuilder b, String prefix, String value) {
        if (value != null && !value.isEmpty() && !"-".equals(value)) {
            b.append('[').append(prefix).append(value).append("] ");
        }
    }

    private static int status(JsonNode item) {
        for (String f : new String[] {"code", "status"}) {
            final String v = text(item, f);
            if (v != null) {
                try {
                    return Integer.parseInt(v);
                } catch (NumberFormatException ignored) {
                    // not a status code
                }
            }
        }
        return -1;
    }

    private static String text(JsonNode item, String field) {
        final JsonNode v = item.get(field);
        if (v == null || !v.isValueNode() || v.isNull()) {
            return null;
        }
        final String s = v.asText().trim();
        return s.isEmpty() ? null : s;
    }
}
