package com.adobexp.aemaacs.loki.adaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

/** Runs the real server and pusher against a fake Loki on ephemeral ports. */
class EndToEndTest {

    private static final String TOKEN = "e2e-token-123";
    private static final ObjectMapper M = new ObjectMapper();

    private final HttpClient client = HttpClient.newHttpClient();
    private HttpServer fakeLoki;
    private final BlockingQueue<JsonNode> lokiBodies = new LinkedBlockingQueue<>();
    private final List<Integer> lokiStatuses = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger lokiCalls = new AtomicInteger();
    private IngestServer server;
    private LokiPusher pusher;
    private Metrics metrics;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
        if (pusher != null) {
            pusher.shutdown(2000);
        }
        if (fakeLoki != null) {
            fakeLoki.stop(0);
        }
    }

    /** Fake Loki answers with the queued statuses in order, then 204. */
    private void startFakeLoki(Integer... statuses) throws IOException {
        Collections.addAll(lokiStatuses, statuses);
        fakeLoki = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeLoki.createContext("/loki/api/v1/push", ex -> {
            lokiCalls.incrementAndGet();
            InputStream in = ex.getRequestBody();
            if ("gzip".equals(ex.getRequestHeaders().getFirst("Content-Encoding"))) {
                in = new GZIPInputStream(in);
            }
            final byte[] body = in.readAllBytes();
            final int status = lokiStatuses.isEmpty() ? 204 : lokiStatuses.remove(0);
            if (status == 204) {
                lokiBodies.add(M.readTree(body));
            }
            final byte[] resp = status == 204 ? new byte[0] : "nope".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, status == 204 ? -1 : resp.length);
            if (resp.length > 0) {
                ex.getResponseBody().write(resp);
            }
            ex.close();
        });
        fakeLoki.start();
    }

    private void startAdaptor(Map<String, String> extra) throws IOException {
        final Map<String, String> v = new HashMap<>();
        v.put("server.port", "0");
        v.put("auth.tokens", TOKEN);
        v.put("loki.url", "http://127.0.0.1:" + fakeLoki.getAddress().getPort() + "/loki/api/v1/push");
        v.put("loki.batchMaxWaitMs", "50");
        v.put("loki.retryMaxBackoffMs", "200");
        v.putAll(extra);
        final AdaptorConfig cfg = AdaptorConfig.fromMap(v, Map.of());
        metrics = new Metrics();
        pusher = new LokiPusher(cfg, metrics);
        server = new IngestServer(cfg, pusher, metrics);
        pusher.start();
        server.start();
    }

    private HttpResponse<String> post(String path, byte[] body, String... headers) throws Exception {
        final HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static String payload(int n, String type) {
        final String now = Instant.now().toString();
        return "[" + java.util.stream.IntStream.range(0, n)
                .mapToObj(i -> "{\"Source-Type\":\"" + type + "\",\"aem_tier\":\"publish\",\"aem_env_type\":\"dev\","
                        + "\"aem_env_id\":\"42\",\"aem_program_id\":\"7\",\"timestamp\":\"" + now
                        + "\",\"message\":\"line-" + i + "\"}")
                .collect(Collectors.joining(",")) + "]";
    }

    private List<String> receivedLines(int expected) throws InterruptedException {
        final List<String> lines = new ArrayList<>();
        final long deadline = System.currentTimeMillis() + 5000;
        while (lines.size() < expected && System.currentTimeMillis() < deadline) {
            final JsonNode body = lokiBodies.poll(100, TimeUnit.MILLISECONDS);
            if (body == null) {
                continue;
            }
            for (JsonNode s : body.get("streams")) {
                for (JsonNode v : s.get("values")) {
                    lines.add(v.get(1).asText());
                }
            }
        }
        return lines;
    }

    @Test
    void deliversGzipAndPlainPayloadsWithLabels() throws Exception {
        startFakeLoki();
        startAdaptor(Map.of());

        HttpResponse<String> r = post("/aemaacs/logs", payload(3, "aemhttpdaccess").getBytes(StandardCharsets.UTF_8),
                "X-Log-Forwarding-Token", TOKEN, "Content-Type", "application/json");
        assertEquals(200, r.statusCode(), r.body());
        assertEquals("{\"accepted\":3,\"filtered\":0}", r.body());

        final ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream g = new GZIPOutputStream(gz)) {
            g.write(payload(2, "aemdispatcher").getBytes(StandardCharsets.UTF_8));
        }
        r = post("/aemaacs/logs/anything", gz.toByteArray(), "X-Log-Forwarding-Token", TOKEN,
                "Content-Encoding", "gzip");
        assertEquals(200, r.statusCode(), r.body());

        final List<String> lines = receivedLines(5);
        assertEquals(5, lines.size(), lines.toString());
        assertTrue(lines.containsAll(List.of("line-0", "line-1", "line-2")));
        // The counter is updated after Loki's response is read, so allow a moment.
        final long deadline = System.currentTimeMillis() + 3000;
        while (metrics.entriesPushed.get() < 5 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(5, metrics.entriesPushed.get());
    }

    @Test
    void streamLabelsAreLowCardinality() throws Exception {
        startFakeLoki();
        startAdaptor(Map.of());
        post("/aemaacs/logs", payload(1, "aemerror").getBytes(StandardCharsets.UTF_8),
                "X-Log-Forwarding-Token", TOKEN);
        final JsonNode body = lokiBodies.poll(5, TimeUnit.SECONDS);
        assertNotNull(body);
        final JsonNode stream = body.get("streams").get(0).get("stream");
        assertEquals("aemaacs", stream.get("source").asText());
        assertEquals("aemerror", stream.get("log").asText());
        assertEquals("publish", stream.get("tier").asText());
        assertEquals("dev", stream.get("env_type").asText());
        assertEquals("42", stream.get("env_id").asText());
        assertEquals("7", stream.get("program_id").asText());
        assertEquals("INFO", stream.get("level").asText());
        assertEquals(7, stream.size());
    }

    @Test
    void rejectsMissingOrWrongTokenAndWrongMethod() throws Exception {
        startFakeLoki();
        startAdaptor(Map.of());
        assertEquals(401, post("/aemaacs/logs", "[]".getBytes(StandardCharsets.UTF_8)).statusCode());
        assertEquals(401, post("/aemaacs/logs", "[]".getBytes(StandardCharsets.UTF_8),
                "X-Log-Forwarding-Token", "wrong").statusCode());
        assertEquals(405, get("/aemaacs/logs").statusCode());
        assertEquals(404, get("/loki/api/v1/push").statusCode());
        assertEquals(400, post("/aemaacs/logs", "not json".getBytes(StandardCharsets.UTF_8),
                "X-Log-Forwarding-Token", TOKEN).statusCode());
        assertEquals(2, metrics.requestsUnauthorized.get());
        assertEquals(0, lokiCalls.get());
    }

    @Test
    void fastlyChallengeHealthAndMetrics() throws Exception {
        startFakeLoki();
        startAdaptor(Map.of());
        final HttpResponse<String> c = get("/.well-known/fastly/logging/challenge");
        assertEquals(200, c.statusCode());
        assertEquals("*", c.body());
        final HttpResponse<String> h = get("/health");
        assertEquals(200, h.statusCode());
        assertEquals("UP", M.readTree(h.body()).get("status").asText());
        assertTrue(get("/metrics").body().contains("aemaacs_loki_entries_pushed_total 0"));
    }

    @Test
    void retriesServerErrorsThenSucceeds() throws Exception {
        startFakeLoki(500, 503);
        startAdaptor(Map.of());
        post("/aemaacs/logs", payload(2, "aemerror").getBytes(StandardCharsets.UTF_8),
                "X-Log-Forwarding-Token", TOKEN);
        assertEquals(2, receivedLines(2).size());
        assertEquals(3, lokiCalls.get());
        assertEquals(2, metrics.pushRetries.get());
        assertEquals(0, metrics.entriesDropped.get());
    }

    @Test
    void dropsBatchRejectedByLokiWithoutRetrying() throws Exception {
        startFakeLoki(400);
        startAdaptor(Map.of());
        post("/aemaacs/logs", payload(2, "aemerror").getBytes(StandardCharsets.UTF_8),
                "X-Log-Forwarding-Token", TOKEN);
        final long deadline = System.currentTimeMillis() + 3000;
        while (metrics.entriesDropped.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(2, metrics.entriesDropped.get());
        Thread.sleep(300);
        assertEquals(1, lokiCalls.get(), "400 must not be retried");
    }

    @Test
    void answers503WhenPayloadDoesNotFitTheQueue() throws Exception {
        startFakeLoki();
        startAdaptor(Map.of("loki.queueCapacity", "100"));
        final HttpResponse<String> r = post("/aemaacs/logs", payload(101, "aemerror").getBytes(StandardCharsets.UTF_8),
                "X-Log-Forwarding-Token", TOKEN);
        assertEquals(503, r.statusCode());
        assertEquals("10", r.headers().firstValue("Retry-After").orElse(null));
        assertEquals(1, metrics.requestsRejectedBusy.get());
    }

    @Test
    void capturesPayloadWithTokenRedacted(@TempDir Path dir) throws Exception {
        startFakeLoki();
        startAdaptor(Map.of("capture.dir", dir.toString(), "capture.maxPayloads", "1"));
        post("/aemaacs/logs", payload(1, "aemerror").getBytes(StandardCharsets.UTF_8),
                "X-Log-Forwarding-Token", TOKEN, "Source-Type", "aemerror");
        post("/aemaacs/logs", payload(1, "aemerror").getBytes(StandardCharsets.UTF_8),
                "X-Log-Forwarding-Token", TOKEN);
        final List<Path> files;
        try (var s = Files.list(dir)) {
            files = s.collect(Collectors.toList());
        }
        assertEquals(1, files.size(), "only capture.maxPayloads files");
        final String content = Files.readString(files.get(0));
        assertFalse(content.contains(TOKEN), "token must be redacted");
        assertTrue(content.contains("<redacted>"));
        assertTrue(content.contains("Source-type: aemerror") || content.contains("Source-Type: aemerror"), content);
        assertTrue(content.contains("\"message\":\"line-0\""));
    }
}
