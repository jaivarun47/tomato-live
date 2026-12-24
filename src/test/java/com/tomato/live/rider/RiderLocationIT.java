package com.tomato.live.rider;

import com.tomato.live.TomatoLiveApplication;
import com.tomato.live.testing.LocalContainers;
import com.tomato.live.web.ApiException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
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

import static com.tomato.live.rider.RiderLocations.GEO_KEY;
import static com.tomato.live.rider.RiderLocations.HEARTBEAT_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@Testcontainers
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "tomato.eval.enabled=true", "tomato.rider.cleanup-interval=1h", "spring.data.redis.timeout=1s"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RiderLocationIT {

    private static final double LAT = 28.4744;
    private static final double LNG = 77.504;
    private static final String BODY = coordinates(LAT, LNG);
    private static final String JWT_KEY = signingKey();

    @Container
    static final PostgreSQLContainer POSTGRES = LocalContainers.postgres();

    @Container
    static final GenericContainer<?> REDIS = LocalContainers.redis();

    @DynamicPropertySource
    static void dependencies(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        properties.add("tomato.auth.jwt-secret-base64", () -> JWT_KEY);
    }

    @LocalServerPort
    int port;

    @Autowired
    RiderLocations locations;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper json;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void clearOnlyTheLocationKeysInTheIsolatedTestRedis() {
        redis.delete(List.of(GEO_KEY, HEARTBEAT_KEY));
    }

    @Test
    void provisionedRiderStartsOfflineAndPingsReplaceTheIndexedLocation() {
        Credential rider = riders(1).getFirst();
        Map<String, Object> seed = seedCoordinates(rider.id());
        assertThat(locations.latest(rider.id())).isEmpty();
        assertThat(locations.isOnline(rider.id())).isFalse();

        assertNoContent(ping(rider, BODY));
        assertLocation(locations, rider.id(), LAT, LNG);
        assertThat(locations.isOnline(rider.id())).isTrue();
        double heartbeat = heartbeatScore(rider.id());
        redis.opsForZSet().add(HEARTBEAT_KEY, rider.id().toString(), heartbeat - 50_000);
        assertThat(locations.isOnline(rider.id())).isTrue();

        assertNoContent(ping(rider, coordinates(LAT + .02, LNG + .02)));
        assertLocation(locations, rider.id(), LAT + .02, LNG + .02);
        assertThat(heartbeatScore(rider.id())).isGreaterThan(heartbeat - 50_000);
        assertThat(redis.opsForZSet().zCard(GEO_KEY)).isEqualTo(1L);
        assertThat(redis.opsForZSet().zCard(HEARTBEAT_KEY)).isEqualTo(1L);
        assertThat(seedCoordinates(rider.id())).isEqualTo(seed);
    }

    @Test
    void rejectsUnauthenticatedCrossRiderAndWrongRoleUpdates() {
        JsonNode actors = provision(2, 1);
        Credential rider = credential(actors.path("riders").get(0));
        Credential other = credential(actors.path("riders").get(1));
        Credential customer = credential(actors.path("customers").get(0));
        assertError(send(locationRequest(rider.id().toString(), null, BODY)), 401, "UNAUTHORIZED");
        assertError(send(locationRequest(rider.id().toString(), "invalid-jwt", BODY)), 401, "UNAUTHORIZED");
        assertError(send(locationRequest(rider.id().toString(), customer.token(), BODY)), 403, "FORBIDDEN");
        assertError(send(locationRequest(other.id().toString(), rider.token(), BODY)), 403, "FORBIDDEN");
        assertThat(redis.opsForZSet().zCard(GEO_KEY)).isZero();
    }

    @Test
    void rejectsMalformedIdsAndTokensForRemovedRiders() {
        Credential rider = riders(1).getFirst();
        assertError(send(locationRequest("invalid-uuid", rider.token(), BODY)), 400, "INVALID_REQUEST");
        jdbc.update("DELETE FROM tomato.actors WHERE id = ?", rider.id());
        assertError(ping(rider, BODY), 404, "RIDER_NOT_FOUND");
        assertThat(locations.isOnline(rider.id())).isFalse();
    }

    @Test
    void rejectsInvalidCoordinatesAndAcceptsBothGeoEdges() {
        Credential rider = riders(1).getFirst();
        for (String invalid : List.of("{}", "{\"lat\":28}", "{\"lat\":null,\"lng\":1}",
                "{\"lat\":85.051128781,\"lng\":1}", "{\"lat\":-85.051128781,\"lng\":1}",
                "{\"lat\":0,\"lng\":180.1}", "{\"lat\":0,\"lng\":-181}")) {
            assertError(ping(rider, invalid), 400, "VALIDATION_FAILED");
        }
        for (String malformed : List.of("{", "{\"lat\":\"28\",\"lng\":77}", "{\"lat\":NaN,\"lng\":0}",
                "{\"lat\":0,\"lng\":Infinity}", "{\"lat\":[],\"lng\":0}")) {
            assertError(ping(rider, malformed), 400, "MALFORMED_JSON");
        }
        assertThat(locations.latest(rider.id())).isEmpty();

        assertNoContent(ping(rider, "{\"lat\":85.05112878,\"lng\":180}"));
        assertLocation(locations, rider.id(), 85.05112878, 180);
        assertNoContent(ping(rider, "{\"lat\":-85.05112878,\"lng\":-180}"));
        assertLocation(locations, rider.id(), -85.05112878, -180);
    }

    @Test
    void nearbySearchFiltersRadiusAndHeartbeatAndOrdersByDistance() {
        List<Credential> riders = riders(5);
        for (int i = 0; i < riders.size(); i++) {
            assertNoContent(ping(riders.get(i), coordinates(LAT + i * .001, LNG)));
        }
        Credential missingHeartbeat = riders.get(1);
        Credential expired = riders.get(2);
        redis.opsForZSet().remove(HEARTBEAT_KEY, missingHeartbeat.id().toString());
        backdate(expired.id(), 60_000);
        assertThat(redis.opsForZSet().zCard(GEO_KEY)).isEqualTo(5L);
        assertThat(locations.isOnline(missingHeartbeat.id())).isFalse();
        assertThat(locations.latest(expired.id())).isEmpty();

        List<RiderLocations.NearbyRider> result = locations.nearby(LAT, LNG, 380);
        assertThat(result).extracting(RiderLocations.NearbyRider::riderId)
                .containsExactly(riders.getFirst().id(), riders.get(3).id());
        assertThat(result.getFirst().distanceMeters()).isLessThan(1);
        assertThat(result.getLast().distanceMeters()).isBetween(330.0, 340.0);
        assertThat(result.getLast().lastHeartbeat())
                .isEqualTo(locations.latest(riders.get(3).id()).orElseThrow().lastHeartbeat());

        assertNoContent(ping(expired, coordinates(LAT + .002, LNG)));
        assertThat(locations.nearby(LAT, LNG, 380)).extracting(RiderLocations.NearbyRider::riderId)
                .containsExactly(riders.getFirst().id(), expired.id(), riders.get(3).id());
    }

    @Test
    void configuredShortTimeoutExpiresWithoutCleanupAndAllowsRecovery() {
        UUID id = riders(1).getFirst().id();
        RiderLocations shortWindow = new RiderLocations(redis, 1, 86_400);
        shortWindow.update(id, LAT, LNG);
        assertThat(shortWindow.isOnline(id)).isTrue();
        await().atMost(Duration.ofSeconds(4)).until(() -> !shortWindow.isOnline(id));
        assertThat(redis.opsForZSet().score(GEO_KEY, id.toString())).isNotNull();
        assertThat(shortWindow.nearby(LAT, LNG, 100)).isEmpty();
        shortWindow.update(id, LAT, LNG);
        assertThat(shortWindow.isOnline(id)).isTrue();
    }

    @Test
    void maintenanceHasABatchLimitAndPreservesFreshLocations() {
        List<UUID> stale = IntStream.range(0, 257).mapToObj(index -> UUID.randomUUID()).toList();
        stale.forEach(id -> locations.update(id, LAT, LNG));
        UUID fresh = UUID.randomUUID();
        locations.update(fresh, LAT, LNG);
        stale.forEach(id -> backdate(id, 60_000));
        assertThat(locations.purgeExpired()).isEqualTo(256);
        assertThat(redis.opsForZSet().zCard(GEO_KEY)).isEqualTo(2L);
        assertThat(locations.nearby(LAT, LNG, 100)).extracting(RiderLocations.NearbyRider::riderId)
                .containsExactly(fresh);
        assertThat(locations.purgeExpired()).isOne();
        assertThat(redis.opsForZSet().zCard(HEARTBEAT_KEY)).isEqualTo(1L);
    }

    @Test
    void concurrentUpdatesAndCleanupLeaveConsistentMembers() {
        List<Credential> riders = riders(2);
        Credential first = riders.getFirst();
        Credential other = riders.getLast();
        assertNoContent(ping(first, BODY));
        backdate(first.id(), 60_000);

        CompletableFuture<Long> clean = CompletableFuture.supplyAsync(locations::purgeExpired);
        CompletableFuture<Reply> left = sendAsync(locationRequest(first.id().toString(), first.token(), BODY));
        CompletableFuture<Reply> right = sendAsync(locationRequest(first.id().toString(), first.token(),
                coordinates(LAT + .01, LNG + .01)));
        CompletableFuture<Reply> different = sendAsync(locationRequest(other.id().toString(), other.token(), BODY));
        CompletableFuture.allOf(clean, left, right, different).join();
        List.of(left, right, different).forEach(reply -> assertNoContent(reply.join()));

        RiderLocations.Location location = locations.latest(first.id()).orElseThrow();
        if (location.lat() < LAT + .005) {
            assertLocation(locations, first.id(), LAT, LNG);
        } else {
            assertLocation(locations, first.id(), LAT + .01, LNG + .01);
        }
        assertLocation(locations, other.id(), LAT, LNG);
        assertThat(redis.opsForZSet().zCard(GEO_KEY)).isEqualTo(2L);
        assertThat(redis.opsForZSet().zCard(HEARTBEAT_KEY)).isEqualTo(2L);
    }

    @Test
    void rejectsAnInvalidRedisKeyBeforeChangingTheExistingGeoMember() {
        Credential rider = riders(1).getFirst();
        assertNoContent(ping(rider, BODY));
        Double originalGeoScore = redis.opsForZSet().score(GEO_KEY, rider.id().toString());
        redis.delete(HEARTBEAT_KEY);
        redis.opsForValue().set(HEARTBEAT_KEY, "invalid-key-type");

        assertError(ping(rider, coordinates(LAT + .1, LNG + .1)), 503, "RIDER_LOCATION_UNAVAILABLE");
        assertThat(redis.opsForZSet().score(GEO_KEY, rider.id().toString())).isEqualTo(originalGeoScore);
        redis.delete(HEARTBEAT_KEY);
        assertThat(locations.isOnline(rider.id())).isFalse();
        assertNoContent(ping(rider, coordinates(LAT + .1, LNG + .1)));
        assertLocation(locations, rider.id(), LAT + .1, LNG + .1);
    }

    @Test
    void redisOutageFailsClosedWhileLivenessStaysUpAndUpdatesRecover() {
        Credential rider = riders(1).getFirst();
        assertNoContent(ping(rider, BODY));
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertError(ping(rider, BODY), 503, "RIDER_LOCATION_UNAVAILABLE");
            assertThatThrownBy(() -> locations.isOnline(rider.id())).isInstanceOfSatisfying(ApiException.class,
                    error -> assertThat(error.code()).isEqualTo("RIDER_LOCATION_UNAVAILABLE"));
            assertThat(get("/actuator/health/readiness").status()).isEqualTo(503);
            assertThat(get("/actuator/health/liveness").status()).isEqualTo(200);
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> get("/actuator/health/readiness").status() == 200);
        assertNoContent(ping(rider, coordinates(LAT + .01, LNG)));
        assertLocation(locations, rider.id(), LAT + .01, LNG);
    }

    @Test
    void applicationRestartUsesExistingRedisAndDataLossRequiresANewPing() {
        Credential rider = riders(1).getFirst();
        try (ConfigurableApplicationContext first = startAnotherInstance()) {
            first.getBean(RiderLocations.class).update(rider.id(), LAT, LNG);
        }
        try (ConfigurableApplicationContext restarted = startAnotherInstance()) {
            RiderLocations restartedLocations = restarted.getBean(RiderLocations.class);
            assertLocation(restartedLocations, rider.id(), LAT, LNG);
            redis.delete(List.of(GEO_KEY, HEARTBEAT_KEY));
            assertThat(restartedLocations.isOnline(rider.id())).isFalse();
            assertThat(restartedLocations.nearby(LAT, LNG, 100)).isEmpty();
            assertNoContent(ping(rider, BODY));
            assertLocation(restartedLocations, rider.id(), LAT, LNG);
        }
    }

    @Test
    void documentsTheRiderLocationApiWithItsBearerRequirement() {
        Reply report = get("/v3/api-docs");
        assertThat(report.status()).isEqualTo(200);
        JsonNode operation = json.readTree(report.body()).path("paths").path("/api/riders/{id}/location").path("post");
        assertThat(operation.path("security").get(0).has("bearerAuth")).isTrue();
        assertThat(operation.path("requestBody").path("content").has("application/json")).isTrue();
        for (String status : List.of("204", "400", "401", "403", "404", "503")) {
            assertThat(operation.path("responses").has(status)).isTrue();
        }
    }

    @Test
    void qualifies100RidersPingingEveryFiveSecondsAlongsideNearbySearches() {
        List<Credential> riders = riders(100);
        AtomicInteger inFlight = new AtomicInteger();
        LongAdder queries = new LongAdder();
        LongAdder overlapQueries = new LongAdder();
        LongAdder queryErrors = new LongAdder();
        List<CompletableFuture<List<Sample>>> waves = new ArrayList<>();
        List<Sample> samples = new ArrayList<>();
        try (var scheduler = Executors.newScheduledThreadPool(2)) {
            ScheduledFuture<?> searchTask = scheduler.scheduleWithFixedDelay(() -> {
                queries.increment();
                if (inFlight.get() > 0) {
                    overlapQueries.increment();
                }
                try {
                    locations.nearby(LAT, LNG, 500);
                } catch (RuntimeException ex) {
                    queryErrors.increment();
                }
            }, 0, 25, TimeUnit.MILLISECONDS);
            try {
                for (int wave = 0; wave < 3; wave++) {
                    int round = wave;
                    waves.add(CompletableFuture.supplyAsync(() -> IntStream.range(0, riders.size())
                            .mapToObj(index -> timedPing(riders.get(index), round, index, inFlight)).toList(),
                            CompletableFuture.delayedExecutor(5L * wave, TimeUnit.SECONDS, scheduler))
                            .thenCompose(pings -> CompletableFuture.allOf(pings.toArray(CompletableFuture[]::new))
                                    .thenApply(ignored -> pings.stream().map(CompletableFuture::join).toList())));
                }
                for (CompletableFuture<List<Sample>> wave : waves) {
                    samples.addAll(wave.orTimeout(40, TimeUnit.SECONDS).join());
                }
            } finally {
                searchTask.cancel(false);
            }
        }

        long completed = samples.stream().filter(sample -> sample.status() != -1).count();
        long errors = samples.stream().filter(sample -> sample.status() != 204).count();
        List<Long> latencies = samples.stream().filter(sample -> sample.status() == 204)
                .map(Sample::nanos).sorted().toList();
        assertThat(latencies).isNotEmpty();
        System.out.printf(Locale.ROOT, """
                RIDER_LOAD attempted=%d completed=%d errors=%d p50_ms=%.2f p95_ms=%.2f nearby_queries=%d overlap_queries=%d query_errors=%d%n\
                """, samples.size(), completed, errors, percentileMillis(latencies, .50), percentileMillis(latencies, .95),
                queries.sum(), overlapQueries.sum(), queryErrors.sum());

        assertThat(samples).hasSize(300);
        assertThat(completed).isEqualTo(300);
        assertThat(errors).isZero();
        assertThat(queryErrors.sum()).isZero();
        assertThat(overlapQueries.sum()).isPositive();
        assertThat(redis.opsForZSet().zCard(GEO_KEY)).isEqualTo(100L);
        assertThat(redis.opsForZSet().zCard(HEARTBEAT_KEY)).isEqualTo(100L);
        assertThat(locations.nearby(LAT, LNG, 500)).extracting(RiderLocations.NearbyRider::riderId)
                .containsExactlyInAnyOrderElementsOf(riders.stream().map(Credential::id).toList());
        for (int i = 0; i < riders.size(); i++) {
            assertLocation(locations, riders.get(i).id(), benchmarkLat(2, i), benchmarkLng(i));
        }
    }

    private CompletableFuture<Sample> timedPing(Credential rider, int wave, int index, AtomicInteger inFlight) {
        HttpRequest ping = locationRequest(rider.id().toString(), rider.token(),
                coordinates(benchmarkLat(wave, index), benchmarkLng(index)));
        long started = System.nanoTime();
        inFlight.incrementAndGet();
        return sendAsync(ping).handle((reply, failure) -> {
            long elapsed = System.nanoTime() - started;
            inFlight.decrementAndGet();
            return new Sample(failure == null ? reply.status() : -1, elapsed);
        });
    }

    private static double benchmarkLat(int wave, int index) {
        return LAT + wave * .0001 + index * .000001;
    }

    private static double benchmarkLng(int index) {
        return LNG + index * .000003;
    }

    private static double percentileMillis(List<Long> sorted, double percentile) {
        return sorted.get((int) Math.ceil(percentile * sorted.size()) - 1) / 1_000_000.0;
    }

    private ConfigurableApplicationContext startAnotherInstance() {
        return new SpringApplicationBuilder(TomatoLiveApplication.class)
                .initializers(context -> TestPropertyValues.of(
                        "server.port=0",
                        "spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "spring.datasource.username=" + POSTGRES.getUsername(),
                        "spring.datasource.password=" + POSTGRES.getPassword(),
                        "spring.data.redis.host=" + REDIS.getHost(),
                        "spring.data.redis.port=" + REDIS.getMappedPort(6379),
                        "tomato.rider.cleanup-interval=1h").applyTo(context))
                .run();
    }

    private Map<String, Object> seedCoordinates(UUID id) {
        return jdbc.queryForMap("SELECT latitude, longitude FROM tomato.actors WHERE id = ?", id);
    }

    private double heartbeatScore(UUID id) {
        return redis.opsForZSet().score(HEARTBEAT_KEY, id.toString());
    }

    private void backdate(UUID id, long milliseconds) {
        redis.opsForZSet().add(HEARTBEAT_KEY, id.toString(), heartbeatScore(id) - milliseconds);
    }

    private static void assertLocation(RiderLocations store, UUID id, double lat, double lng) {
        RiderLocations.Location result = store.latest(id).orElseThrow();
        assertThat(result.lat()).isCloseTo(lat, within(.000005));
        assertThat(result.lng()).isCloseTo(lng, within(.000005));
    }

    private static void assertNoContent(Reply reply) {
        assertThat(reply.status()).isEqualTo(204);
        assertThat(reply.body()).isEmpty();
    }

    private void assertError(Reply reply, int status, String code) {
        assertThat(reply.status()).isEqualTo(status);
        JsonNode error = json.readTree(reply.body());
        assertThat(error.path("status").asInt()).isEqualTo(status);
        assertThat(error.path("code").asString()).isEqualTo(code);
        assertThat(error.path("violations").isArray()).isTrue();
    }

    private List<Credential> riders(int count) {
        JsonNode group = provision(count, 0).path("riders");
        return IntStream.range(0, group.size()).mapToObj(i -> credential(group.get(i))).toList();
    }

    private JsonNode provision(int riders, int customers) {
        String body = """
                {"riders":%d,"restaurants":0,"customers":%d,"near":{"lat":28.4744,"lng":77.504},"rider_capacity":2}
                """.formatted(riders, customers);
        Reply response = send(request("/api/eval/actors", null, body));
        assertThat(response.status()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private static Credential credential(JsonNode node) {
        return new Credential(UUID.fromString(node.path("id").asString()), node.path("token").asString());
    }

    private Reply ping(Credential rider, String body) {
        return send(locationRequest(rider.id().toString(), rider.token(), body));
    }

    private HttpRequest locationRequest(String riderId, String token, String body) {
        return request("/api/riders/" + riderId + "/location", token, body);
    }

    private Reply get(String path) {
        return send(request(path, null, null));
    }

    private HttpRequest request(String path, String token, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (body == null) {
            return builder.GET().build();
        }
        return builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private Reply send(HttpRequest request) {
        return sendAsync(request).join();
    }

    private CompletableFuture<Reply> sendAsync(HttpRequest request) {
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> new Reply(response.statusCode(), response.body()));
    }

    private static String coordinates(double lat, double lng) {
        return "{\"lat\":" + lat + ",\"lng\":" + lng + "}";
    }

    private static String signingKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private record Credential(UUID id, String token) {
    }

    private record Reply(int status, String body) {
    }

    private record Sample(int status, long nanos) {
    }
}
