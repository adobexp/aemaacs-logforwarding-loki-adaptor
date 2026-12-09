package com.adobexp.aemaacs.loki.adaptor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

/**
 * Immutable runtime configuration.
 *
 * <p>Values come from a properties file (default
 * {@code /etc/aemaacs-loki-adaptor/adaptor.properties}) and can be overridden by
 * environment variables: property {@code loki.url} is overridden by
 * {@code AEMAACS_LOKI_LOKI_URL}, {@code auth.tokens} by {@code AEMAACS_LOKI_AUTH_TOKENS},
 * and so on (prefix {@code AEMAACS_LOKI_}, dots replaced by underscores, upper case).
 * Secrets (the auth token, Loki credentials) are expected to come from the environment
 * file loaded by systemd, never from the properties file.
 */
public final class AdaptorConfig {

    public static final String ENV_PREFIX = "AEMAACS_LOKI_";

    // --- server
    public final String bindAddress;
    public final int port;
    public final String ingestPath;
    public final long maxBodyBytes;
    public final int serverThreads;

    // --- auth
    public final String authHeaderName;
    public final List<String> authTokens;
    public final boolean authDisabled;

    // --- loki
    public final String lokiUrl;
    public final String lokiUsername;
    public final String lokiPassword;
    public final String lokiTenant;
    public final int batchMaxEntries;
    public final long batchMaxBytes;
    public final long batchMaxWaitMs;
    public final int queueCapacity;
    public final int pusherThreads;
    public final int retryMaxAttempts;
    public final long retryMaxBackoffMs;
    public final long requestTimeoutMs;

    // --- labels / mapping
    public final Map<String, String> staticLabels;
    public final Map<String, String> fieldLabels;
    public final String sourceTypeLabel;
    public final String levelLabel;
    public final String levelDefault;
    public final boolean lineReformat;
    public final int lineMaxBytes;
    public final long maxTimestampAgeMs;
    public final long maxTimestampFutureMs;

    // --- filtering
    public final Set<String> includeSourceTypes;
    public final Set<String> excludeSourceTypes;

    // --- capture (payload samples for analysis)
    public final String captureDir;
    public final int captureMaxPayloads;

    private AdaptorConfig(Map<String, String> v) {
        bindAddress = str(v, "server.bindAddress", "127.0.0.1");
        port = intVal(v, "server.port", 8687, 0, 65535);
        ingestPath = normalisePath(str(v, "server.ingestPath", "/aemaacs/logs"));
        maxBodyBytes = longVal(v, "server.maxBodyBytes", 64L * 1024 * 1024, 1024, Long.MAX_VALUE);
        serverThreads = intVal(v, "server.threads", 8, 1, 256);

        authHeaderName = str(v, "auth.headerName", "X-Log-Forwarding-Token");
        authTokens = csv(v.get("auth.tokens"));
        authDisabled = bool(v, "auth.disabled", false);

        lokiUrl = str(v, "loki.url", "http://127.0.0.1:3100/loki/api/v1/push");
        lokiUsername = str(v, "loki.username", "");
        lokiPassword = str(v, "loki.password", "");
        lokiTenant = str(v, "loki.tenant", "");
        batchMaxEntries = intVal(v, "loki.batchMaxEntries", 2000, 1, 1_000_000);
        batchMaxBytes = longVal(v, "loki.batchMaxBytes", 4L * 1024 * 1024, 1024, 512L * 1024 * 1024);
        batchMaxWaitMs = longVal(v, "loki.batchMaxWaitMs", 1000, 10, 60_000);
        queueCapacity = intVal(v, "loki.queueCapacity", 200_000, 100, 50_000_000);
        pusherThreads = intVal(v, "loki.pusherThreads", 2, 1, 32);
        retryMaxAttempts = intVal(v, "loki.retryMaxAttempts", 8, 1, 100);
        retryMaxBackoffMs = longVal(v, "loki.retryMaxBackoffMs", 30_000, 100, 600_000);
        requestTimeoutMs = longVal(v, "loki.requestTimeoutMs", 30_000, 1000, 600_000);

        staticLabels = keyValues(str(v, "labels.static", "source=aemaacs"), "=");
        fieldLabels = keyValues(str(v, "labels.fromFields",
                "aem_tier:tier,aem_env_type:env_type,aem_program_id:program_id,aem_env_id:env_id,pod_name:host"), ":");
        sourceTypeLabel = str(v, "labels.sourceType", "log");
        levelLabel = str(v, "labels.level", "level");
        final String defLevel = LogShaper.normalise(str(v, "level.default", "INFO"));
        if (defLevel == null) {
            throw new IllegalArgumentException("level.default must be one of ERROR, WARN, INFO, DEBUG, TRACE");
        }
        levelDefault = defLevel;
        lineReformat = bool(v, "line.reformat", true);
        lineMaxBytes = intVal(v, "line.maxBytes", 256_000, 256, 10_000_000);
        maxTimestampAgeMs = longVal(v, "timestamp.maxAgeMs", 6L * 24 * 3600 * 1000, 60_000, Long.MAX_VALUE);
        maxTimestampFutureMs = longVal(v, "timestamp.maxFutureMs", 10L * 60 * 1000, 0, Long.MAX_VALUE);

        includeSourceTypes = lowerSet(csv(v.get("filter.includeSourceTypes")));
        excludeSourceTypes = lowerSet(csv(v.get("filter.excludeSourceTypes")));

        captureDir = str(v, "capture.dir", "");
        captureMaxPayloads = intVal(v, "capture.maxPayloads", 0, 0, 100_000);

        if (!authDisabled && authTokens.isEmpty()) {
            throw new IllegalArgumentException("auth.tokens (env " + ENV_PREFIX
                    + "AUTH_TOKENS) is required unless auth.disabled=true");
        }
        if (!lokiUrl.startsWith("http://") && !lokiUrl.startsWith("https://")) {
            throw new IllegalArgumentException("loki.url must start with http:// or https://");
        }
    }

