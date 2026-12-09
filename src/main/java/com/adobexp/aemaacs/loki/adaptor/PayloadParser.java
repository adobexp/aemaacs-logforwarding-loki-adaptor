package com.adobexp.aemaacs.loki.adaptor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Converts an AEMaaCS Log Forwarding HTTPS request body into {@link LogEntry} objects.
 *
 * <p>Adobe documents the body as "a json payload that is an array of log entries", each
 * carrying {@code aem_env_id}, {@code aem_env_type}, {@code aem_program_id}, {@code aem_tier}
 * and a {@code Source-Type} (aemaccess, aemerror, aemrequest, aemdispatcher, aemhttpdaccess,
 * aemhttpderror) or {@code sourcetype=aemcdn} for CDN logs. The exact field holding the raw
 * line is not documented, so parsing is deliberately tolerant:
 * <ul>
 *   <li>body: JSON array, single JSON object, or newline-delimited / concatenated JSON;
 *       an object wrapping an array under {@code logs/records/entries/events/data} is unwrapped;</li>
 *   <li>source type: first of several field spellings, else the {@code Source-Type} request
 *       header, else {@code unknown};</li>
 *   <li>line: first of {@code message/log/msg/line/_raw/event/text}; when none exists (CDN logs
 *       are structured JSON) the entry itself, minus the metadata turned into labels, is sent
 *       as compact JSON;</li>
 *   <li>timestamp: explicit field, else parsed from the line, else receive time - clamped to a
 *       window Loki accepts so one odd entry can't get a whole batch rejected;</li>
 *   <li>level: a {@code level} label (see {@link LogShaper}), and with {@code line.reformat} the
 *       line is shaped like the in-AEM appender's ({@code *INFO* [thread] logger message}).</li>
 * </ul>
 * Adobe's connectivity check ({@code {"ping": "..."}}) is accepted but not forwarded.
 */
public final class PayloadParser {

    static final List<String> SOURCE_TYPE_FIELDS = List.of(
            "Source-Type", "source-type", "source_type", "sourcetype", "sourceType", "SourceType");
    static final List<String> MESSAGE_FIELDS = List.of(
            "message", "log", "msg", "line", "_raw", "event", "text");
    static final List<String> TIMESTAMP_FIELDS = List.of(
            "timestamp", "time", "@timestamp", "ts", "date", "datetime");
    static final List<String> WRAPPER_FIELDS = List.of(
            "logs", "records", "entries", "events", "data");

