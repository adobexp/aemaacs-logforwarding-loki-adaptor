package com.adobexp.aemaacs.loki.adaptor;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** One log line ready for Loki: its stream labels, timestamp and text. Immutable. */
public final class LogEntry {

    /** Sorted, unmodifiable label set identifying the Loki stream. */
    public final Map<String, String> labels;
    public final long timestampNanos;
    public final String line;
    /** Approximate encoded size, used to cap batch sizes. */
    public final int approxBytes;

    public LogEntry(Map<String, String> labels, long timestampNanos, String line) {
        this.labels = labels;
        this.timestampNanos = timestampNanos;
        this.line = line;
        this.approxBytes = line.getBytes(StandardCharsets.UTF_8).length + 32;
    }
}
