package com.adobexp.aemaacs.loki.adaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class PayloadParserTest {

    static AdaptorConfig config(Map<String, String> extra) {
        final Map<String, String> v = new HashMap<>();
        v.put("auth.tokens", "t");
        v.putAll(extra);
        return AdaptorConfig.fromMap(v, Map.of());
    }

    private static long now() {
        return TimestampExtractor.toNanos(Instant.now());
    }

    private static PayloadParser.Result parse(AdaptorConfig cfg, String json, String headerType) throws IOException {
        return new PayloadParser(cfg).parse(json.getBytes(StandardCharsets.UTF_8), headerType, now());
    }

    @Test
    void arrayOfAemEntriesBecomesLabelledLines() throws IOException {
        final String json = "[{\"Source-Type\":\"aemhttpdaccess\",\"aem_env_id\":\"1242\",\"aem_env_type\":\"dev\","
                + "\"aem_program_id\":\"12314\",\"aem_tier\":\"publish\",\"message\":\"cm-p1-e2-aem-publish-x - - "
                + "17/Jul/2020:09:14:41 +0000  \\\"GET / HTTP/1.1\\\" 200 1 \\\"-\\\" \\\"UA\\\"\\n\"},"
                + "{\"Source-Type\":\"aemerror\",\"aem_tier\":\"author\",\"aem_env_type\":\"dev\",\"message\":\"x\"}]";
        final PayloadParser.Result r = parse(config(Map.of()), json, null);
        assertEquals(2, r.received);
        assertEquals(2, r.entries.size());
        final LogEntry a = r.entries.get(0);
        assertEquals(Map.of("source", "aemaacs", "log", "aemhttpdaccess", "tier", "publish", "env_type", "dev",
                "program_id", "12314", "env_id", "1242", "level", "INFO"), a.labels);
        assertFalse(a.line.endsWith("\n"), "trailing newline stripped");
        // The 2020 timestamp is older than the accepted window, so receive time is used instead.
        assertTrue(a.timestampNanos > TimestampExtractor.toNanos(Instant.parse("2025-01-01T00:00:00Z")));
        assertEquals("aemerror", r.entries.get(1).labels.get("log"));
    }

    @Test
    void recentLineTimestampIsKept() throws IOException {
        final String json = "[{\"Source-Type\":\"aemdispatcher\",\"message\":\"[" + clf(Instant.now().minusSeconds(30))
                + "] [I] [pod] \\\"GET /x\\\" - 1ms [farm/0] [action hit] \\\"h\\\"\"}]";
        final LogEntry e = parse(config(Map.of()), json, null).entries.get(0);
        final long diffSec = Math.abs(now() - e.timestampNanos) / 1_000_000_000L;
        assertTrue(diffSec >= 29 && diffSec <= 32, "timestamp taken from the line, was " + diffSec + "s ago");
    }

    @Test
    void cdnEntryWithoutMessageIsSentAsJsonWithoutMetadata() throws IOException {
        final String json = "[{\"sourcetype\":\"aemcdn\",\"aem_tier\":\"publish\",\"timestamp\":\"" + Instant.now()
                + "\",\"status\":200,\"url\":\"/a\",\"cache\":\"HIT\"}]";
        final LogEntry e = parse(config(Map.of()), json, null).entries.get(0);
        assertEquals("aemcdn", e.labels.get("log"));
        assertTrue(e.line.contains("\"status\":200") && e.line.contains("\"cache\":\"HIT\""), e.line);
        assertFalse(e.line.contains("sourcetype") || e.line.contains("aem_tier"), e.line);
    }

    @Test
    void headerSourceTypeAndNdjsonAndSingleObject() throws IOException {
        final String ndjson = "{\"message\":\"one\"}\n{\"message\":\"two\"}\n";
        final PayloadParser.Result r = parse(config(Map.of()), ndjson, "AEMRequest");
        assertEquals(2, r.entries.size());
        assertEquals("aemrequest", r.entries.get(0).labels.get("log"));

        final PayloadParser.Result single = parse(config(Map.of()), "{\"message\":\"solo\"}", null);
        assertEquals("unknown", single.entries.get(0).labels.get("log"));
        assertEquals("solo", single.entries.get(0).line);
    }

    @Test
    void wrapperObjectIsUnwrapped() throws IOException {
        final PayloadParser.Result r = parse(config(Map.of()),
                "{\"logs\":[{\"message\":\"a\"},{\"message\":\"b\"}]}", null);
        assertEquals(List.of("a", "b"), List.of(r.entries.get(0).line, r.entries.get(1).line));
    }

    @Test
    void includeAndExcludeFilters() throws IOException {
        final String json = "[{\"Source-Type\":\"aemerror\",\"message\":\"e\"},"
                + "{\"Source-Type\":\"aemdispatcher\",\"message\":\"d\"},"
                + "{\"Source-Type\":\"aemhttpdaccess\",\"message\":\"a\"}]";
        PayloadParser.Result r = parse(config(Map.of("filter.includeSourceTypes", "aemdispatcher,AEMHTTPDACCESS")),
                json, null);
        assertEquals(2, r.entries.size());
        assertEquals(1, r.filtered);

        r = parse(config(Map.of("filter.excludeSourceTypes", "aemerror")), json, null);
        assertEquals(2, r.entries.size());
        assertEquals("aemdispatcher", r.entries.get(0).labels.get("log"));
    }

    @Test
    void longLinesAreTruncated() throws IOException {
        final String big = "x".repeat(5000);
        final LogEntry e = parse(config(Map.of("line.maxBytes", "1000")), "[{\"message\":\"" + big + "\"}]", null)
                .entries.get(0);
        assertTrue(e.line.length() <= 1000, "length " + e.line.length());
        assertTrue(e.line.endsWith("[truncated 5000 bytes]"));
    }

    @Test
    void invalidJsonIsRejected() {
        assertThrows(IOException.class, () -> parse(config(Map.of()), "[{\"message\": ", null));
    }

    @Test
    void plainStringsInArrayAreLines() throws IOException {
        final PayloadParser.Result r = parse(config(Map.of()), "[\"line one\",\"line two\"]", "aemerror");
        assertEquals("line one", r.entries.get(0).line);
        assertEquals("aemerror", r.entries.get(1).labels.get("log"));
    }

    // ---- real AEMaaCS payload shapes (captured from a dev environment)

    private static long epochSeconds(Instant i) {
        return i.getEpochSecond();
    }

    @Test
    void aemErrorLineLosesTimestampAndPodPrefixAndGetsLevelAndHost() throws IOException {
        final Instant t = Instant.now().minusSeconds(5);
        final String json = "[{\"date\":" + epochSeconds(t) + ".241,\"aem_env_id\":\"1234567\",\"aem_tier\":\"author\","
                + "\"aem_env_type\":\"dev\",\"pod_name\":\"cm-p1-e2-aem-author-abc\",\"level\":\"WARN\","
                + "\"file_path\":\"/var/log/aem/error.log\",\"sourcetype\":\"aemerror\",\"aem_program_id\":\"12345\","
                + "\"msg\":\"09.12.2026 08:55:37.241 [cm-p1-e2-aem-author-abc] *WARN* [sling-default-2] "
                + "com.example.Foo Something odd\"}]";
        final LogEntry e = parse(config(Map.of()), json, null).entries.get(0);
        assertEquals("[sling-default-2] com.example.Foo Something odd", e.line);
        assertEquals("WARN", e.labels.get("level"));
        assertEquals("cm-p1-e2-aem-author-abc", e.labels.get("host"));
        assertEquals(t.getEpochSecond() * 1_000_000_000L + 241_000_000L, e.timestampNanos, "exact event time");
    }

    @Test
    void aemErrorLevelFromLineWhenFieldMissing() throws IOException {
        final String json = "[\"09.12.2026 08:55:37.241 [pod] *ERROR* [main] com.example.Bar boom\"]";
        final LogEntry e = parse(config(Map.of()), json, "aemerror").entries.get(0);
        assertEquals("ERROR", e.labels.get("level"));
        assertEquals("[main] com.example.Bar boom", e.line);
    }

    @Test
    void httpdErrorKeepsModuleLevelPidAndClientInLine() throws IOException {
        final String json = "[{\"date\":" + epochSeconds(Instant.now()) + ".324233,\"message\":\"AH01873: Init: "
                + "Session Cache is not configured\",\"aem_tier\":\"publish\",\"level\":\"ssl:warn\","
                + "\"sourcetype\":\"httpderror\",\"pod_name\":\"p1\",\"pid\":\"1:tid 1\",\"client\":\"10.0.0.1\"}]";
        final LogEntry e = parse(config(Map.of()), json, null).entries.get(0);
        assertEquals("[ssl] [pid 1:tid 1] [client 10.0.0.1] AH01873: Init: Session Cache is not configured",
                e.line);
        assertEquals("WARN", e.labels.get("level"));
    }

    @Test
    void levelOnlyMarkerIsStrippedAndLevelWithoutModuleIsOmitted() throws IOException {
        final String json = "[{\"sourcetype\":\"aemerror\",\"msg\":\"*INFO* [main] c.F hi\"},"
                + "{\"sourcetype\":\"aemerror\",\"msg\":\"\\tat com.example.Foo.bar(Foo.java:1)\"},"
                + "{\"sourcetype\":\"httpderror\",\"level\":\"warn\",\"pid\":\"7\",\"message\":\"m\"}]";
        final List<LogEntry> es = parse(config(Map.of()), json, null).entries;
        assertEquals("[main] c.F hi", es.get(0).line);
        assertEquals("INFO", es.get(0).labels.get("level"));
        assertEquals("\tat com.example.Foo.bar(Foo.java:1)", es.get(1).line, "continuation lines unchanged");
        assertEquals("[pid 7] m", es.get(2).line);
        assertEquals("WARN", es.get(2).labels.get("level"));
    }

    @Test
    void apacheLevelsMapToAemLevels() {
        assertEquals("ERROR", LogShaper.normalise("core:crit"));
        assertEquals("ERROR", LogShaper.normalise("error"));
        assertEquals("WARN", LogShaper.normalise("dispatcher:warn"));
        assertEquals("INFO", LogShaper.normalise("mpm_worker:notice"));
        assertEquals("DEBUG", LogShaper.normalise("managed_rewrite_maps:debug"));
        assertEquals("TRACE", LogShaper.normalise("core:trace3"));
        assertEquals(null, LogShaper.normalise("whatever"));
    }

    @Test
    void accessStyleEntriesGetLevelFromStatusAndPlainDate() throws IOException {
        final long sec = epochSeconds(Instant.now());
        final String json = "[{\"date\":" + sec + ".0,\"pod_name\":\"p1\",\"code\":\"503\",\"method\":\"GET\","
                + "\"path\":\"/x\",\"sourcetype\":\"aemdispatcher\",\"aem_tier\":\"publish\"},"
                + "{\"date\":" + sec + ".0,\"code\":\"404\",\"sourcetype\":\"httpdaccess\"},"
                + "{\"date\":" + sec + ".0,\"code\":\"200\",\"sourcetype\":\"aemaccess\"},"
                + "{\"date\":" + sec + ".0,\"request_id\":\"7\",\"sourcetype\":\"aemrequest\"}]";
        final List<LogEntry> es = parse(config(Map.of()), json, null).entries;
        assertEquals(List.of("ERROR", "WARN", "INFO", "INFO"),
                List.of(es.get(0).labels.get("level"), es.get(1).labels.get("level"),
                        es.get(2).labels.get("level"), es.get(3).labels.get("level")));
        final LogEntry d = es.get(0);
        assertTrue(d.line.startsWith("{\"date\":" + sec + ".0,"), d.line);
        assertFalse(d.line.contains("E9") || d.line.contains("pod_name") || d.line.contains("aem_tier"), d.line);
        assertEquals(sec * 1_000_000_000L, d.timestampNanos, "event time, not receive time");
    }

    @Test
    void adobePingIsNotForwarded() throws IOException {
        final PayloadParser.Result r = parse(config(Map.of()), "{\"ping\": \"1796806430\"}", null);
        assertEquals(1, r.received);
        assertEquals(0, r.entries.size());
    }

    @Test
    void levelLabelAndReformatCanBeSwitchedOff() throws IOException {
        final String json = "[{\"sourcetype\":\"aemerror\",\"level\":\"INFO\","
                + "\"msg\":\"09.12.2026 08:55:37.241 [pod] *INFO* [main] c.F hi\"}]";
        final LogEntry e = parse(config(Map.of("labels.level", "", "line.reformat", "false")), json, null)
                .entries.get(0);
        assertFalse(e.labels.containsKey("level"));
        assertEquals("09.12.2026 08:55:37.241 [pod] *INFO* [main] c.F hi", e.line);
    }

    private static String clf(Instant i) {
        return java.time.format.DateTimeFormatter.ofPattern("dd/MMM/yyyy:HH:mm:ss Z", java.util.Locale.ENGLISH)
                .withZone(java.time.ZoneOffset.UTC).format(i);
    }
}
