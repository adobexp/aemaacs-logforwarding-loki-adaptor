package com.adobexp.aemaacs.loki.adaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class TimestampExtractorTest {

    private static long ns(String iso) {
        return TimestampExtractor.toNanos(Instant.parse(iso));
    }

    @Test
    void epochSecondsInScientificNotation() {
        assertEquals(ns("2026-12-09T08:55:37.241Z"), TimestampExtractor.fromValue("1.796806537241E9"));
        assertEquals(ns("2026-12-09T08:55:37.241Z"), TimestampExtractor.fromValue("1796806537.241"));
        assertEquals(ns("2026-12-09T08:55:37.241Z"), TimestampExtractor.fromValue("1796806537241"));
    }

    @Test
    void aemJavaErrorLine() {
        assertEquals(ns("2020-06-22T18:33:30.120Z"), TimestampExtractor.fromLine(
                "22.06.2020 18:33:30.120 [cm-p12345-e6789-aem-author-86657cbb55-xrnzq] *ERROR* [qtp501076283-1809] x.Y msg"));
    }

    @Test
    void httpdAccessLine() {
        assertEquals(ns("2020-07-17T09:14:41Z"), TimestampExtractor.fromLine(
                "cm-p1234-e5678-aem-publish-b86c6b466-qpfvp - - 17/Jul/2020:09:14:41 +0000  \"GET /a.png HTTP/1.1\" 200 715 \"-\" \"UA\""));
    }

    @Test
    void dispatcherLine() {
        assertEquals(ns("2020-07-17T23:48:06Z"), TimestampExtractor.fromLine(
                "[17/Jul/2020:23:48:06 +0000] [I] [cm-p12904-e25628-aem-publish-6c5f7c9dbd-mzcvr] \"GET /content/x.html\" - 475ms [publishfarm/0] [action miss] \"host\""));
    }

    @Test
    void httpdErrorLine() {
        assertEquals(ns("2020-07-17T02:19:48.093820Z"), TimestampExtractor.fromLine(
                "Fri Jul 17 02:19:48.093820 2020 [mpm_worker:notice] [pid 1:tid 1] [cm-p1234-e30226-aem-publish-b86c6b466-b9427] AH00292: Apache configured"));
    }

    @Test
    void aemRequestLineWithOffset() {
        assertEquals(ns("2020-04-29T17:14:21Z"), TimestampExtractor.fromLine(
                "29/Apr/2020:19:14:21 +0200 [137] > POST /conf/global HTTP/1.1 [cm-p1234-e5678-aem-author-59555cb5b8-q7l9s]"));
    }

    @Test
    void explicitValues() {
        assertEquals(ns("2024-06-26T10:15:30.123Z"), TimestampExtractor.fromValue("2024-06-26T10:15:30.123Z"));
        assertEquals(ns("2024-06-26T10:15:30.123Z"), TimestampExtractor.fromValue("2024-06-26T10:15:30.123+00:00"));
        assertEquals(ns("2024-06-26T10:15:30Z"), TimestampExtractor.fromValue("1719396930"));
        assertEquals(ns("2024-06-26T10:15:30.123Z"), TimestampExtractor.fromValue("1719396930123"));
        assertEquals(ns("2024-06-26T10:15:30.123456Z"), TimestampExtractor.fromValue("1719396930123456"));
        assertEquals(1719396930123456789L, TimestampExtractor.fromValue("1719396930123456789"));
    }

    @Test
    void unknownReturnsMinusOne() {
        assertEquals(-1, TimestampExtractor.fromLine("no timestamp here"));
        assertEquals(-1, TimestampExtractor.fromValue("not-a-date"));
        assertEquals(-1, TimestampExtractor.fromValue(""));
    }
}
