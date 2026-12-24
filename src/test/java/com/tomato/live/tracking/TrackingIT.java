package com.tomato.live.tracking;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.tomato.live.TomatoLiveApplication;
import com.tomato.live.testing.LocalContainers;
import com.tomato.live.testing.TestWebhook;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.data.Offset.offset;
import static org.awaitility.Awaitility.await;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@Testcontainers
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "tomato.eval.enabled=true", "tomato.tracking.keepalive-seconds=1", "tomato.tracking.lifetime-seconds=45",
        "tomato.tracking.max-connections=32", "tomato.dispatch.poll-millis=100", "spring.data.redis.timeout=1s"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class TrackingIT {

    private static final byte[] JWT_KEY = signingKey();
    private static final String HEARTBEAT_KEY = "tomato:rider:{locations}:heartbeat";
    private static final String GEO_KEY = "tomato:rider:{locations}:geo";
    private static final String RETAINED_PREFIX = "tomato:rider:{locations}:last:";
    private static final long RETENTION_SECONDS = 86_400;
    private static final double DELIVERY_OFFSET = .010;
    private static final double START_OFFSET = -.005;
    private static final double MOVE_OFFSET = .004;
    // Redis GEO returns the decoded cell center, which can differ by up to 0.0000027 degrees longitude.
    private static final double GEO_TOLERANCE = .000003;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Container
    static final PostgreSQLContainer POSTGRES = LocalContainers.postgres();

    @Container
    static final GenericContainer<?> REDIS = restartableRedis();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        properties.add("tomato.auth.jwt-secret-base64", () -> Base64.getEncoder().encodeToString(JWT_KEY));
        properties.add("tomato.payment.webhook-secret", () -> TestWebhook.SECRET);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    ObjectMapper json;

    @Autowired
    TrackingStreams hub;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<Stream> connections = new ArrayList<>();

    @AfterEach
    void closeConnections() throws IOException {
        for (Stream stream : connections) {
            stream.close();
        }
        awaitCount(0);
        jdbc.update("DELETE FROM tomato.dispatch_jobs");
        jdbc.update("DELETE FROM tomato.dispatch_offers");
        jdbc.update("DELETE FROM tomato.verified_payments");
        jdbc.update("DELETE FROM tomato.orders");
        List<String> keys = new ArrayList<>(jdbc.queryForList(
                "SELECT ? || id::text FROM tomato.actors WHERE role = 'RIDER'", String.class, RETAINED_PREFIX));
        keys.addAll(List.of(HEARTBEAT_KEY, GEO_KEY, "tomato:dispatch:ready"));
        jdbc.update("DELETE FROM tomato.actors");
        redis.delete(keys);
    }

    @Test
    void validatesBearerRoleOwnershipAndOrderBeforeOpeningStream() {
        Fixture fixture = fixture(1, 1);
        UUID order = create(fixture);
        assertError(trackPath(order), null, 401, "UNAUTHORIZED");
        assertError(trackPath(order), "invalid", 401, "UNAUTHORIZED");
        assertError(trackPath(order), fixture.restaurant().token(), 403, "FORBIDDEN");
        assertError(trackPath(order), fixture.riders().getFirst().token(), 403, "FORBIDDEN");
        assertError(trackPath(order), fixture.otherCustomer().token(), 403, "FORBIDDEN");
        assertError(trackPath(UUID.randomUUID()), fixture.customer().token(), 404, "NOT_FOUND");
        assertError("/api/orders/not-a-uuid/track", fixture.customer().token(), 400, "INVALID_REQUEST");
        assertThat(hub.connectionCount()).isZero();

        JsonNode docs = send(request("GET", "/v3/api-docs", null, null).build(), 200);
        JsonNode operation = docs.path("paths").path("/api/orders/{id}/track").path("get");
        assertThat(operation.path("security").get(0).has("bearerAuth")).isTrue();
        assertThat(operation.path("responses").path("200").path("content").has("text/event-stream")).isTrue();
        assertThat(operation.path("description").asString()).contains("rider_location_updated_at");
        assertThat(operation.path("responses").path("403").path("content").has("application/json")).isTrue();
    }

    @Test
    void streamsCommittedLifecycleAssignmentMovementEtaAndFinalDelivery() throws Exception {
        Fixture fixture = fixture(1, 1);
        Actor rider = fixture.riders().getFirst();
        ping(fixture, rider, START_OFFSET);
        UUID order = create(fixture);
        try (Stream stream = subscribe(order, fixture.customer().token())) {
            JsonNode placed = stream.next();
            assertSnapshot(placed, order, "PLACED");
            assertThat(placed.path("rider_id").isNull()).isTrue();
            assertThat(placed.path("rider_location_updated_at").isNull()).isTrue();
            assertThat(placed.path("rider_online").isNull()).isTrue();
            assertThat(placed.path("eta_seconds").isNull()).isTrue();

            pay(order);
            status(order, fixture.restaurant(), "ACCEPTED");
            assertSnapshot(stream.next(), order, "ACCEPTED");
            status(order, fixture.restaurant(), "READY");
            UUID offer = awaitOffer(rider, order);
            JsonNode pending = stream.next();
            assertSnapshot(pending, order, "READY");
            assertThat(pending.path("rider_id").isNull()).isTrue();
            assertThat(pending.path("rider_location").isNull()).isTrue();
            assertThat(pending.path("rider_location_updated_at").isNull()).isTrue();
            assertThat(pending.path("eta_seconds").isNull()).isTrue();
            assertThat(stream.rawLine()).isEqualTo(": keepalive");

            accept(rider, offer);
            JsonNode assigned = stream.next();
            assertLive(assigned, fixture, rider, START_OFFSET);
            assertThat(timestamp(assigned)).isEqualTo(Instant.ofEpochMilli(
                    redis.opsForZSet().score(HEARTBEAT_KEY, rider.id().toString()).longValue()));
            assertThat(assigned.path("eta_seconds").asLong()).isEqualTo(301);
            assertSnapshot(assigned, order, "READY");

            ping(fixture, rider, MOVE_OFFSET);
            JsonNode moved = stream.next();
            assertLive(moved, fixture, rider, MOVE_OFFSET);
            assertThat(timestamp(moved)).isAfter(timestamp(assigned));
            assertThat(moved.path("eta_seconds").asLong()).isEqualTo(281);

            status(order, rider, "PICKED_UP");
            JsonNode pickedUp = stream.next();
            assertSnapshot(pickedUp, order, "PICKED_UP");
            assertThat(pickedUp.path("eta_seconds").asLong()).isEqualTo(121);

            status(order, rider, "DELIVERED");
            JsonNode delivered = stream.next();
            assertSnapshot(delivered, order, "DELIVERED");
            assertThat(delivered.path("rider_id").asString()).isEqualTo(rider.id().toString());
            assertThat(delivered.path("rider_location").isNull()).isTrue();
            assertThat(delivered.path("rider_location_updated_at").isNull()).isTrue();
            assertThat(delivered.path("rider_online").isNull()).isTrue();
            assertThat(delivered.path("eta_seconds").asLong()).isZero();
            assertThat(stream.rawLine()).isNull();
            awaitCount(0);
            try (Stream terminal = subscribe(order, fixture.customer().token())) {
                assertThat(terminal.next()).isEqualTo(delivered);
                assertThat(terminal.rawLine()).isNull();
            }
        }
    }

    @Test
    void distinguishesStalePresenceFromRedisOutageAndRecoversAfterBoth() throws Exception {
        Fixture fixture = fixture(1, 1);
        Actor rider = fixture.riders().getFirst();
        UUID order = assigned(fixture, rider);
        try (Stream stream = subscribe(order, fixture.customer().token())) {
            JsonNode initial = stream.next();
            assertLive(initial, fixture, rider, START_OFFSET);
            makeOffline(rider);
            JsonNode offline = stream.next();
            assertSnapshot(offline, order, "READY");
            assertThat(offline.path("rider_online").isBoolean()).isTrue();
            assertThat(offline.path("rider_online").asBoolean()).isFalse();
            assertThat(offline.path("eta_seconds").isNull()).isTrue();
            assertThat(offline.path("rider_location")).isEqualTo(initial.path("rider_location"));
            assertThat(timestamp(offline)).isEqualTo(timestamp(initial));
            logPresence("healthy-expired", offline);

            ping(fixture, rider, MOVE_OFFSET);
            JsonNode fresh = stream.next();
            assertLive(fresh, fixture, rider, MOVE_OFFSET);
            assertThat(timestamp(fresh)).isAfter(timestamp(initial));
            logPresence("fresh-before-pause", fresh);

            var docker = DockerClientFactory.instance().client();
            docker.pauseContainerCmd(REDIS.getContainerId()).exec();
            long pausedAt = System.nanoTime();
            try {
                assertThat(docker.inspectContainerCmd(REDIS.getContainerId()).exec().getState().getPaused()).isTrue();
                JsonNode unknown = stream.next();
                assertSnapshot(unknown, order, "READY");
                assertThat(unknown.path("rider_online").isNull()).isTrue();
                assertNoLivePosition(unknown, rider);
                logPresence("confirmed-paused", unknown);
                try (Stream reconnected = subscribe(order, fixture.customer().token())) {
                    assertThat(reconnected.next()).isEqualTo(unknown);
                }
                await().atMost(Duration.ofSeconds(18)).until(() ->
                        System.nanoTime() - pausedAt >= Duration.ofSeconds(15).toNanos());
            } finally {
                docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
                System.out.printf("Tracking Redis pause held for %d ms%n",
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pausedAt));
            }
            JsonNode recovered = stream.next();
            assertLive(recovered, fixture, rider, MOVE_OFFSET);
            assertThat(recovered).isEqualTo(fresh);
            logPresence("after-unpause", recovered);
            assertThat(jdbc.queryForObject("SELECT status FROM tomato.dispatch_offers WHERE order_id = ?",
                    String.class, order)).isEqualTo("ACCEPTED");
        }
    }

    @Test
    void retainsPointThroughLiveCleanupAndExcludesOfflineRiderFromDispatchUntilAnotherPing() throws Exception {
        Fixture fixture = fixture(1, 2);
        Actor rider = fixture.riders().getFirst();
        UUID tracked = assigned(fixture, rider);
        try (Stream stream = subscribe(tracked, fixture.customer().token())) {
            JsonNode initial = stream.next();
            makeOffline(rider);
            JsonNode offline = stream.next();
            assertThat(offline.path("rider_online").asBoolean()).isFalse();
            assertThat(timestamp(offline)).isEqualTo(timestamp(initial));
            assertThat(offline.path("rider_location")).isEqualTo(initial.path("rider_location"));
            await().atMost(TIMEOUT).until(() -> redis.opsForZSet().score(GEO_KEY, rider.id().toString()) == null);
            try (Stream reconnect = subscribe(tracked, fixture.customer().token())) {
                assertThat(reconnect.next()).isEqualTo(offline);
            }

            UUID nextOrder = create(fixture);
            pay(nextOrder);
            status(nextOrder, fixture.restaurant(), "ACCEPTED");
            status(nextOrder, fixture.restaurant(), "READY");
            await().atMost(TIMEOUT).until(() -> Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT due_at > ready_at + interval '500 milliseconds'
                    FROM tomato.dispatch_jobs WHERE order_id = ?
                    """, Boolean.class, nextOrder)));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM tomato.dispatch_offers WHERE order_id = ?",
                    Long.class, nextOrder)).isZero();

            String key = retainedKey(rider);
            assertThat(redis.getExpire(key)).isPositive().isLessThanOrEqualTo(RETENTION_SECONDS);
            assertThat(redis.expire(key, Duration.ofMillis(100))).isTrue();
            await().atMost(TIMEOUT).until(() -> Boolean.FALSE.equals(redis.hasKey(key)));
            JsonNode expired = stream.next();
            assertThat(expired.path("rider_online").isBoolean()).isTrue();
            assertThat(expired.path("rider_online").asBoolean()).isFalse();
            assertNoLivePosition(expired, rider);

            ping(fixture, rider, MOVE_OFFSET);
            JsonNode refreshed = stream.next();
            assertLive(refreshed, fixture, rider, MOVE_OFFSET);
            assertThat(timestamp(refreshed)).isAfter(timestamp(initial));
            assertThat(awaitOffer(rider, nextOrder)).isNotNull();
            assertThat(jdbc.queryForObject("SELECT status FROM tomato.dispatch_offers WHERE order_id = ?",
                    String.class, tracked)).isEqualTo("ACCEPTED");
        }
    }

    @Test
    void concurrentPingsKeepTheRetainedCoordinatesAndTimestampFromTheSameWrite() throws Exception {
        Fixture fixture = fixture(1, 1);
        Actor rider = fixture.riders().getFirst();
        UUID order = assigned(fixture, rider);
        try (Stream stream = subscribe(order, fixture.customer().token())) {
            JsonNode initial = stream.next();
            List<CompletableFuture<JsonNode>> writes = IntStream.rangeClosed(1, 20).mapToObj(index ->
                    sendAsync(locationRequest(fixture, rider, index * .0005, index * .0007), 204)).toList();
            CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
            String[] last = redis.opsForValue().get(retainedKey(rider)).split("\\|");
            Instant acceptedAt = Instant.ofEpochMilli(Long.parseLong(last[0]));
            assertThat(acceptedAt).isAfter(timestamp(initial));
            double lat = Double.parseDouble(last[1]);
            double lng = Double.parseDouble(last[2]);
            JsonNode latest = stream.next(event -> timestamp(event).equals(acceptedAt)
                    && event.path("rider_location").path("lat").asDouble() == lat
                    && event.path("rider_location").path("lng").asDouble() == lng);
            long index = Math.round((lat - fixture.lat()) / .0005);
            assertThat(index).isBetween(1L, 20L);
            assertThat(lng).isCloseTo(fixture.lng() + index * .0007, offset(GEO_TOLERANCE));

            makeOffline(rider);
            JsonNode retained = stream.next();
            assertThat(retained.path("rider_online").asBoolean()).isFalse();
            assertThat(retained.path("rider_location")).isEqualTo(latest.path("rider_location"));
            assertThat(timestamp(retained)).isEqualTo(acceptedAt);
        }
    }

    @Test
    void samePositionPingUpdatesTimestampAndClosingOneSubscriberLeavesTheOtherActive() throws Exception {
        Fixture fixture = fixture(1, 1);
        Actor rider = fixture.riders().getFirst();
        UUID order = assigned(fixture, rider);
        try (Stream first = subscribe(order, fixture.customer().token());
                Stream second = subscribe(order, fixture.customer().token())) {
            JsonNode initial = first.next();
            assertThat(second.next()).isEqualTo(initial);
            ping(fixture, rider, START_OFFSET);
            JsonNode timestampOnly = first.next();
            assertThat(second.next()).isEqualTo(timestampOnly);
            assertThat(timestamp(timestampOnly)).isAfter(timestamp(initial));
            assertThat(timestampOnly.path("rider_location")).isEqualTo(initial.path("rider_location"));
            first.close();
            awaitCount(1);

            ping(fixture, rider, MOVE_OFFSET);
            JsonNode moved = second.next();
            assertLive(moved, fixture, rider, MOVE_OFFSET);
            try (Stream reconnected = subscribe(order, fixture.customer().token())) {
                assertThat(reconnected.next()).isEqualTo(moved);
            }
        }
    }

    @Test
    void redisRestartWithDataLossKeepsAssignmentAndFreshPingRestoresTracking() throws Exception {
        Fixture fixture = fixture(1, 1);
        Actor rider = fixture.riders().getFirst();
        UUID order = assigned(fixture, rider);
        try (Stream stream = subscribe(order, fixture.customer().token())) {
            Instant initial = timestamp(stream.next());
            var docker = DockerClientFactory.instance().client();
            docker.restartContainerCmd(REDIS.getContainerId()).withTimeout(1).exec();
            await().atMost(TIMEOUT).ignoreExceptions().until(() -> Boolean.FALSE.equals(redis.hasKey(retainedKey(rider))));
            JsonNode empty = stream.next(event -> event.path("rider_online").isBoolean()
                    && !event.path("rider_online").asBoolean());
            assertSnapshot(empty, order, "READY");
            assertNoLivePosition(empty, rider);
            assertThat(redis.hasKey(retainedKey(rider))).isFalse();
            logPresence("redis-restarted-empty", empty);

            ping(fixture, rider, MOVE_OFFSET);
            JsonNode refreshed = stream.next();
            assertLive(refreshed, fixture, rider, MOVE_OFFSET);
            assertThat(timestamp(refreshed)).isAfter(initial);
            assertSnapshot(refreshed, order, "READY");
            logPresence("redis-restarted-fresh-ping", refreshed);
        }
    }

    @Test
    void applicationRestartReadsTheRetainedPointFromRedis() throws Exception {
        Fixture fixture = fixture(1, 1);
        Actor rider = fixture.riders().getFirst();
        UUID order = assigned(fixture, rider);
        JsonNode beforeRestart;
        try (ConfigurableApplicationContext first = startAnotherInstance()) {
            makeOffline(rider);
            try (Stream stream = subscribe(appPort(first), order, fixture.customer().token())) {
                beforeRestart = stream.next();
                assertThat(beforeRestart.path("rider_online").asBoolean()).isFalse();
                assertThat(beforeRestart.path("rider_location").isObject()).isTrue();
                assertThat(timestamp(beforeRestart)).isNotNull();
            }
        }
        try (ConfigurableApplicationContext restarted = startAnotherInstance();
                Stream stream = subscribe(appPort(restarted), order, fixture.customer().token())) {
            assertThat(stream.next()).isEqualTo(beforeRestart);
        }
    }

    @Test
    void disconnectCleansUpAndReconnectsWithFreshSnapshotThenCancellationCloses() throws Exception {
        Fixture fixture = fixture(0, 1);
        UUID order = create(fixture);
        try (Stream first = subscribe(order, fixture.customer().token())) {
            assertSnapshot(first.next(), order, "PLACED");
            awaitCount(1);
        }
        awaitCount(0);
        pay(order);
        status(order, fixture.restaurant(), "ACCEPTED");
        try (Stream second = subscribe(order, fixture.customer().token())) {
            assertSnapshot(second.next(), order, "ACCEPTED");
            status(order, fixture.restaurant(), "CANCELLED");
            JsonNode cancelled = second.next();
            assertSnapshot(cancelled, order, "CANCELLED");
            assertThat(cancelled.path("eta_seconds").isNull()).isTrue();
            assertThat(cancelled.path("rider_location").isNull()).isTrue();
            assertThat(cancelled.path("rider_location_updated_at").isNull()).isTrue();
            assertThat(second.rawLine()).isNull();
        }
    }

    @Test
    void closesAtJwtExpiryAndAcceptsAValidTokenOnReconnect() throws Exception {
        Fixture fixture = fixture(0, 1);
        UUID order = create(fixture);
        Instant expiry = Instant.now().plusSeconds(4).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        String token = tokenExpiringAt(fixture.customer(), expiry);
        try (Stream stream = subscribe(order, token)) {
            assertSnapshot(stream.next(), order, "PLACED");
            stream.awaitEnd();
        }
        assertThat(Instant.now()).isAfterOrEqualTo(expiry.minusMillis(150));
        awaitCount(0);
        assertError(trackPath(order), token, 401, "UNAUTHORIZED");
        try (Stream stream = subscribe(order, fixture.customer().token())) {
            assertSnapshot(stream.next(), order, "PLACED");
        }
    }

    @Test
    void connectionLimitReturnsStructuredErrorAndReleasedSlotCanReconnect() throws Exception {
        Fixture fixture = fixture(0, 1);
        UUID order = create(fixture);
        for (int i = 0; i < 32; i++) {
            subscribe(order, fixture.customer().token());
        }
        awaitCount(32);
        assertError(trackPath(order), fixture.customer().token(), 503, "TRACKING_CAPACITY_REACHED");
        connections.getFirst().close();
        awaitCount(31);
        try (Stream replacement = subscribe(order, fixture.customer().token())) {
            assertSnapshot(replacement.next(), order, "PLACED");
            awaitCount(32);
        }
    }

    @Test
    void tracksConcurrentRiderMovementAcrossMultipleOrdersAndSubscribers() throws Exception {
        Fixture fixture = fixture(6, 2);
        List<UUID> orders = new ArrayList<>();
        for (Actor rider : fixture.riders()) {
            orders.add(assigned(fixture, rider));
            orders.add(assigned(fixture, rider));
        }
        for (UUID order : orders) {
            for (int i = 0; i < 2; i++) {
                Stream stream = subscribe(order, fixture.customer().token());
                assertSnapshot(stream.next(), order, "READY");
            }
        }
        awaitCount(24);
        List<Long> samples = new ArrayList<>();
        int peak = hub.connectionCount();
        for (double movement : new double[]{.001, .002, .003}) {
            long start = System.nanoTime();
            List<CompletableFuture<JsonNode>> pings = fixture.riders().stream().map(rider ->
                    sendAsync(locationRequest(fixture, rider, movement), 204)).toList();
            List<CompletableFuture<Long>> arrivals = connections.stream().map(stream -> stream.readAsync(() -> {
                JsonNode event = stream.nextUnchecked(node -> node.path("rider_location").has("lat")
                        && Math.abs(node.path("rider_location").path("lat").asDouble() - fixture.lat() - movement)
                        < GEO_TOLERANCE);
                assertThat(event.path("rider_online").asBoolean()).isTrue();
                return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            })).toList();
            for (CompletableFuture<JsonNode> ping : pings) {
                ping.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            }
            for (CompletableFuture<Long> arrival : arrivals) {
                samples.add(arrival.get(TIMEOUT.toSeconds(), TimeUnit.SECONDS));
            }
        }
        long cleanupStart = System.nanoTime();
        for (Stream stream : connections) {
            stream.close();
        }
        awaitCount(0);
        long cleanupMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cleanupStart);
        var retainedKeys = redis.keys(RETAINED_PREFIX + "*");
        assertThat(retainedKeys).hasSize(6);
        long retainedBytes = 0;
        for (String key : retainedKeys) {
            assertThat(redis.getExpire(key)).isPositive().isLessThanOrEqualTo(RETENTION_SECONDS);
            var usage = REDIS.execInContainer("redis-cli", "--raw", "MEMORY", "USAGE", key);
            assertThat(usage.getExitCode()).isZero();
            retainedBytes += Long.parseLong(usage.getStdout().trim());
        }
        samples.sort(Long::compareTo);
        assertThat(samples).hasSize(72);
        assertThat(samples.getLast()).isLessThan(4000);
        System.out.printf(Locale.ROOT,
                "Phase 7.1 tracking smoke: riders=6 orders=12 pings=18 peak_connections=%d updates=%d errors=0 "
                        + "p50_ms=%d p95_ms=%d max_ms=%d remaining=%d cleanup_ms=%d retained_keys=%d retained_bytes=%d%n",
                peak, samples.size(), percentile(samples, .50), percentile(samples, .95), samples.getLast(),
                hub.connectionCount(), cleanupMillis, retainedKeys.size(), retainedBytes);
    }

    private UUID assigned(Fixture fixture, Actor rider) {
        ping(fixture, rider, START_OFFSET);
        UUID order = create(fixture);
        pay(order);
        status(order, fixture.restaurant(), "ACCEPTED");
        status(order, fixture.restaurant(), "READY");
        accept(rider, awaitOffer(rider, order));
        return order;
    }

    private Fixture fixture(int riders, int capacity) {
        JsonNode actors = send(request("POST", "/api/eval/actors", null, """
                {"riders":%d,"restaurants":1,"customers":2,"near":{"lat":28,"lng":77},"rider_capacity":%d}
                """.formatted(riders, capacity)).build(), 200);
        Actor restaurant = actor(actors.path("restaurants").get(0));
        var point = jdbc.queryForMap("SELECT latitude, longitude FROM tomato.actors WHERE id = ?", restaurant.id());
        List<Actor> allRiders = new ArrayList<>();
        actors.path("riders").forEach(node -> allRiders.add(actor(node)));
        return new Fixture(actor(actors.path("customers").get(0)), actor(actors.path("customers").get(1)), restaurant,
                allRiders, (Double) point.get("latitude"), (Double) point.get("longitude"));
    }

    private UUID create(Fixture fixture) {
        JsonNode order = send(request("POST", "/api/orders", fixture.customer().token(), String.format(Locale.ROOT, """
                {"restaurant_id":"%s","total":249.50,"delivery_lat":%.8f,"delivery_lng":%.8f}
                """, fixture.restaurant().id(), fixture.lat() + DELIVERY_OFFSET, fixture.lng()))
                .header("Idempotency-Key", UUID.randomUUID().toString()).build(), 201);
        return UUID.fromString(order.path("id").asString());
    }

    private void pay(UUID order) {
        String event = TestWebhook.event("evt_" + order, order, "249.50");
        send(request("POST", TestWebhook.PATH, null, event)
                .header("X-Signature", TestWebhook.sign(event)).build(), 200);
    }

    private void status(UUID order, Actor actor, String status) {
        JsonNode updated = send(request("POST", "/api/orders/" + order + "/status", actor.token(),
                "{\"status\":\"" + status + "\"}").build(), 200);
        assertThat(updated.path("status").asString()).isEqualTo(status);
    }

    private void ping(Fixture fixture, Actor rider, double movement) {
        send(locationRequest(fixture, rider, movement), 204);
    }

    private HttpRequest locationRequest(Fixture fixture, Actor rider, double movement) {
        return locationRequest(fixture, rider, movement, 0);
    }

    private HttpRequest locationRequest(Fixture fixture, Actor rider, double latOffset, double lngOffset) {
        return request("POST", "/api/riders/" + rider.id() + "/location", rider.token(),
                "{\"lat\":" + (fixture.lat() + latOffset) + ",\"lng\":" + (fixture.lng() + lngOffset) + "}").build();
    }

    private UUID awaitOffer(Actor rider, UUID order) {
        HttpRequest offers = request("GET", offersPath(rider), rider.token(), null).build();
        return await().atMost(TIMEOUT).until(() -> {
            for (JsonNode offer : send(offers, 200).path("offers")) {
                if (offer.path("order_id").asString().equals(order.toString())) {
                    return UUID.fromString(offer.path("offer_id").asString());
                }
            }
            return null;
        }, id -> id != null);
    }

    private void accept(Actor rider, UUID offer) {
        send(request("POST", offersPath(rider) + "/" + offer + "/accept", rider.token(), null).build(), 200);
    }

    private Stream subscribe(UUID order, String token) throws Exception {
        return subscribe(port, order, token);
    }

    private Stream subscribe(int appPort, UUID order, String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + appPort + trackPath(order)))
                .header("Accept", "text/event-stream").header("Authorization", "Bearer " + token).timeout(TIMEOUT).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/event-stream");
        Stream stream = new Stream(response.body());
        connections.add(stream);
        return stream;
    }

    private void assertError(String path, String token, int status, String code) {
        HttpResponse<String> response = http.sendAsync(trackRequest(path, token), HttpResponse.BodyHandlers.ofString()).join();
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        JsonNode error = json.readTree(response.body());
        assertThat(error.path("code").asString()).isEqualTo(code);
        assertThat(error.path("path").asString()).isEqualTo(path);
    }

    private HttpRequest trackRequest(String path, String token) {
        return request("GET", path, token, null).header("Accept", "text/event-stream").build();
    }

    private HttpRequest.Builder request(String method, String path, String token, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(TIMEOUT);
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
    }

    private JsonNode send(HttpRequest request, int expectedStatus) {
        return sendAsync(request, expectedStatus).join();
    }

    private CompletableFuture<JsonNode> sendAsync(HttpRequest request, int expectedStatus) {
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(reply -> {
            assertThat(reply.statusCode()).as("%s %s", request.method(), request.uri().getPath()).isEqualTo(expectedStatus);
            return reply.body().isEmpty() ? null : json.readTree(reply.body());
        });
    }

    private static void assertSnapshot(JsonNode snapshot, UUID order, String status) {
        assertThat(snapshot.path("order_id").asString()).isEqualTo(order.toString());
        assertThat(snapshot.path("status").asString()).isEqualTo(status);
        assertThat(snapshot.size()).isEqualTo(7);
    }

    private static void assertLive(JsonNode snapshot, Fixture fixture, Actor rider, double movement) {
        assertThat(snapshot.path("rider_id").asString()).isEqualTo(rider.id().toString());
        assertThat(snapshot.path("rider_online").asBoolean()).isTrue();
        assertThat(snapshot.path("rider_location").path("lat").asDouble())
                .isCloseTo(fixture.lat() + movement, offset(GEO_TOLERANCE));
        assertThat(snapshot.path("rider_location").path("lng").asDouble())
                .isCloseTo(fixture.lng(), offset(GEO_TOLERANCE));
        assertThat(snapshot.path("rider_location_updated_at").asString()).endsWith("Z");
    }

    private static void assertNoLivePosition(JsonNode snapshot, Actor rider) {
        assertThat(snapshot.path("rider_id").asString()).isEqualTo(rider.id().toString());
        assertThat(snapshot.path("rider_location").isNull()).isTrue();
        assertThat(snapshot.path("rider_location_updated_at").isNull()).isTrue();
        assertThat(snapshot.path("eta_seconds").isNull()).isTrue();
    }

    private static void logPresence(String step, JsonNode snapshot) {
        System.out.printf("Tracking outage evidence: utc=%s step=%s status=%s assigned=%s online=%s position=%s "
                        + "location_timestamp=%s eta=%s%n", Instant.now(), step, snapshot.path("status").asString(),
                !snapshot.path("rider_id").isNull(), snapshot.path("rider_online"),
                snapshot.path("rider_location").isObject(), snapshot.path("rider_location_updated_at"),
                snapshot.path("eta_seconds"));
    }

    private void awaitCount(int count) {
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(hub.connectionCount()).isEqualTo(count));
    }

    private void makeOffline(Actor rider) {
        redis.opsForZSet().incrementScore(HEARTBEAT_KEY, rider.id().toString(), -61_000);
    }

    private static Instant timestamp(JsonNode snapshot) {
        return Instant.parse(snapshot.path("rider_location_updated_at").asString());
    }

    private static String retainedKey(Actor rider) {
        return RETAINED_PREFIX + rider.id();
    }

    private ConfigurableApplicationContext startAnotherInstance() {
        return new SpringApplicationBuilder(TomatoLiveApplication.class)
                .initializers(context -> TestPropertyValues.of(
                        "server.port=0", "tomato.dispatch.worker-enabled=false",
                        "spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "spring.datasource.username=" + POSTGRES.getUsername(),
                        "spring.datasource.password=" + POSTGRES.getPassword(),
                        "spring.data.redis.host=" + REDIS.getHost(),
                        "spring.data.redis.port=" + REDIS.getMappedPort(6379),
                        "tomato.auth.jwt-secret-base64=" + Base64.getEncoder().encodeToString(JWT_KEY)).applyTo(context))
                .run();
    }

    private static int appPort(ConfigurableApplicationContext context) {
        return ((WebServerApplicationContext) context).getWebServer().getPort();
    }

    private static GenericContainer<?> restartableRedis() {
        // Keep the application's Redis address stable when the test restarts the Docker container.
        try (ServerSocket unused = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            int port = unused.getLocalPort();
            return LocalContainers.redis().withCommand("redis-server", "--save", "", "--appendonly", "no")
                    .withCreateContainerCmdModifier(command -> command.getHostConfig().withPortBindings(new PortBinding(
                            Ports.Binding.bindIpAndPort("127.0.0.1", port), ExposedPort.tcp(6379))));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static String tokenExpiringAt(Actor customer, Instant expiry) {
        var encoder = NimbusJwtEncoder.withSecretKey(new SecretKeySpec(JWT_KEY, "HmacSHA256"))
                .algorithm(MacAlgorithm.HS256).build();
        var claims = JwtClaimsSet.builder().issuer("tomato-live").audience(List.of("tomato-live-api"))
                .subject(customer.id().toString()).claim("role", "CUSTOMER")
                .issuedAt(Instant.now().minusSeconds(10)).expiresAt(expiry).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    private static byte[] signingKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private static long percentile(List<Long> sorted, double p) {
        return sorted.get((int) Math.ceil(sorted.size() * p) - 1);
    }

    private static Actor actor(JsonNode node) {
        return new Actor(UUID.fromString(node.path("id").asString()), node.path("token").asString());
    }

    private static String trackPath(UUID order) {
        return "/api/orders/" + order + "/track";
    }

    private static String offersPath(Actor rider) {
        return "/api/riders/" + rider.id() + "/offers";
    }

    private record Actor(UUID id, String token) {
    }

    private record Fixture(Actor customer, Actor otherCustomer, Actor restaurant, List<Actor> riders,
                           double lat, double lng) {
    }

    private final class Stream implements AutoCloseable {
        private final InputStream body;
        private final BufferedReader lines;

        Stream(InputStream body) {
            this.body = body;
            this.lines = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
        }

        JsonNode next() throws Exception {
            return next(node -> true);
        }

        JsonNode next(Predicate<JsonNode> predicate) throws Exception {
            return readAsync(() -> nextUnchecked(predicate)).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }

        String rawLine() throws Exception {
            return readAsync(lines::readLine).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }

        void awaitEnd() throws Exception {
            readAsync(() -> {
                while (lines.readLine() != null) {
                    // Keepalive comments can arrive before expiry.
                }
                return null;
            }).get(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        }

        JsonNode nextUnchecked(Predicate<JsonNode> predicate) {
            try {
                String line;
                while ((line = lines.readLine()) != null) {
                    if (line.equals("event: tracking")) {
                        String data = lines.readLine();
                        assertThat(data).startsWith("data: ");
                        JsonNode event = json.readTree(data.substring(6));
                        assertThat(lines.readLine()).isEmpty();
                        if (predicate.test(event)) {
                            return event;
                        }
                    }
                }
                throw new AssertionError("Tracking closed before the expected event.");
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }

        <T> CompletableFuture<T> readAsync(Callable<T> read) {
            CompletableFuture<T> result = new CompletableFuture<>();
            Thread.startVirtualThread(() -> {
                try {
                    result.complete(read.call());
                } catch (Throwable ex) {
                    result.completeExceptionally(ex);
                }
            });
            return result;
        }

        @Override
        public void close() throws IOException {
            body.close();
        }
    }
}