    // Adobe sends "date" as epoch seconds with a fraction (1796806537.241). Read numbers as exact
    // decimals so they are neither re-printed as 1.796806537241E9 nor lose precision.
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(JsonParser.Feature.ALLOW_COMMENTS, false)
            .configure(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, true)
            .configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false)
            .configure(JsonGenerator.Feature.WRITE_BIGDECIMAL_AS_PLAIN, true);

    private final AdaptorConfig cfg;

    public PayloadParser(AdaptorConfig cfg) {
        this.cfg = cfg;
    }

    /** Result of parsing one request. */
    public static final class Result {
        public final List<LogEntry> entries;
        public final int received;
        public final int filtered;

        Result(List<LogEntry> entries, int received, int filtered) {
            this.entries = entries;
            this.received = received;
            this.filtered = filtered;
        }
    }

    /**
     * @param body              decompressed request body
     * @param headerSourceType  value of the {@code Source-Type} request header, or null
     * @param receivedAtNanos   receive time, used when an entry has no usable timestamp
     * @throws IOException      when the body is not valid JSON
     */
    public Result parse(byte[] body, String headerSourceType, long receivedAtNanos) throws IOException {
        final List<JsonNode> items = new ArrayList<>();
        try (MappingIterator<JsonNode> it = MAPPER.readerFor(JsonNode.class).readValues(body)) {
            while (it.hasNextValue()) {
                collect(it.nextValue(), items);
            }
        } catch (RuntimeException e) {
            // MappingIterator wraps parse errors in RuntimeJsonMappingException
            throw new IOException("Invalid JSON payload: " + e.getMessage(), e);
        }

        final List<LogEntry> out = new ArrayList<>(items.size());
        int filtered = 0;
        for (JsonNode item : items) {
            final LogEntry e = toEntry(item, headerSourceType, receivedAtNanos);
            if (e == null) {
                filtered++;
            } else {
                out.add(e);
            }
        }
        return new Result(out, items.size(), filtered);
    }

    private static void collect(JsonNode node, List<JsonNode> sink) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                collect(child, sink);
            }
            return;
        }
        if (node.isObject() && firstText(node, MESSAGE_FIELDS) == null) {
            for (String w : WRAPPER_FIELDS) {
                final JsonNode inner = node.get(w);
                if (inner != null && inner.isArray() && node.size() <= 3) {
                    collect(inner, sink);
                    return;
                }
            }
        }
        sink.add(node);
    }

    /** Returns null when the entry is filtered out. */
    LogEntry toEntry(JsonNode item, String headerSourceType, long receivedAtNanos) {
        String sourceType = null;
        String sourceTypeField = null;
        if (item.isObject()) {
            for (String f : SOURCE_TYPE_FIELDS) {
                final JsonNode v = item.get(f);
                if (v != null && v.isValueNode() && !v.asText().trim().isEmpty()) {
                    sourceType = v.asText().trim();
                    sourceTypeField = f;
                    break;
                }
            }
        }
        if (sourceType == null && headerSourceType != null && !headerSourceType.trim().isEmpty()) {
            sourceType = headerSourceType.trim();
        }
        if (sourceType == null) {
            if (isPing(item)) {
                return null;
            }
            sourceType = "unknown";
        }
        final String st = sourceType.toLowerCase(Locale.ROOT);
        if (!cfg.includeSourceTypes.isEmpty() && !cfg.includeSourceTypes.contains(st)) {
            return null;
        }
        if (cfg.excludeSourceTypes.contains(st)) {
            return null;
        }

        final Map<String, String> labels = new TreeMap<>(cfg.staticLabels);
        labels.put(cfg.sourceTypeLabel, st);

        String line;
        boolean structured = false;
        long ts = -1;
        if (item.isObject()) {
            for (Map.Entry<String, String> m : cfg.fieldLabels.entrySet()) {
                final JsonNode v = item.get(m.getKey());
                if (v != null && v.isValueNode() && !v.asText().trim().isEmpty()) {
                    labels.put(m.getValue(), clip(v.asText().trim(), 128));
                }
            }
            line = firstText(item, MESSAGE_FIELDS);
            if (line == null) {
                final ObjectNode copy = ((ObjectNode) item).deepCopy();
                if (sourceTypeField != null) {
                    copy.remove(sourceTypeField);
                }
                copy.remove(cfg.fieldLabels.keySet());
                line = toJson(copy);
                structured = true;
            }
            final String tsText = firstText(item, TIMESTAMP_FIELDS);
            if (tsText != null) {
                ts = TimestampExtractor.fromValue(tsText);
            }
        } else {
            line = item.isTextual() ? item.asText() : item.toString();
        }
        if (ts <= 0) {
            ts = TimestampExtractor.fromLine(line);
        }
        ts = clamp(ts, receivedAtNanos);
        if (!cfg.levelLabel.isEmpty()) {
            labels.put(cfg.levelLabel, LogShaper.level(item, line, cfg.levelDefault));
        }
        if (cfg.lineReformat && !structured) {
            line = LogShaper.reshape(st, item, line);
        }

        return new LogEntry(Collections.unmodifiableMap(labels), ts, truncate(stripTrailingNewline(line)));
    }

    /** Adobe's endpoint check: a lone {@code {"ping": "<epoch>"}} object. */
    private static boolean isPing(JsonNode item) {
        return item.isObject() && item.size() == 1 && item.has("ping");
    }

    private static String toJson(JsonNode node) {
        try {
            return MAPPER.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            return node.toString();
        }
    }

    private long clamp(long ts, long now) {
        if (ts <= 0) {
            return now;
        }
        final long ageNs = now - ts;
        if (ageNs > cfg.maxTimestampAgeMs * 1_000_000L) {
            return now;
        }
        if (-ageNs > cfg.maxTimestampFutureMs * 1_000_000L) {
            return now;
        }
        return ts;
    }

    private static String firstText(JsonNode node, List<String> fields) {
        if (!node.isObject()) {
            return null;
        }
        for (String f : fields) {
            final JsonNode v = node.get(f);
            if (v == null || v.isNull()) {
                continue;
            }
            if (v.isTextual()) {
                return v.asText();
            }
            if (v.isBigDecimal()) {
                return v.decimalValue().toPlainString();
            }
            if (v.isNumber()) {
                return v.asText();
            }
            if (v.isContainerNode()) {
                return v.toString();
            }
        }
        return null;
    }

    private static String stripTrailingNewline(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r')) {
            end--;
        }
        return end == s.length() ? s : s.substring(0, end);
    }

    private String truncate(String s) {
        final byte[] b = s.getBytes(StandardCharsets.UTF_8);
        if (b.length <= cfg.lineMaxBytes) {
            return s;
        }
        final String marker = " ...[truncated " + b.length + " bytes]";
        int keep = Math.max(0, cfg.lineMaxBytes - marker.length());
        // Avoid cutting inside a multi-byte UTF-8 sequence.
        while (keep > 0 && (b[keep] & 0xC0) == 0x80) {
            keep--;
        }
        return new String(b, 0, keep, StandardCharsets.UTF_8) + marker;
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
