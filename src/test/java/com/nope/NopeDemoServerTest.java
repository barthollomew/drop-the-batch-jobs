package com.nope;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class NopeDemoServerTest {
    private NopeDemoServer server;
    private HttpClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = new NopeDemoServer(0, 6);
        server.start();
        client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Test
    @Timeout(10)
    void rootServesDashboardHtml() throws Exception {
        HttpResponse<String> resp = get("/");
        assertEquals(200, resp.statusCode());
        assertTrue(resp.headers().firstValue("Content-Type").orElse("").contains("text/html"));
        assertTrue(resp.body().contains("drop-the-batch-jobs"));
        assertTrue(resp.body().contains("Trigger Traffic Spike"));
    }

    @Test
    @Timeout(10)
    void healthAndMetricsEndpointsRespond() throws Exception {
        HttpResponse<String> health = get("/health");
        assertEquals(200, health.statusCode());
        assertEquals("{\"status\":\"ok\"}", health.body());

        HttpResponse<String> metrics = get("/api/metrics");
        assertEquals(200, metrics.statusCode());
        assertTrue(metrics.body().contains("\"accepted\""));
        assertTrue(metrics.body().contains("\"shedBackground\""));
        assertTrue(metrics.body().contains("\"currentLimit\""));
    }

    @Test
    @Timeout(10)
    void workEndpointRespondsUnderNormalLoad() throws Exception {
        HttpResponse<String> resp = get("/api/work/critical");
        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("\"tier\":\"CRITICAL\""));
    }

    @Test
    @Timeout(20)
    void spikeShedsLowerPriorityTraffic() throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(uri("/api/spike?bg=50&std=25&crit=12"))
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("\"critical\""));
        assertTrue(resp.body().contains("\"standard\""));
        assertTrue(resp.body().contains("\"background\""));

        NopeMetrics m = server.metrics();
        assertTrue(m.getAccepted() > 0, "Expected accepted requests during spike");
        assertTrue(m.getRejected() > 0, "Expected 503 rejections during spike");
        assertTrue(m.getShedBackground() + m.getShedStandard() > 0,
                "Expected background or standard shedding during spike");
        assertEquals(0, m.getShedCritical(), "Critical requests should not be evicted");
    }

    @Test
    void parsePortHandlesEnvValues() {
        assertEquals(8080, NopeDemoServer.parsePort(null));
        assertEquals(8080, NopeDemoServer.parsePort(""));
        assertEquals(8080, NopeDemoServer.parsePort("invalid"));
        assertEquals(8080, NopeDemoServer.parsePort("0"));
        assertEquals(8080, NopeDemoServer.parsePort("99999"));
        assertEquals(9090, NopeDemoServer.parsePort("9090"));
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(uri(path))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }
}