    /** Loads the properties file (optional if missing) and applies environment overrides. */
    public static AdaptorConfig load(Path propertiesFile, Map<String, String> env) throws IOException {
        final Properties p = new Properties();
        if (propertiesFile != null && Files.isRegularFile(propertiesFile)) {
            try (InputStream in = Files.newInputStream(propertiesFile)) {
                p.load(in);
            }
        }
        final Map<String, String> values = new LinkedHashMap<>();
        for (String name : p.stringPropertyNames()) {
            values.put(name, p.getProperty(name).trim());
        }
        return fromMap(values, env);
    }

    /** Builds a config from explicit values plus environment overrides (used by tests). */
    public static AdaptorConfig fromMap(Map<String, String> values, Map<String, String> env) {
        final Map<String, String> merged = new LinkedHashMap<>(values);
        for (String key : KNOWN_KEYS) {
            final String envName = ENV_PREFIX + key.replace('.', '_').toUpperCase(Locale.ROOT);
            final String ev = env == null ? null : env.get(envName);
            if (ev != null && !ev.trim().isEmpty()) {
                merged.put(key, ev.trim());
            }
        }
        return new AdaptorConfig(merged);
    }

    static final List<String> KNOWN_KEYS = List.of(
            "server.bindAddress", "server.port", "server.ingestPath", "server.maxBodyBytes", "server.threads",
            "auth.headerName", "auth.tokens", "auth.disabled",
            "loki.url", "loki.username", "loki.password", "loki.tenant", "loki.batchMaxEntries",
            "loki.batchMaxBytes", "loki.batchMaxWaitMs", "loki.queueCapacity", "loki.pusherThreads",
            "loki.retryMaxAttempts", "loki.retryMaxBackoffMs", "loki.requestTimeoutMs",
            "labels.static", "labels.fromFields", "labels.sourceType", "labels.level", "level.default",
            "line.reformat", "line.maxBytes",
            "timestamp.maxAgeMs", "timestamp.maxFutureMs",
            "filter.includeSourceTypes", "filter.excludeSourceTypes",
            "capture.dir", "capture.maxPayloads");

    /** Summary for the startup log. Never includes secrets. */
    public String describe() {
        return "bind=" + bindAddress + ":" + port + ", ingestPath=" + ingestPath
                + ", authHeader=" + (authDisabled ? "<disabled>" : authHeaderName + " (" + authTokens.size() + " token(s))")
                + ", loki=" + lokiUrl + (lokiUsername.isEmpty() ? "" : " (basic auth)")
                + (lokiTenant.isEmpty() ? "" : ", tenant=" + lokiTenant)
                + ", batch=" + batchMaxEntries + "/" + batchMaxBytes + "B/" + batchMaxWaitMs + "ms"
                + ", queue=" + queueCapacity + ", pushers=" + pusherThreads
                + ", staticLabels=" + staticLabels + ", fieldLabels=" + fieldLabels
                + ", levelLabel=" + (levelLabel.isEmpty() ? "<off>" : levelLabel + " (default " + levelDefault + ")")
                + ", lineReformat=" + lineReformat
                + ", include=" + includeSourceTypes + ", exclude=" + excludeSourceTypes
                + (captureMaxPayloads > 0 && !captureDir.isEmpty()
                    ? ", capture=" + captureMaxPayloads + " payload(s) to " + captureDir : "");
    }

    // ------------------------------------------------------------------ helpers

    private static String str(Map<String, String> v, String key, String def) {
        final String s = v.get(key);
        return s == null ? def : s.trim();
    }

    private static boolean bool(Map<String, String> v, String key, boolean def) {
        final String s = v.get(key);
        return s == null || s.trim().isEmpty() ? def : Boolean.parseBoolean(s.trim());
    }

    private static int intVal(Map<String, String> v, String key, int def, int min, int max) {
        return (int) longVal(v, key, def, min, max);
    }

    private static long longVal(Map<String, String> v, String key, long def, long min, long max) {
        final String s = v.get(key);
        if (s == null || s.trim().isEmpty()) {
            return def;
        }
        final long n;
        try {
            n = Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " must be a number, got '" + s + "'");
        }
        if (n < min || n > max) {
            throw new IllegalArgumentException(key + " must be between " + min + " and " + max + ", got " + n);
        }
        return n;
    }

    static List<String> csv(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptyList();
        }
        final List<String> out = new ArrayList<>();
        for (String part : raw.split(",")) {
            final String t = part.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static Set<String> lowerSet(List<String> in) {
        final Set<String> out = new LinkedHashSet<>();
        for (String s : in) {
            out.add(s.toLowerCase(Locale.ROOT));
        }
        return Collections.unmodifiableSet(out);
    }

    static Map<String, String> keyValues(String raw, String sep) {
        final Map<String, String> out = new LinkedHashMap<>();
        for (String entry : csv(raw)) {
            final int i = entry.indexOf(sep);
            if (i <= 0 || i == entry.length() - 1) {
                throw new IllegalArgumentException("Malformed entry '" + entry + "' (expected a" + sep + "b)");
            }
            out.put(entry.substring(0, i).trim(), entry.substring(i + 1).trim());
        }
        return Collections.unmodifiableMap(out);
    }

    private static String normalisePath(String p) {
        String s = p.startsWith("/") ? p : "/" + p;
        while (s.length() > 1 && s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }
}
