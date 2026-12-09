package com.adobexp.aemaacs.loki.adaptor;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.CountDownLatch;
import java.util.logging.Logger;

/**
 * Entry point.
 *
 * <pre>
 * java -jar aemaacs-logforwarding-loki-adaptor.jar [path/to/adaptor.properties]
 * </pre>
 * Default config path: {@code /etc/aemaacs-loki-adaptor/adaptor.properties}
 * (overridable with {@code AEMAACS_LOKI_CONFIG}). Environment variables override properties.
 */
public final class AdaptorMain {

    private static final Logger LOG = Logger.getLogger(AdaptorMain.class.getName());
    static final String DEFAULT_CONFIG = "/etc/aemaacs-loki-adaptor/adaptor.properties";

    private AdaptorMain() {
    }

    public static void main(String[] args) throws Exception {
        if (System.getProperty("java.util.logging.SimpleFormatter.format") == null) {
            // One line per record; journald adds its own timestamp.
            System.setProperty("java.util.logging.SimpleFormatter.format", "%4$s %3$s - %5$s%6$s%n");
        }
        final String configPath = args.length > 0 ? args[0]
                : System.getenv().getOrDefault("AEMAACS_LOKI_CONFIG", DEFAULT_CONFIG);
        final Path path = Paths.get(configPath);

        final AdaptorConfig cfg;
        try {
            cfg = AdaptorConfig.load(path, System.getenv());
        } catch (IllegalArgumentException e) {
            LOG.severe("Invalid configuration: " + e.getMessage());
            System.exit(2);
            return;
        }

        final Metrics metrics = new Metrics();
        final LokiPusher pusher = new LokiPusher(cfg, metrics);
        final IngestServer server = new IngestServer(cfg, pusher, metrics);
        pusher.start();
        server.start();
        LOG.info("AEMaaCS Loki adaptor " + version() + " started (config " + path + "): " + cfg.describe());

        final CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            // java.util.logging closes its handlers in its own shutdown hook, so these lines go
            // straight to stdout (journald) to make sure they are not lost.
            System.out.println("INFO AdaptorMain - Shutting down: no new requests, draining "
                    + pusher.queueSize() + " queued entr(ies)");
            server.stop();
            pusher.shutdown(20_000);
            System.out.println("INFO AdaptorMain - Stopped. pushed=" + metrics.entriesPushed.get()
                    + ", dropped=" + metrics.entriesDropped.get());
            System.out.flush();
            stopped.countDown();
        }, "shutdown"));
        stopped.await();
    }

    /** Implementation-Version from the jar manifest, or "dev" when run from classes. */
    public static String version() {
        final String v = AdaptorMain.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }
}
