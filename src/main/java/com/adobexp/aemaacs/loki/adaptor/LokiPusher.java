package com.adobexp.aemaacs.loki.adaptor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.GZIPOutputStream;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;

/**
 * Bounded in-memory queue plus pusher threads that batch entries into Loki push requests.
 *
 * <ul>
 *   <li>{@link #offerAll} is all-or-nothing: when the queue can't take the whole request it
 *       returns false and the HTTP layer answers 503, so the sender retries instead of the
 *       adaptor silently losing part of a payload.</li>
 *   <li>Each batch is pushed as gzipped JSON. Network errors, 429 and 5xx are retried with
 *       exponential backoff (the pusher thread holds the batch, which naturally applies
 *       back-pressure). Other 4xx responses mean Loki rejected the content: the batch is
 *       logged and dropped, because retrying would fail forever.</li>
 * </ul>
 */
public final class LokiPusher {

    private static final Logger LOG = Logger.getLogger(LokiPusher.class.getName());
    private static final JsonFactory JSON = new JsonFactory();

    private final AdaptorConfig cfg;
    private final Metrics metrics;
    private final BlockingQueue<LogEntry> queue;
    private final HttpClient http;
    private final URI pushUri;
    private final String authHeader;
    private final List<Thread> threads = new ArrayList<>();
    private final Object offerLock = new Object();
    private volatile boolean running;
    private volatile boolean draining;

    public LokiPusher(AdaptorConfig cfg, Metrics metrics) {
        this.cfg = cfg;
        this.metrics = metrics;
        this.queue = new ArrayBlockingQueue<>(cfg.queueCapacity);
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.pushUri = URI.create(cfg.lokiUrl);
        this.authHeader = cfg.lokiUsername.isEmpty() ? null : "Basic " + Base64.getEncoder()
                .encodeToString((cfg.lokiUsername + ":" + cfg.lokiPassword).getBytes(StandardCharsets.UTF_8));
        metrics.bindQueueDepth(queue::size);
    }

    public void start() {
        running = true;
        for (int i = 0; i < cfg.pusherThreads; i++) {
            final Thread t = new Thread(this::loop, "loki-pusher-" + (i + 1));
            t.setDaemon(false);
            t.start();
            threads.add(t);
        }
    }

    /** Enqueues every entry, or none of them when there isn't room for all. */
    public boolean offerAll(List<LogEntry> entries) {
        if (entries.isEmpty()) {
            return true;
        }
        synchronized (offerLock) {
            if (!running || draining || queue.remainingCapacity() < entries.size()) {
                return false;
            }
            for (LogEntry e : entries) {
                queue.add(e);
            }
        }
        for (LogEntry e : entries) {
            metrics.countSourceType(e.labels.getOrDefault(cfg.sourceTypeLabel, "unknown"), 1);
        }
        return true;
    }

    public int queueSize() {
        return queue.size();
    }

