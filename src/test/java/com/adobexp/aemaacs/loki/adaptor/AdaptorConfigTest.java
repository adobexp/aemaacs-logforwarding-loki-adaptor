package com.adobexp.aemaacs.loki.adaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AdaptorConfigTest {

    @Test
    void defaultsAndEnvironmentOverride(@TempDir Path dir) throws Exception {
        final Path props = dir.resolve("adaptor.properties");
        Files.writeString(props, "server.port=9000\nloki.url=http://loki:3100/loki/api/v1/push\n");
        final AdaptorConfig cfg = AdaptorConfig.load(props, Map.of(
                "AEMAACS_LOKI_AUTH_TOKENS", "secret-1, secret-2",
                "AEMAACS_LOKI_SERVER_PORT", "9100"));
        assertEquals(9100, cfg.port, "environment wins over the file");
        assertEquals("http://loki:3100/loki/api/v1/push", cfg.lokiUrl);
        assertEquals(List.of("secret-1", "secret-2"), cfg.authTokens);
        assertEquals("127.0.0.1", cfg.bindAddress);
        assertEquals("/aemaacs/logs", cfg.ingestPath);
        assertEquals(Map.of("source", "aemaacs"), cfg.staticLabels);
        assertEquals("tier", cfg.fieldLabels.get("aem_tier"));
    }

    @Test
    void tokenRequiredUnlessAuthDisabled() {
        assertThrows(IllegalArgumentException.class, () -> AdaptorConfig.fromMap(Map.of(), Map.of()));
        assertTrue(AdaptorConfig.fromMap(Map.of("auth.disabled", "true"), Map.of()).authDisabled);
    }

    @Test
    void invalidValuesFailFast() {
        assertThrows(IllegalArgumentException.class,
                () -> AdaptorConfig.fromMap(Map.of("auth.tokens", "t", "server.port", "abc"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> AdaptorConfig.fromMap(Map.of("auth.tokens", "t", "loki.url", "ftp://x"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> AdaptorConfig.fromMap(Map.of("auth.tokens", "t", "labels.static", "novalue"), Map.of()));
    }

    @Test
    void describeNeverContainsSecrets() {
        final AdaptorConfig cfg = AdaptorConfig.fromMap(Map.of("auth.tokens", "super-secret-token",
                "loki.username", "u", "loki.password", "p4ss"), Map.of());
        final String d = cfg.describe();
        assertFalse(d.contains("super-secret-token") || d.contains("p4ss"), d);
        assertTrue(d.contains("1 token(s)"));
    }

    @Test
    void ingestPathIsNormalised() {
        assertEquals("/a/b", AdaptorConfig.fromMap(Map.of("auth.tokens", "t", "server.ingestPath", "a/b/"),
                Map.of()).ingestPath);
    }
}
