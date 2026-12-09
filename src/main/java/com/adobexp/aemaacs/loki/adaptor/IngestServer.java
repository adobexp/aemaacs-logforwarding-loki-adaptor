package com.adobexp.aemaacs.loki.adaptor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.GZIPInputStream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * HTTP front door.
 *
 * <ul>
 *   <li>{@code POST <server.ingestPath>[/...]} - Log Forwarding payloads (token required)</li>
 *   <li>{@code GET /.well-known/fastly/logging/challenge} - returns {@code *}, required by
 *       Adobe before CDN logs are sent to an HTTPS destination</li>
 *   <li>{@code GET /health} - liveness / readiness summary (no secrets)</li>
 *   <li>{@code GET /metrics} - Prometheus counters (keep it off the public vhost)</li>
 * </ul>
 */
public final class IngestServer {

    private static final Logger LOG = Logger.getLogger(IngestServer.class.getName());
    static final String FASTLY_CHALLENGE = "/.well-known/fastly/logging/challenge";

    private final AdaptorConfig cfg;
    private final PayloadParser parser;
    private final LokiPusher pusher;
    private final Metrics metrics;
    private final PayloadCapture capture;
    private final byte[][] tokens;
    private final AtomicLong lastAuthWarning = new AtomicLong();
    private HttpServer server;
    private ExecutorService executor;

