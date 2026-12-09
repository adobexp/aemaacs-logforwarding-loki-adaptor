package com.adobexp.aemaacs.loki.adaptor;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Writes the first {@code capture.maxPayloads} requests to {@code capture.dir} so the real
 * Adobe payload shape can be inspected. The auth header, {@code Authorization} and
 * {@code Cookie} are never written. Off by default.
 */
final class PayloadCapture {

    private static final Logger LOG = Logger.getLogger(PayloadCapture.class.getName());
    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;

    private final Path dir;
    private final int max;
    private final String redactHeader;
    private final AtomicInteger count = new AtomicInteger();

    PayloadCapture(AdaptorConfig cfg) {
        this.dir = cfg.captureDir.isEmpty() ? null : Paths.get(cfg.captureDir);
        this.max = cfg.captureMaxPayloads;
        this.redactHeader = cfg.authHeaderName.toLowerCase(Locale.ROOT);
    }

    boolean enabled() {
        return dir != null && max > 0 && count.get() < max;
    }

    void capture(String method, String path, Map<String, List<String>> headers, byte[] body) {
        if (!enabled()) {
            return;
        }
        final int n = count.incrementAndGet();
        if (n > max) {
            return;
        }
        final Path file = dir.resolve(String.format(Locale.ROOT, "payload-%d-%04d.txt", System.currentTimeMillis(), n));
        try {
            Files.createDirectories(dir);
            try (OutputStream out = Files.newOutputStream(file)) {
                final StringBuilder head = new StringBuilder(512);
                head.append(method).append(' ').append(path).append('\n');
                for (Map.Entry<String, List<String>> h : headers.entrySet()) {
                    final String name = h.getKey() == null ? "" : h.getKey();
                    final String lower = name.toLowerCase(Locale.ROOT);
                    if (lower.equals(redactHeader) || lower.equals("authorization") || lower.equals("cookie")) {
                        head.append(name).append(": <redacted>\n");
                    } else {
                        head.append(name).append(": ").append(String.join(", ", h.getValue())).append('\n');
                    }
                }
                head.append("Body-Bytes: ").append(body.length).append("\n\n");
                out.write(head.toString().getBytes(StandardCharsets.UTF_8));
                out.write(body, 0, Math.min(body.length, MAX_BODY_BYTES));
            }
            LOG.info("Captured payload " + n + "/" + max + " to " + file);
        } catch (IOException e) {
            LOG.warning("Could not write payload capture " + file + ": " + e);
        }
    }
}
