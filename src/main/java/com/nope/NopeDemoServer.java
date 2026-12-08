package com.nope;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

public final class NopeDemoServer implements AutoCloseable {
    private static final int DEFAULT_PORT = 8080;
    private static final int DEFAULT_LIMIT = 10;
    private static final int MAX_TIER_REQUESTS = 200;

    private final Nope nope;
    private final HttpServer server;
    private final ExecutorService executor;
    private final HttpClient loopbackClient;
    private final AtomicBoolean spikeRunning = new AtomicBoolean(false);
    private final byte[] dashboardHtml;

    public NopeDemoServer(int port) throws IOException {
        this(port, DEFAULT_LIMIT);
    }

    public NopeDemoServer(int port, int initialLimit) throws IOException {
        this.dashboardHtml = loadDashboardHtml();
        this.nope = Nope.builder()
                .initialLimit(initialLimit)
                .targetMillis(20)
                .intervalMillis(100)
                .build();
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.loopbackClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        this.server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 128);
        this.server.setExecutor(executor);

        server.createContext("/", this::handleRoot);
        server.createContext("/health", this::handleHealth);
        server.createContext("/api/metrics", this::handleMetrics);
        server.createContext("/api/spike", this::handleSpike);
        server.createContext("/api/work", nope.httpHandler(this::extractPriority, this::handleWork));
    }

    public void start() {
        nope.start();
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public NopeMetrics metrics() {
        return nope.metrics();
    }

    @Override
    public void close() {
        server.stop(0);
        nope.stop();
        executor.close();
    }

    public static void main(String[] args) throws IOException {
        int port = parsePort(System.getenv("PORT"));
        NopeDemoServer demo = new NopeDemoServer(port);
        Runtime.getRuntime().addShutdownHook(new Thread(demo::close, "nope-shutdown"));
        demo.start();
        System.out.println("NopeDemoServer listening on http://0.0.0.0:" + demo.port());
    }

    static int parsePort(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_PORT;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 && parsed <= 65535 ? parsed : DEFAULT_PORT;
        } catch (NumberFormatException e) {
            return DEFAULT_PORT;
        }
    }

    private Priority extractPriority(HttpExchange exchange) {
        String path = exchange.getRequestURI().getPath();
        if (path.endsWith("/critical")) return Priority.CRITICAL;
        if (path.endsWith("/background")) return Priority.BACKGROUND;
        return Priority.STANDARD;
    }

    private void handleRoot(HttpExchange exchange) throws IOException {
        if (!"/".equals(exchange.getRequestURI().getPath())) {
            sendText(exchange, 404, "text/plain; charset=utf-8", "Not Found");
            return;
        }
        sendBytes(exchange, 200, "text/html; charset=utf-8", dashboardHtml);
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        sendText(exchange, 200, "application/json", "{\"status\":\"ok\"}");
    }

    private void handleMetrics(HttpExchange exchange) throws IOException {
        sendText(exchange, 200, "application/json", metricsJson());
    }

    private void handleWork(HttpExchange exchange) throws IOException {
        Priority priority = extractPriority(exchange);
        long workMs = switch (priority) {
            case CRITICAL -> 5L;
            case STANDARD -> 20L;
            case BACKGROUND -> 40L;
        };
        long start = System.nanoTime();
        try {
            Thread.sleep(workMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        double elapsedMs = (System.nanoTime() - start) / 1_000_000.0;
        String body = String.format(Locale.ROOT,
                "{\"tier\":\"%s\",\"status\":\"ok\",\"latencyMs\":%.1f}",
                priority.name(), elapsedMs);
        sendText(exchange, 200, "application/json", body);
    }

    private void handleSpike(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())
                && !"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendText(exchange, 405, "application/json", "{\"error\":\"method not allowed\"}");
            return;
        }
        if (!spikeRunning.compareAndSet(false, true)) {
            sendText(exchange, 429, "application/json", "{\"error\":\"spike already running\"}");
            return;
        }

        try {
            String query = exchange.getRequestURI().getQuery();
            int bgCount = clampCount(queryParam(query, "bg", 60));
            int stdCount = clampCount(queryParam(query, "std", 30));
            int critCount = clampCount(queryParam(query, "crit", 15));

            TierStats bg = new TierStats();
            TierStats std = new TierStats();
            TierStats crit = new TierStats();

            List<Future<?>> futures = new ArrayList<>(bgCount + stdCount + critCount);
            for (int i = 0; i < critCount; i++) {
                final long delayMs = i * 25L;
                futures.add(executor.submit(() -> {
                    sleepQuietly(delayMs);
                    hitWork("/api/work/critical", crit);
                }));
            }
            for (int i = 0; i < stdCount; i++) {
                final long delayMs = 30L + (i / 10) * 80L;
                futures.add(executor.submit(() -> {
                    sleepQuietly(delayMs);
                    hitWork("/api/work/standard", std);
                }));
            }
            for (int i = 0; i < bgCount; i++) {
                final long delayMs = 35L + (i / 20) * 80L;
                futures.add(executor.submit(() -> {
                    sleepQuietly(delayMs);
                    hitWork("/api/work/background", bg);
                }));
            }

            for (Future<?> f : futures) {
                try {
                    f.get(15, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                }
            }

            String json = String.format(Locale.ROOT,
                    "{\"critical\":%s,\"standard\":%s,\"background\":%s,\"metrics\":%s}",
                    crit.toJson(), std.toJson(), bg.toJson(), metricsJson());
            sendText(exchange, 200, "application/json", json);
        } finally {
            spikeRunning.set(false);
        }
    }

    private static void sleepQuietly(long millis) {
        if (millis <= 0) return;
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void hitWork(String path, TierStats stats) {
        long start = System.nanoTime();
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port() + path))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<Void> resp = loopbackClient.send(req, HttpResponse.BodyHandlers.discarding());
            long elapsedNanos = System.nanoTime() - start;
            if (resp.statusCode() == 200) {
                stats.recordOk(elapsedNanos);
            } else {
                stats.recordShed(elapsedNanos);
            }
        } catch (Exception e) {
            stats.recordShed(System.nanoTime() - start);
        }
    }

    private String metricsJson() {
        NopeMetrics m = nope.metrics();
        return String.format(Locale.ROOT,
                "{\"accepted\":%d,\"rejected\":%d,\"shedBackground\":%d,\"shedStandard\":%d,"
                        + "\"shedCritical\":%d,\"currentLimit\":%d,\"availablePermits\":%d,"
                        + "\"emaSojournMillis\":%.2f,\"codelDropping\":%b,\"codelDropCount\":%d}",
                m.getAccepted(), m.getRejected(), m.getShedBackground(), m.getShedStandard(),
                m.getShedCritical(), m.getCurrentLimit(), m.getAvailablePermits(),
                m.getEmaSojournMillis(), m.isCoDelDropping(), m.getCoDelDropCount());
    }

    private static int queryParam(String query, String key, int defaultValue) {
        if (query == null || query.isBlank()) return defaultValue;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(key)) {
                try {
                    return Integer.parseInt(pair.substring(eq + 1));
                } catch (NumberFormatException ignored) {
                    return defaultValue;
                }
            }
        }
        return defaultValue;
    }

    private static int clampCount(int value) {
        return Math.max(0, Math.min(MAX_TIER_REQUESTS, value));
    }

    private static byte[] loadDashboardHtml() throws IOException {
        try (InputStream in = NopeDemoServer.class.getResourceAsStream("/demo/index.html")) {
            if (in == null) {
                throw new IOException("Missing resource /demo/index.html");
            }
            return in.readAllBytes();
        }
    }

    private static void sendText(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        sendBytes(exchange, status, contentType, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendBytes(HttpExchange exchange, int status, String contentType, byte[] body)
            throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.getResponseBody().close();
    }

    private static final class TierStats {
        private final LongAdder ok = new LongAdder();
        private final LongAdder shed = new LongAdder();
        private final LongAdder totalNanos = new LongAdder();

        void recordOk(long nanos) {
            ok.increment();
            totalNanos.add(nanos);
        }

        void recordShed(long nanos) {
            shed.increment();
            totalNanos.add(nanos);
        }

        String toJson() {
            long okCount = ok.sum();
            long shedCount = shed.sum();
            long total = okCount + shedCount;
            double avgMs = total == 0 ? 0.0 : (totalNanos.sum() / 1_000_000.0) / total;
            return String.format(Locale.ROOT,
                    "{\"ok\":%d,\"shed\":%d,\"avgMs\":%.1f}", okCount, shedCount, avgMs);
        }
    }
}
