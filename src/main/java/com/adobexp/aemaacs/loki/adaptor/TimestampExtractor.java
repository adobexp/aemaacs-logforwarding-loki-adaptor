package com.adobexp.aemaacs.loki.adaptor;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the event time of a forwarded log entry. Tried in order:
 * <ol>
 *   <li>an explicit timestamp field (ISO-8601 text, or epoch seconds / millis / micros / nanos);</li>
 *   <li>the AEMaaCS line formats documented by Adobe (all UTC):
 *     <ul>
 *       <li>AEM Java (aemerror): {@code 22.06.2020 18:33:30.120 [pod] *ERROR* ...}</li>
 *       <li>Apache error (aemhttpderror): {@code Fri Jul 17 02:19:48.093820 2020 [...]}</li>
 *       <li>Apache access, Dispatcher, AEM request/access: {@code 17/Jul/2020:09:14:41 +0000}</li>
 *     </ul>
 *   </li>
 * </ol>
 * Returns {@code -1} when nothing is recognised; the caller then uses the receive time.
 */
public final class TimestampExtractor {

    /** Epoch seconds/millis/nanos, with an optional fraction or exponent (1.796806537241E9). */
    private static final Pattern EPOCH_NUMBER = Pattern.compile("\\d+(?:\\.\\d*)?(?:[eE][+-]?\\d+)?");

    private static final Pattern AEM_JAVA = Pattern.compile(
            "^(\\d{2}\\.\\d{2}\\.\\d{4} \\d{2}:\\d{2}:\\d{2}\\.\\d{3})");
    private static final DateTimeFormatter AEM_JAVA_FMT =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss.SSS", Locale.ROOT);

    private static final Pattern HTTPD_ERROR = Pattern.compile(
            "^\\[?([A-Z][a-z]{2} [A-Z][a-z]{2} {1,2}\\d{1,2} \\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})? \\d{4})");

    private static final Pattern CLF = Pattern.compile(
            "(\\d{2}/[A-Z][a-z]{2}/\\d{4}:\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})? [+-]\\d{4})");
    private static final DateTimeFormatter CLF_FMT =
            DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss[.SSS] Z", Locale.ENGLISH);

    private TimestampExtractor() {
    }

    /** Parses an explicit timestamp value (text or number). */
    public static long fromValue(String text) {
        if (text == null) {
            return -1;
        }
        final String t = text.trim();
        if (t.isEmpty()) {
            return -1;
        }
        if (EPOCH_NUMBER.matcher(t).matches()) {
            try {
                return fromEpochNumber(t);
            } catch (NumberFormatException | ArithmeticException e) {
                return -1;
            }
        }
        try {
            return toNanos(OffsetDateTime.parse(t).toInstant());
        } catch (DateTimeParseException ignored) {
            // fall through
        }
        try {
            return toNanos(Instant.parse(t));
        } catch (DateTimeParseException ignored) {
            // fall through
        }
        return fromLine(t);
    }

    /**
     * Converts an epoch number of unknown unit (s, ms, us or ns, judged by the number of integer
     * digits) to nanoseconds, using exact decimal arithmetic.
     */
    static long fromEpochNumber(String raw) {
        final BigDecimal n = new BigDecimal(raw);
        if (n.signum() <= 0) {
            return -1;
        }
        final int digits = n.setScale(0, RoundingMode.DOWN).toPlainString().length();
        final int scale = digits <= 10 ? 9 : digits <= 13 ? 6 : digits <= 16 ? 3 : 0;
        return n.movePointRight(scale).setScale(0, RoundingMode.DOWN).longValueExact();
    }

    /** Extracts the timestamp from a raw AEMaaCS log line. */
    public static long fromLine(String line) {
        if (line == null || line.isEmpty()) {
            return -1;
        }
        final String head = line.length() > 256 ? line.substring(0, 256) : line;

        Matcher m = AEM_JAVA.matcher(head);
        if (m.find()) {
            try {
                return toNanos(LocalDateTime.parse(m.group(1), AEM_JAVA_FMT).toInstant(ZoneOffset.UTC));
            } catch (DateTimeParseException ignored) {
                // try the next format
            }
        }

        m = HTTPD_ERROR.matcher(head);
        if (m.find()) {
            final long ns = parseHttpdError(m.group(1));
            if (ns > 0) {
                return ns;
            }
        }

        m = CLF.matcher(head);
        if (m.find()) {
            try {
                String s = m.group(1);
                // Normalise fractional seconds to millis for the formatter.
                final int dot = s.indexOf('.');
                if (dot > 0) {
                    final int space = s.indexOf(' ', dot);
                    String frac = s.substring(dot + 1, space);
                    frac = (frac + "000").substring(0, 3);
                    s = s.substring(0, dot + 1) + frac + s.substring(space);
                }
                return toNanos(OffsetDateTime.parse(s, CLF_FMT).toInstant());
            } catch (DateTimeParseException ignored) {
                // not a match after all
            }
        }
        return -1;
    }

    private static long parseHttpdError(String s) {
        // e.g. "Fri Jul 17 02:19:48.093820 2020"
        final String[] p = s.trim().split("\\s+");
        if (p.length != 5) {
            return -1;
        }
        try {
            final String time = p[3];
            final int dot = time.indexOf('.');
            final String hms = dot > 0 ? time.substring(0, dot) : time;
            final String frac = dot > 0 ? (time.substring(dot + 1) + "000000000").substring(0, 9) : "000000000";
            final String iso = p[4] + "-" + month(p[1]) + "-" + String.format(Locale.ROOT, "%02d",
                    Integer.parseInt(p[2])) + "T" + hms + "." + frac + "Z";
            return toNanos(Instant.parse(iso));
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static String month(String mon) {
        final String all = "JanFebMarAprMayJunJulAugSepOctNovDec";
        final int i = all.indexOf(mon);
        if (i < 0 || i % 3 != 0) {
            throw new IllegalArgumentException(mon);
        }
        return String.format(Locale.ROOT, "%02d", i / 3 + 1);
    }

    static long toNanos(Instant i) {
        return i.getEpochSecond() * 1_000_000_000L + i.getNano();
    }
}