    /** Stops accepting, pushes what is queued (bounded by {@code timeoutMs}), stops threads. */
    public void shutdown(long timeoutMs) {
        draining = true;
        final long deadline = System.currentTimeMillis() + timeoutMs;
        while (!queue.isEmpty() && System.currentTimeMillis() < deadline) {
            sleep(100);
        }
        running = false;
        for (Thread t : threads) {
            t.interrupt();
        }
        for (Thread t : threads) {
            try {
                t.join(Math.max(1, deadline - System.currentTimeMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        final int left = queue.size();
        if (left > 0) {
            metrics.entriesDropped.addAndGet(left);
            System.out.println("WARNING LokiPusher - Shutdown: " + left
                    + " queued entr(ies) could not be pushed before the timeout");
        }
    }

    private void loop() {
        final List<LogEntry> batch = new ArrayList<>(cfg.batchMaxEntries);
        while (running) {
            try {
                batch.clear();
                final LogEntry first = queue.poll(cfg.batchMaxWaitMs, TimeUnit.MILLISECONDS);
                if (first == null) {
                    continue;
                }
                batch.add(first);
                long bytes = first.approxBytes;
                final long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(cfg.batchMaxWaitMs);
                while (batch.size() < cfg.batchMaxEntries && bytes < cfg.batchMaxBytes) {
                    final LogEntry next = queue.poll();
                    if (next != null) {
                        batch.add(next);
                        bytes += next.approxBytes;
                        continue;
                    }
                    final long remaining = until - System.nanoTime();
                    if (remaining <= 0 || draining) {
                        break;
                    }
                    final LogEntry waited = queue.poll(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50)),
                            TimeUnit.NANOSECONDS);
                    if (waited != null) {
                        batch.add(waited);
                        bytes += waited.approxBytes;
                    }
                }
                pushWithRetry(batch);
            } catch (InterruptedException e) {
                if (!batch.isEmpty()) {
                    // Interrupted while holding a batch (shutdown): count it as dropped.
                    metrics.entriesDropped.addAndGet(batch.size());
                }
                if (!running) {
                    return;
                }
            } catch (RuntimeException e) {
                LOG.log(Level.SEVERE, "Unexpected pusher error; batch of " + batch.size() + " dropped", e);
                metrics.entriesDropped.addAndGet(batch.size());
                metrics.batchesFailed.incrementAndGet();
            }
        }
    }

    void pushWithRetry(List<LogEntry> batch) throws InterruptedException {
        final byte[] body = gzip(encode(batch));
        long backoff = 500;
        for (int attempt = 1; ; attempt++) {
            String problem;
            try {
                final HttpRequest.Builder req = HttpRequest.newBuilder(pushUri)
                        .timeout(Duration.ofMillis(cfg.requestTimeoutMs))
                        .header("Content-Type", "application/json")
                        .header("Content-Encoding", "gzip")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(body));
                if (authHeader != null) {
                    req.header("Authorization", authHeader);
                }
                if (!cfg.lokiTenant.isEmpty()) {
                    req.header("X-Scope-OrgID", cfg.lokiTenant);
                }
                final HttpResponse<String> res = http.send(req.build(), HttpResponse.BodyHandlers.ofString());
                final int s = res.statusCode();
                if (s >= 200 && s < 300) {
                    metrics.entriesPushed.addAndGet(batch.size());
                    metrics.batchesPushed.incrementAndGet();
                    metrics.lastPushSuccessEpochMs.set(System.currentTimeMillis());
                    return;
                }
                problem = "HTTP " + s + ": " + clip(res.body());
                if (s >= 400 && s < 500 && s != 429) {
                    // Content rejected (e.g. bad labels, timestamp too old). Retrying won't help.
                    LOG.warning("Loki rejected a batch of " + batch.size() + " entries, dropping it. " + problem);
                    metrics.entriesDropped.addAndGet(batch.size());
                    metrics.batchesFailed.incrementAndGet();
                    return;
                }
            } catch (IOException e) {
                problem = e.toString();
            }
            if (attempt >= cfg.retryMaxAttempts || (!running && draining)) {
                LOG.severe("Giving up on a batch of " + batch.size() + " entries after " + attempt
                        + " attempt(s): " + problem);
                metrics.entriesDropped.addAndGet(batch.size());
                metrics.batchesFailed.incrementAndGet();
                return;
            }
            metrics.pushRetries.incrementAndGet();
            LOG.warning("Loki push attempt " + attempt + " failed (" + problem + "); retrying in " + backoff + " ms");
            Thread.sleep(backoff);
            backoff = Math.min(backoff * 2, cfg.retryMaxBackoffMs);
        }
    }

    /** Encodes a batch as a Loki push body, grouping entries by label set. */
    static byte[] encode(List<LogEntry> batch) {
        final Map<Map<String, String>, List<LogEntry>> streams = new LinkedHashMap<>();
        for (LogEntry e : batch) {
            streams.computeIfAbsent(e.labels, k -> new ArrayList<>()).add(e);
        }
        final ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        try (JsonGenerator g = JSON.createGenerator(out)) {
            g.writeStartObject();
            g.writeArrayFieldStart("streams");
            for (Map.Entry<Map<String, String>, List<LogEntry>> s : streams.entrySet()) {
                g.writeStartObject();
                g.writeObjectFieldStart("stream");
                for (Map.Entry<String, String> l : s.getKey().entrySet()) {
                    g.writeStringField(l.getKey(), l.getValue());
                }
                g.writeEndObject();
                g.writeArrayFieldStart("values");
                for (LogEntry e : s.getValue()) {
                    g.writeStartArray();
                    g.writeString(Long.toString(e.timestampNanos));
                    g.writeString(e.line);
                    g.writeEndArray();
                }
                g.writeEndArray();
                g.writeEndObject();
            }
            g.writeEndArray();
            g.writeEndObject();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to encode Loki batch", e);
        }
        return out.toByteArray();
    }

    private static byte[] gzip(byte[] raw) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, raw.length / 4));
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(raw);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private static String clip(String s) {
        if (s == null) {
            return "";
        }
        final String t = s.trim();
        return t.length() <= 500 ? t : t.substring(0, 500) + "...";
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
