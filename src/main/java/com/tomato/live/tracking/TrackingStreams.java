package com.tomato.live.tracking;

import com.tomato.live.demo.DemoScopes;
import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.web.ApiException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
class TrackingStreams {

    private static final Logger LOG = LoggerFactory.getLogger(TrackingStreams.class);
    private final TrackingSnapshots snapshots;
    private final DemoScopes scopes;
    private final TrackingSettings settings;
    private final ObjectMapper json;
    private final Semaphore slots;
    private final Set<TrackingSubscription> subscriptions = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("tracking-poll").factory());

    TrackingStreams(TrackingSnapshots snapshots, DemoScopes scopes, TrackingSettings settings, ObjectMapper json) {
        this.snapshots = snapshots;
        this.scopes = scopes;
        this.settings = settings;
        this.json = json;
        slots = new Semaphore(settings.maxConnections());
    }

    @PostConstruct
    void start() {
        long interval = settings.poll().toMillis();
        scheduler.scheduleWithFixedDelay(this::poll, interval, interval, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
        subscriptions.forEach(TrackingSubscription::close);
    }

    void open(HttpServletRequest request, HttpServletResponse response, ExecutionScope scope, UUID orderId, UUID customerId,
              Instant tokenExpiry) throws IOException {
        checkTokenExpiry(tokenExpiry, response);
        TrackingSnapshot snapshot = snapshots.initial(scope, orderId, customerId);
        byte[] initial = event(snapshot);
        Instant now = checkTokenExpiry(tokenExpiry, response);
        Instant limit = now.plus(settings.lifetime());
        Instant deadline = tokenExpiry.isBefore(limit) ? tokenExpiry : limit;
        if (!slots.tryAcquire()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "TRACKING_CAPACITY_REACHED",
                    "Tracking is temporarily at capacity. Reconnect shortly.");
        }

        AsyncContext context = null;
        TrackingSubscription subscription = null;
        try {
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.setHeader("Cache-Control", "no-store, no-transform");
            response.setHeader("X-Accel-Buffering", "no");
            context = request.startAsync();
            context.setTimeout(Math.max(1, deadline.toEpochMilli() - now.toEpochMilli()));
            subscription = new TrackingSubscription(context, response.getOutputStream(), deadline, scope, snapshot, initial,
                    this::remove);
            subscriptions.add(subscription);
            subscription.start();
        } catch (IOException | RuntimeException ex) {
            if (subscription != null) {
                subscription.close();
            } else {
                slots.release();
                if (context != null) {
                    context.complete();
                }
            }
            throw ex;
        }
    }

    int connectionCount() {
        return subscriptions.size();
    }

    private static Instant checkTokenExpiry(Instant expiry, HttpServletResponse response) {
        Instant now = Instant.now();
        if (expiry == null || !now.isBefore(expiry)) {
            response.setHeader("WWW-Authenticate", "Bearer");
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "A valid bearer token is required.");
        }
        return now;
    }

    private void remove(TrackingSubscription subscription) {
        if (subscriptions.remove(subscription)) {
            slots.release();
        }
    }

    private void poll() {
        var active = subscriptions.stream()
                .filter(TrackingSubscription::active)
                .collect(Collectors.groupingBy(TrackingSubscription::scope,
                        Collectors.groupingBy(TrackingSubscription::orderId)));
        active.forEach(this::refresh);
    }

    private void refresh(ExecutionScope scope, Map<UUID, List<TrackingSubscription>> active) {
        try {
            if (!scopes.active(scope)) {
                active.values().forEach(clients -> clients.forEach(TrackingSubscription::close));
                return;
            }
            Map<UUID, TrackingSnapshot> current = snapshots.current(scope, active.keySet());
            active.forEach((orderId, clients) -> {
                TrackingSnapshot snapshot = current.get(orderId);
                if (snapshot != null) {
                    byte[] bytes = null;
                    for (TrackingSubscription client : clients) {
                        if (client.changed(snapshot)) {
                            if (bytes == null) {
                                bytes = event(snapshot);
                            }
                            client.publish(snapshot, bytes);
                        }
                    }
                }
            });
        } catch (RuntimeException ex) {
            // A later tick will retry without closing existing streams or echoing query data.
            LOG.debug("Tracking refresh failed ({})", ex.getClass().getSimpleName());
        }
        long cutoff = System.nanoTime() - settings.keepalive().toNanos();
        active.values().forEach(clients -> clients.forEach(client -> client.keepalive(cutoff)));
    }

    private byte[] event(TrackingSnapshot snapshot) {
        return ("event: tracking\ndata: " + json.writeValueAsString(snapshot) + "\n\n")
                .getBytes(StandardCharsets.UTF_8);
    }
}
