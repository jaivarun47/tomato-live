package com.tomato.live.simulation;

import com.tomato.live.demo.DemoJwtTokens;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class SimulationTracking {
    private final DemoJwtTokens tokens;
    private final WebServerApplicationContext server;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER).build();

    SimulationTracking(DemoJwtTokens tokens, WebServerApplicationContext server, ObjectMapper json) {
        this.tokens = tokens;
        this.server = server;
        this.json = json;
    }

    Observation open(SimulationRuns.Lease lease, UUID customer, UUID order, SimulationMetrics metrics) {
        var observation = new Observation();
        observation.task = Thread.startVirtualThread(() -> sample(observation, lease, customer, order, metrics));
        return observation;
    }

    private void sample(Observation observation, SimulationRuns.Lease lease, UUID customer, UUID order,
                        SimulationMetrics metrics) {
        URI endpoint = URI.create("http://127.0.0.1:" + server.getWebServer().getPort()
                + "/api/demo/orders/" + order + "/track");
        boolean terminal = false;
        try {
            String token = tokens.issueTracking(lease.session(), lease.scope(), customer, lease.deadline());
            metrics.request("trackingHttp");
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(8)).header("Accept", "text/event-stream")
                    .header("Authorization", "Bearer " + token).GET().build();
            long started = System.nanoTime();
            var response = http.send(request, HttpResponse.BodyHandlers.ofLines());
            try (Stream<String> lines = response.body()) {
                observation.lines = lines;
                if (observation.stopping) {
                    return;
                }
                if (response.statusCode() != 200) {
                    metrics.failed();
                    return;
                }
                metrics.opened(Duration.ofNanos(System.nanoTime() - started).toMillis());
                String previousLocation = null;
                for (var events = lines.iterator(); !observation.stopping && events.hasNext();) {
                    String line = events.next();
                    if (!line.startsWith("data:")) {
                        continue;
                    }
                    var snapshot = json.readTree(line.substring(5));
                    if (!order.toString().equals(snapshot.path("order_id").asString())) {
                        throw new IOException("Tracking order mismatch.");
                    }
                    String status = snapshot.path("status").asString();
                    if ("DELIVERED".equals(status)) {
                        metrics.terminal();
                        terminal = true;
                    }
                    var rawTime = snapshot.path("rider_location_updated_at");
                    if (!rawTime.isString()) {
                        continue;
                    }
                    String seen = rawTime.asString();
                    if (previousLocation != null && !seen.equals(previousLocation)) {
                        metrics.propagated(Duration.between(Instant.parse(seen), Instant.now()).toMillis());
                    }
                    previousLocation = seen;
                }
                if (terminal && !observation.stopping) {
                    metrics.closedAfterTerminal();
                }
            }
        } catch (IOException | InterruptedException | RuntimeException ex) {
            if (!observation.stopping) {
                metrics.failed();
            }
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
    }

    static final class Observation implements AutoCloseable {
        private volatile Stream<String> lines;
        private volatile boolean stopping;
        private Thread task;

        boolean running() { return task.isAlive(); }

        @Override
        public void close() {
            stopping = true;
            if (lines != null) {
                lines.close();
            }
            task.interrupt();
        }
    }
}