    public IngestServer(AdaptorConfig cfg, LokiPusher pusher, Metrics metrics) {
        this.cfg = cfg;
        this.parser = new PayloadParser(cfg);
        this.pusher = pusher;
        this.metrics = metrics;
        this.capture = new PayloadCapture(cfg);
        this.tokens = new byte[cfg.authTokens.size()][];
        for (int i = 0; i < tokens.length; i++) {
            tokens[i] = cfg.authTokens.get(i).getBytes(StandardCharsets.UTF_8);
        }
    }

    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(cfg.bindAddress, cfg.port), 256);
        executor = Executors.newFixedThreadPool(cfg.serverThreads, r -> {
            final Thread t = new Thread(r, "ingest-http");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    /** Actual bound port (useful when configured with port 0 in tests). */
    public int port() {
        return server.getAddress().getPort();
    }

    public void stop() {
        if (server != null) {
            server.stop(2);
        }
        if (executor != null) {
            executor.shutdown();
            try {
                executor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void handle(HttpExchange ex) throws IOException {
        try {
            final String path = ex.getRequestURI().getPath();
            final String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
            if (path.equals(cfg.ingestPath) || path.startsWith(cfg.ingestPath + "/")) {
                if (!method.equals("POST")) {
                    respond(ex, 405, "text/plain", "Method Not Allowed");
                    return;
                }
                ingest(ex, path);
            } else if (path.equals(FASTLY_CHALLENGE) && (method.equals("GET") || method.equals("HEAD"))) {
                respond(ex, 200, "text/plain", "*");
            } else if (path.equals("/health") && method.equals("GET")) {
                final long last = metrics.lastPushSuccessEpochMs.get();
                respond(ex, 200, "application/json", "{\"status\":\"UP\",\"queueDepth\":" + pusher.queueSize()
                        + ",\"lastLokiPushEpochMs\":" + last + ",\"version\":\"" + AdaptorMain.version() + "\"}");
            } else if (path.equals("/metrics") && method.equals("GET")) {
                respond(ex, 200, "text/plain; version=0.0.4", metrics.render());
            } else {
                respond(ex, 404, "text/plain", "Not Found");
            }
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, "Request handling failed", e);
            respond(ex, 500, "text/plain", "Internal Server Error");
        } finally {
            ex.close();
        }
    }

    private void ingest(HttpExchange ex, String path) throws IOException {
        if (!cfg.authDisabled && !authorised(ex.getRequestHeaders().getFirst(cfg.authHeaderName))) {
            metrics.requestsUnauthorized.incrementAndGet();
            final long now = System.currentTimeMillis();
            final long prev = lastAuthWarning.get();
            if (now - prev > 60_000 && lastAuthWarning.compareAndSet(prev, now)) {
                LOG.warning("Rejected unauthorised ingest request from " + clientAddress(ex)
                        + " (missing or wrong " + cfg.authHeaderName + "); further rejections suppressed for 60s");
            }
            respond(ex, 401, "text/plain", "Unauthorized");
            return;
        }

        final byte[] body;
        try {
            body = readBody(ex);
        } catch (PayloadTooLargeException e) {
            metrics.requestsRejectedInvalid.incrementAndGet();
            respond(ex, 413, "text/plain", "Payload Too Large");
            return;
        } catch (IOException e) {
            metrics.requestsRejectedInvalid.incrementAndGet();
            respond(ex, 400, "text/plain", "Unreadable body: " + e.getMessage());
            return;
        }

        capture.capture("POST", path, ex.getRequestHeaders(), body);

        final PayloadParser.Result result;
        try {
            result = parser.parse(body, ex.getRequestHeaders().getFirst("Source-Type"), nowNanos());
        } catch (IOException e) {
            metrics.requestsRejectedInvalid.incrementAndGet();
            LOG.warning("Rejected invalid payload (" + body.length + " bytes) from " + clientAddress(ex) + ": "
                    + e.getMessage());
            respond(ex, 400, "text/plain", "Invalid JSON payload");
            return;
        }

        if (!pusher.offerAll(result.entries)) {
            metrics.requestsRejectedBusy.incrementAndGet();
            ex.getResponseHeaders().set("Retry-After", "10");
            respond(ex, 503, "text/plain", "Busy - queue full, retry later");
            return;
        }
        metrics.requestsAccepted.incrementAndGet();
        metrics.entriesReceived.addAndGet(result.received);
        metrics.entriesFiltered.addAndGet(result.filtered);
        respond(ex, 200, "application/json",
                "{\"accepted\":" + result.entries.size() + ",\"filtered\":" + result.filtered + "}");
    }

    private boolean authorised(String presented) {
        if (presented == null) {
            return false;
        }
        final byte[] p = presented.trim().getBytes(StandardCharsets.UTF_8);
        boolean ok = false;
        for (byte[] t : tokens) {
            // Constant-time comparison; check every token to keep timing uniform.
            ok |= MessageDigest.isEqual(p, t);
        }
        return ok;
    }

    private byte[] readBody(HttpExchange ex) throws IOException {
        final String len = ex.getRequestHeaders().getFirst("Content-Length");
        if (len != null) {
            try {
                if (Long.parseLong(len.trim()) > cfg.maxBodyBytes) {
                    throw new PayloadTooLargeException();
                }
            } catch (NumberFormatException ignored) {
                // let the streaming limit decide
            }
        }
        final String enc = ex.getRequestHeaders().getFirst("Content-Encoding");
        InputStream in = ex.getRequestBody();
        if (enc != null && enc.toLowerCase(Locale.ROOT).contains("gzip")) {
            in = new GZIPInputStream(in, 64 * 1024);
        }
        final ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        final byte[] buf = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > cfg.maxBodyBytes) {
                throw new PayloadTooLargeException();
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String clientAddress(HttpExchange ex) {
        final String xff = ex.getRequestHeaders().getFirst("X-Forwarded-For");
        return xff != null ? xff : String.valueOf(ex.getRemoteAddress());
    }

    private static void respond(HttpExchange ex, int status, String type, String body) throws IOException {
        final byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", type);
        if ("HEAD".equalsIgnoreCase(ex.getRequestMethod())) {
            ex.sendResponseHeaders(status, -1);
            return;
        }
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(b);
        }
    }

    private static long nowNanos() {
        final java.time.Instant i = java.time.Instant.now();
        return i.getEpochSecond() * 1_000_000_000L + i.getNano();
    }

    private static final class PayloadTooLargeException extends IOException {
        private static final long serialVersionUID = 1L;
    }
}
