package com.adobexp.aemaacs.loki.adaptor;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/** Process counters exposed in Prometheus text format on {@code /metrics}. */
public final class Metrics {

    public final AtomicLong requestsAccepted = new AtomicLong();
    public final AtomicLong requestsUnauthorized = new AtomicLong();
    public final AtomicLong requestsRejectedInvalid = new AtomicLong();
    public final AtomicLong requestsRejectedBusy = new AtomicLong();
    public final AtomicLong entriesReceived = new AtomicLong();
    public final AtomicLong entriesFiltered = new AtomicLong();
    public final AtomicLong entriesPushed = new AtomicLong();
    public final AtomicLong entriesDropped = new AtomicLong();
    public final AtomicLong batchesPushed = new AtomicLong();
    public final AtomicLong pushRetries = new AtomicLong();
    public final AtomicLong batchesFailed = new AtomicLong();
    public final AtomicLong lastPushSuccessEpochMs = new AtomicLong();
    private final Map<String, AtomicLong> entriesBySourceType = new ConcurrentHashMap<>();

    private volatile LongSupplier queueDepth = () -> 0;

    void bindQueueDepth(LongSupplier supplier) {
        this.queueDepth = supplier;
    }

    public long queueDepth() {
        return queueDepth.getAsLong();
    }

    void countSourceType(String sourceType, long n) {
        entriesBySourceType.computeIfAbsent(sourceType, k -> new AtomicLong()).addAndGet(n);
    }

    public String render() {
        final StringBuilder sb = new StringBuilder(2048);
        counter(sb, "aemaacs_loki_requests_total{result=\"accepted\"}", requestsAccepted);
        counter(sb, "aemaacs_loki_requests_total{result=\"unauthorized\"}", requestsUnauthorized);
        counter(sb, "aemaacs_loki_requests_total{result=\"invalid\"}", requestsRejectedInvalid);
        counter(sb, "aemaacs_loki_requests_total{result=\"busy\"}", requestsRejectedBusy);
        counter(sb, "aemaacs_loki_entries_received_total", entriesReceived);
        counter(sb, "aemaacs_loki_entries_filtered_total", entriesFiltered);
        counter(sb, "aemaacs_loki_entries_pushed_total", entriesPushed);
        counter(sb, "aemaacs_loki_entries_dropped_total", entriesDropped);
        counter(sb, "aemaacs_loki_batches_pushed_total", batchesPushed);
        counter(sb, "aemaacs_loki_push_retries_total", pushRetries);
        counter(sb, "aemaacs_loki_batches_failed_total", batchesFailed);
        for (Map.Entry<String, AtomicLong> e : entriesBySourceType.entrySet()) {
            counter(sb, "aemaacs_loki_entries_queued_total{log=\"" + e.getKey().replace("\"", "") + "\"}", e.getValue());
        }
        sb.append("aemaacs_loki_queue_depth ").append(queueDepth()).append('\n');
        sb.append("aemaacs_loki_last_push_success_epoch_ms ").append(lastPushSuccessEpochMs.get()).append('\n');
        return sb.toString();
    }

    private static void counter(StringBuilder sb, String name, AtomicLong v) {
        sb.append(name).append(' ').append(v.get()).append('\n');
    }
}
