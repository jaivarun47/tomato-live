package com.tomato.live.dispatch;

import com.tomato.live.TomatoLiveApplication;
import com.tomato.live.testing.LocalContainers;
import com.tomato.live.testing.TestWebhook;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.sql.Connection;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@Testcontainers
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "tomato.eval.enabled=true", "tomato.dispatch.worker-enabled=false",
        "tomato.dispatch.retry-millis=200", "spring.data.redis.timeout=1s"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DispatchIT {

    private static final String JWT_KEY = signingKey();
    private static final String GEO_KEY = "tomato:rider:{locations}:geo";
    private static final String HEARTBEAT_KEY = "tomato:rider:{locations}:heartbeat";

    @Container
    static final PostgreSQLContainer POSTGRES = LocalContainers.postgres();

    @Container
    static final GenericContainer<?> REDIS = LocalContainers.redis();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        properties.add("tomato.auth.jwt-secret-base64", () -> JWT_KEY);
        properties.add("tomato.payment.webhook-secret", () -> TestWebhook.SECRET);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    ObjectMapper json;

    @Autowired
    DispatchWorker worker;

    @Autowired
    MeterRegistry meters;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeEach
    void resetFixtureDataInDisposableContainers() {
        jdbc.update("DELETE FROM tomato.dispatch_jobs");
        jdbc.update("DELETE FROM tomato.dispatch_offers");
        jdbc.update("DELETE FROM tomato.verified_payments");
        jdbc.update("DELETE FROM tomato.orders");
        jdbc.update("DELETE FROM tomato.actors");
        redis.delete(List.of(DispatchWorker.QUEUE_KEY, GEO_KEY, HEARTBEAT_KEY));
    }

    @Test
    void paidReadyOrderMakesOneJobAndNearestRiderCanCompleteIt() {
        Fixture fixture = fixture(3, 1);
        Credential nearest = fixture.riders().getFirst();
        Credential second = fixture.riders().get(1);
        Credential far = fixture.riders().getLast();
        ping(fixture, nearest, .0001);
        ping(fixture, second, .004);
        ping(fixture, far, .1);
        UUID order = ready(fixture);
        assertStatus(update(order, fixture.restaurant(), "READY"), "READY");
        assertThat(count("dispatch_jobs", order)).isOne();
        assertThat(count("dispatch_offers", order)).isZero();
        assertThat(offers(nearest).isEmpty()).isTrue();

        worker.cycle();
        worker.process(order); // Duplicate queue delivery.
        UUID offer = onlyOffer(nearest, order);
        assertThat(offers(second).isEmpty()).isTrue();
        assertThat(offers(far).isEmpty()).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT extract(epoch FROM expires_at - created_at) FROM tomato.dispatch_offers WHERE id = ?
                """, Double.class, offer)).isEqualTo(30);

        assertError(send(request("GET", orderPath(order), second.token(), null)), 403, "FORBIDDEN");
        assertError(update(order, second, "PICKED_UP"), 403, "FORBIDDEN");
        Reply accepted = send(acceptRequest(nearest, offer));
        assertThat(accepted.status()).isEqualTo(200);
        assertThat(accepted.body().size()).isEqualTo(3);
        assertThat(accepted.body().path("offer_id").asString()).isEqualTo(offer.toString());
        assertThat(accepted.body().path("order_id").asString()).isEqualTo(order.toString());
        assertThat(accepted.body().path("rider_id").asString()).isEqualTo(nearest.id().toString());
        assertThat(offers(nearest).isEmpty()).isTrue();

        Reply assignedOrder = send(request("GET", orderPath(order), nearest.token(), null));
        assertStatus(assignedOrder, "READY");
        assertThat(assignedOrder.body().path("rider_id").asString()).isEqualTo(nearest.id().toString());
        assertError(update(order, nearest, "DELIVERED"), 409, "INVALID_ORDER_TRANSITION");
        assertError(update(order, second, "PICKED_UP"), 403, "FORBIDDEN");
        assertError(update(order, fixture.restaurant(), "PICKED_UP"), 403, "FORBIDDEN");
        assertStatus(update(order, nearest, "PICKED_UP"), "PICKED_UP");
        assertError(update(order, second, "DELIVERED"), 403, "FORBIDDEN");
        assertStatus(update(order, nearest, "DELIVERED"), "DELIVERED");
        assertStatus(update(order, nearest, "DELIVERED"), "DELIVERED");
        assertThat(send(acceptRequest(nearest, offer)).body()).isEqualTo(accepted.body());
        assertThat(offerStatus(offer)).isEqualTo("COMPLETED");
        assertThat(occupied(nearest)).isZero();
        assertThat(count("dispatch_offers", order)).isOne();
        assertThat(count("dispatch_jobs", order)).isZero();
    }

    @Test
    void selectsFartherRiderWhenNearestIsOfflineOrAtCapacityAndSkipsOutsideRadius() {
        Fixture fixture = fixture(3, 1);
        Credential nearest = fixture.riders().getFirst();
        Credential second = fixture.riders().get(1);
        Credential outside = fixture.riders().getLast();
        ping(fixture, second, .003);
        ping(fixture, outside, .1);
        UUID first = ready(fixture);
        worker.cycle();
        onlyOffer(second, first);
        ping(fixture, nearest, .0001);
        UUID next = ready(fixture);
        worker.cycle();
        onlyOffer(nearest, next);
        assertThat(send(acceptRequest(second, onlyOffer(second, first))).status()).isEqualTo(200);
        assertStatus(update(first, second, "PICKED_UP"), "PICKED_UP");
        assertStatus(update(first, second, "DELIVERED"), "DELIVERED");
        UUID alternate = ready(fixture);
        worker.cycle();
        onlyOffer(second, alternate);
        UUID waiting = ready(fixture);
        worker.cycle();
        assertThat(count("dispatch_offers", waiting)).isZero();
        assertThat(count("dispatch_jobs", waiting)).isOne();
        assertThat(offers(outside).isEmpty()).isTrue();
    }

    @Test
    void securesOfferListAcceptAndDocumentsTheBodylessContract() {
        Fixture fixture = fixture(2, 1);
        Credential owner = fixture.riders().getFirst();
        Credential other = fixture.riders().getLast();
        String path = offersPath(owner);
        assertError(send(request("GET", path, null, null)), 401, "UNAUTHORIZED");
        assertError(send(request("GET", path, "invalid", null)), 401, "UNAUTHORIZED");
        assertError(send(request("GET", path, fixture.customer().token(), null)), 403, "FORBIDDEN");
        assertError(send(request("GET", path, other.token(), null)), 403, "FORBIDDEN");
        assertError(send(acceptRequest(owner, UUID.randomUUID())), 404, "OFFER_NOT_FOUND");

        ping(fixture, owner, 0);
        UUID order = ready(fixture);
        worker.cycle();
        UUID offer = onlyOffer(owner, order);
        assertError(send(acceptRequest(other, offer)), 403, "FORBIDDEN");
        assertError(send(request("POST", path + "/" + offer + "/accept", other.token(), null)), 403, "FORBIDDEN");
        assertError(send(request("POST", path + "/" + offer + "/accept", null, null)), 401, "UNAUTHORIZED");
        assertError(send(request("POST", path + "/" + offer + "/accept", fixture.restaurant().token(), null)), 403, "FORBIDDEN");
        assertThat(offerStatus(offer)).isEqualTo("PENDING");

        JsonNode paths = send(request("GET", "/v3/api-docs", null, null)).body().path("paths");
        assertThat(paths.path("/api/riders/{id}/offers").path("get").path("security").get(0).has("bearerAuth")).isTrue();
        JsonNode accept = paths.path("/api/riders/{id}/offers/{offerId}/accept").path("post");
        assertThat(accept.has("requestBody")).isFalse();
        assertThat(accept.path("responses").has("409")).isTrue();
    }

    @Test
    void expirationHidesOfferReleasesReservationAndRotatesTheRetryRound() {
        Fixture fixture = fixture(2, 1);
        Credential nearest = fixture.riders().getFirst();
        Credential alternate = fixture.riders().getLast();
        ping(fixture, nearest, .0001);
        ping(fixture, alternate, .003);
        UUID order = ready(fixture);
        worker.cycle();
        UUID first = onlyOffer(nearest, order);
        expireDeadline(order, first);
        assertThat(offers(nearest).isEmpty()).isTrue();
        assertThat(occupied(nearest)).isZero();
        assertError(send(acceptRequest(nearest, first)), 409, "OFFER_EXPIRED");
        assertThat(offerStatus(first)).isEqualTo("PENDING");

        worker.cycle();
        UUID second = onlyOffer(alternate, order);
        assertThat(offerStatus(first)).isEqualTo("EXPIRED");
        expireDeadline(order, second);
        worker.cycle();
        assertThat(offerStatus(second)).isEqualTo("EXPIRED");
        assertThat(offers(nearest).isEmpty()).isTrue();
        awaitOffer(nearest, order);
        assertThat(count("dispatch_offers", order)).isEqualTo(3);
    }

    @Test
    void readyWithoutCandidatesRetriesWhenRiderComesOnline() {
        Fixture fixture = fixture(1, 1);
        Credential rider = fixture.riders().getFirst();
        UUID order = ready(fixture);
        worker.cycle();
        assertThat(count("dispatch_jobs", order)).isOne();
        assertThat(count("dispatch_offers", order)).isZero();
        assertStatus(send(request("GET", orderPath(order), fixture.customer().token(), null)), "READY");
        ping(fixture, rider, 0);
        awaitOffer(rider, order);
    }

    @Test
    void configuredOneSecondOfferExpiresWithoutManualClockChanges() {
        Fixture fixture = fixture(1, 1);
        Credential rider = fixture.riders().getFirst();
        ping(fixture, rider, 0);
        UUID order = ready(fixture);
        try (ConfigurableApplicationContext running = startWorker("tomato.dispatch.offer-seconds=1")) {
            await().atMost(Duration.ofSeconds(10)).until(() -> count("dispatch_offers", order) >= 1);
            UUID first = jdbc.queryForObject("""
                    SELECT id FROM tomato.dispatch_offers WHERE order_id = ? ORDER BY created_at LIMIT 1
                    """, UUID.class, order);
            assertThat(jdbc.queryForObject("""
                    SELECT extract(epoch FROM expires_at - created_at) FROM tomato.dispatch_offers WHERE id = ?
                    """, Double.class, first)).isEqualTo(1);
            await().atMost(Duration.ofSeconds(6)).until(() -> offerStatus(first).equals("EXPIRED"));
            assertError(send(acceptRequest(rider, first)), 409, "OFFER_EXPIRED");
        }
    }

    @Test
    void concurrentWorkersAndAcceptsForOneOrderProduceOneAssignment() throws Exception {
        Fixture fixture = fixture(1, 1);
        Credential rider = fixture.riders().getFirst();
        ping(fixture, rider, 0);
        UUID order = ready(fixture);
        CompletableFuture<Void> first;
        CompletableFuture<Void> second;
        try (Connection gate = dataSource.getConnection()) {
            lockRow(gate, "orders", order);
            first = CompletableFuture.runAsync(() -> worker.process(order));
            second = CompletableFuture.runAsync(() -> worker.process(order));
            waitForLocks("%join tomato.actors restaurant%for no key update%", 2);
            gate.commit();
        }
        CompletableFuture.allOf(first, second).join();
        UUID offer = onlyOffer(rider, order);
        CompletableFuture<Reply> accept;
        CompletableFuture<Reply> replay;
        try (Connection gate = dataSource.getConnection()) {
            lockRow(gate, "orders", order);
            accept = sendAsync(acceptRequest(rider, offer));
            replay = sendAsync(acceptRequest(rider, offer));
            waitForLocks("%join tomato.actors restaurant%for no key update%", 2);
            gate.commit();
        }
        assertThat(accept.join().status()).isEqualTo(200);
        assertThat(replay.join().body()).isEqualTo(accept.join().body());
        assertThat(count("dispatch_offers", order)).isOne();
        assertThat(offerStatus(offer)).isEqualTo("ACCEPTED");
        assertThat(occupied(rider)).isOne();
    }

    @Test
    void concurrentOrdersCannotReserveOrAcceptBeyondCapacityOne() throws Exception {
        capacityRace(1);
    }

    @Test
    void concurrentOrdersCompeteForTheFinalCapacityTwoSlot() throws Exception {
        capacityRace(2);
    }

    private void capacityRace(int capacity) throws Exception {
        Fixture fixture = fixture(1, capacity);
        Credential rider = fixture.riders().getFirst();
        ping(fixture, rider, 0);
        if (capacity == 2) {
            UUID existing = ready(fixture);
            worker.cycle();
            assertThat(send(acceptRequest(rider, onlyOffer(rider, existing))).status()).isEqualTo(200);
        }
        UUID a = ready(fixture);
        UUID b = ready(fixture);
        CompletableFuture<Void> first;
        CompletableFuture<Void> second;
        try (Connection gate = dataSource.getConnection()) {
            lockRow(gate, "actors", rider.id());
            first = CompletableFuture.runAsync(() -> worker.process(a));
            second = CompletableFuture.runAsync(() -> worker.process(b));
            waitForLocks("%select capacity from tomato.actors%for no key update%", 2);
            gate.commit();
        }
        CompletableFuture.allOf(first, second).join();
        assertThat(offers(rider).size()).isEqualTo(1);
        assertThat(count("dispatch_offers", a) + count("dispatch_offers", b)).isOne();
        assertThat(occupied(rider)).isEqualTo(capacity);
        UUID offer = UUID.fromString(offers(rider).get(0).path("offer_id").asString());
        assertThat(send(acceptRequest(rider, offer)).status()).isEqualTo(200);
        assertThat(occupied(rider)).isEqualTo(capacity);
        assertThat(count("dispatch_jobs", a) + count("dispatch_jobs", b)).isOne();
    }

    @Test
    void acceptanceWaitingOnTheOrderCannotBeatTheActualDeadline() throws Exception {
        Fixture fixture = fixture(1, 1);
        Credential rider = fixture.riders().getFirst();
        ping(fixture, rider, 0);
        UUID order = ready(fixture);
        worker.cycle();
        UUID offer = onlyOffer(rider, order);
        CompletableFuture<Reply> acceptance;
        CompletableFuture<Void> expiry;
        try (Connection gate = dataSource.getConnection()) {
            lockRow(gate, "orders", order);
            acceptance = sendAsync(acceptRequest(rider, offer));
            expiry = CompletableFuture.runAsync(() -> worker.process(order));
            waitForLocks("%join tomato.actors restaurant%for no key update%", 2);
            try (var change = gate.prepareStatement("""
                    UPDATE tomato.dispatch_offers SET created_at = clock_timestamp() - interval '31 seconds',
                        expires_at = clock_timestamp() - interval '1 millisecond' WHERE id = ?
                    """)) {
                change.setObject(1, offer);
                change.executeUpdate();
            }
            try (var change = gate.prepareStatement("UPDATE tomato.dispatch_jobs SET due_at = clock_timestamp() WHERE order_id = ?")) {
                change.setObject(1, order);
                change.executeUpdate();
            }
            gate.commit();
        }
        assertError(acceptance.join(), 409, "OFFER_EXPIRED");
        expiry.join();
        assertThat(offerStatus(offer)).isEqualTo("EXPIRED");
        assertThat(occupied(rider)).isZero();
        assertThat(count("dispatch_jobs", order)).isOne();
    }

    @Test
    void deliveryRacingWithDispatchReleasesTheSlotOnlyOnce() throws Exception {
        Fixture fixture = fixture(1, 1);
        Credential rider = fixture.riders().getFirst();
        ping(fixture, rider, 0);
        UUID occupied = ready(fixture);
        worker.cycle();
        assertThat(send(acceptRequest(rider, onlyOffer(rider, occupied))).status()).isEqualTo(200);
        assertStatus(update(occupied, rider, "PICKED_UP"), "PICKED_UP");

        UUID waiting = ready(fixture);
        CompletableFuture<Reply> delivery;
        try (Connection gate = dataSource.getConnection()) {
            lockRow(gate, "orders", occupied);
            delivery = sendAsync(request("POST", orderPath(occupied) + "/status", rider.token(),
                    "{\"status\":\"DELIVERED\"}"));
            waitForLocks("%tomato.orders%for%", 1);
            CompletableFuture.runAsync(() -> worker.process(waiting)).join();
            assertThat(count("dispatch_offers", waiting)).isZero();
            gate.commit();
        }
        assertStatus(delivery.join(), "DELIVERED");
        awaitOffer(rider, waiting);
        assertStatus(update(occupied, rider, "DELIVERED"), "DELIVERED");
        assertThat(occupied(rider)).isOne();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM tomato.dispatch_offers WHERE order_id = ? AND status = 'COMPLETED'
                """, Long.class, occupied)).isOne();
    }

    @Test
    void redisPublicationFailureLeavesCommittedWorkRecoverable() {
        Fixture fixture = fixture(1, 1);
        Credential rider = fixture.riders().getFirst();
        ping(fixture, rider, 0);
        UUID order = paidAndAccepted(fixture);
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            assertStatus(update(order, fixture.restaurant(), "READY"), "READY");
            assertThat(count("dispatch_jobs", order)).isOne();
            assertThatThrownBy(worker::cycle).isInstanceOf(DataAccessException.class);
            assertThat(count("dispatch_offers", order)).isZero();
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        awaitOffer(rider, order);
    }

    @Test
    void restartRecoversAPoppedSignalAndKeepsAlreadyIssuedOffers() {
        Fixture fixture = fixture(2, 1);
        Credential first = fixture.riders().getFirst();
        Credential second = fixture.riders().getLast();
        ping(fixture, first, 0);
        ping(fixture, second, .003);
        UUID withOffer = ready(fixture);
        worker.cycle();
        UUID pending = onlyOffer(first, withOffer);
        UUID stranded = ready(fixture);
        redis.opsForZSet().add(DispatchWorker.QUEUE_KEY, stranded.toString(), 0);
        assertThat(redis.opsForZSet().popMin(DispatchWorker.QUEUE_KEY).getValue()).isEqualTo(stranded.toString());

        try (ConfigurableApplicationContext restarted = startWorker()) {
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> onlyOffer(second, stranded));
            assertThat(onlyOffer(first, withOffer)).isEqualTo(pending);
            assertThat(count("dispatch_jobs", stranded)).isOne();
            // The offer remains acceptable if heartbeat is lost after issue.
            redis.opsForZSet().remove(HEARTBEAT_KEY, first.id().toString());
            assertThat(send(acceptRequest(first, pending)).status()).isEqualTo(200);
            assertThat(count("dispatch_jobs", withOffer)).isZero();
        }
    }

    @Test
    void failedReadyAndOfferTransactionsLeaveNoOrphanedWorkOrCapacity() {
        Fixture fixture = fixture(1, 1);
        Credential rider = fixture.riders().getFirst();
        ping(fixture, rider, 0);
        UUID order = paidAndAccepted(fixture);
        jdbc.execute("""
                CREATE FUNCTION tomato.fail_dispatch_fixture() RETURNS trigger LANGUAGE plpgsql AS $test$
                BEGIN
                    RAISE EXCEPTION 'Simulated commit failure';
                END;
                $test$
                """);
        try {
            installFailure("dispatch_jobs");
            try {
                assertError(update(order, fixture.restaurant(), "READY"), 500, "INTERNAL_ERROR");
                assertThat(count("dispatch_jobs", order)).isZero();
                assertStatus(send(request("GET", orderPath(order), fixture.customer().token(), null)), "ACCEPTED");
                worker.process(order);
                assertThat(count("dispatch_offers", order)).isZero();
            } finally {
                removeFailure("dispatch_jobs");
            }

            assertStatus(update(order, fixture.restaurant(), "READY"), "READY");
            installFailure("dispatch_offers");
            try {
                worker.cycle();
                assertThat(count("dispatch_offers", order)).isZero();
                assertThat(occupied(rider)).isZero();
                assertThat(count("dispatch_jobs", order)).isOne();
            } finally {
                removeFailure("dispatch_offers");
            }
            awaitOffer(rider, order);
        } finally {
            jdbc.execute("DROP FUNCTION tomato.fail_dispatch_fixture()");
        }
    }

    @Test
    void v4UpgradePreservesActorsOrdersAndPaymentsAndRegistersExistingReadyWork() {
        assertThat(jdbc.queryForList("""
                SELECT version FROM tomato.flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank
                """, String.class)).containsExactly("1", "2", "3", "4", "5");

        jdbc.execute("CREATE DATABASE phase6_upgrade");
        String url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/phase6_upgrade");
        Flyway baseline = Flyway.configure().dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .defaultSchema("tomato").target("4").load();
        assertThat(baseline.migrate().migrationsExecuted).isEqualTo(4);
        JdbcTemplate old = new JdbcTemplate(new DriverManagerDataSource(
                url, POSTGRES.getUsername(), POSTGRES.getPassword()));
        UUID customer = UUID.randomUUID();
        UUID restaurant = UUID.randomUUID();
        UUID order = UUID.randomUUID();
        old.update("INSERT INTO tomato.actors (id, role) VALUES (?, 'CUSTOMER')", customer);
        old.update("INSERT INTO tomato.actors (id, role, latitude, longitude) VALUES (?, 'RESTAURANT', 28, 77)", restaurant);
        old.update("""
                INSERT INTO tomato.orders (id, customer_id, restaurant_id, total, delivery_lat, delivery_lng, status, idempotency_key)
                VALUES (?, ?, ?, 35.00, 28, 77, 'READY', 'legacy')
                """, order, customer, restaurant);
        old.update("INSERT INTO tomato.verified_payments (order_id, event_id, amount) VALUES (?, 'evt_legacy', 35.00)", order);
        assertThat(Flyway.configure().dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .defaultSchema("tomato").load().migrate().migrationsExecuted).isOne();
        assertThat(old.queryForObject("SELECT status FROM tomato.orders WHERE id = ?", String.class, order)).isEqualTo("READY");
        assertThat(old.queryForObject("SELECT count(*) FROM tomato.actors", Long.class)).isEqualTo(2L);
        assertThat(old.queryForObject("SELECT event_id FROM tomato.verified_payments WHERE order_id = ?", String.class, order))
                .isEqualTo("evt_legacy");
        assertThat(old.queryForObject("SELECT count(*) FROM tomato.dispatch_jobs WHERE order_id = ?", Long.class, order)).isOne();
        assertThat(old.queryForObject("SELECT count(*) FROM tomato.dispatch_offers", Long.class)).isZero();
    }

    @Test
    void boundedDispatchLoadWith100RidersAnd200PaidOrders() {
        Fixture fixture = fixture(100, 2);
        Map<UUID, Credential> riders = fixture.riders().stream().collect(Collectors.toMap(Credential::id, rider -> rider));
        AtomicInteger errors = new AtomicInteger();
        AtomicInteger pingCount = new AtomicInteger();
        AtomicInteger submitted = new AtomicInteger();
        AtomicInteger ready = new AtomicInteger();
        AtomicInteger peakViolations = new AtomicInteger();
        double retriesBefore = meters.counter("tomato.dispatch.retries").count();
        pingWave(fixture, pingCount, errors);

        try (var background = Executors.newScheduledThreadPool(3);
             var submissions = Executors.newFixedThreadPool(12)) {
            var pings = background.scheduleWithFixedDelay(() -> capture(errors,
                    () -> pingWave(fixture, pingCount, errors)), 5, 5, TimeUnit.SECONDS);
            var dispatches = background.scheduleWithFixedDelay(() -> capture(errors, worker::cycle),
                    0, 100, TimeUnit.MILLISECONDS);
            var accepts = background.scheduleWithFixedDelay(() -> capture(errors, () -> {
                List<CompletableFuture<Reply>> requests = jdbc.query("""
                        SELECT id, rider_id FROM tomato.dispatch_offers
                        WHERE status = 'PENDING' AND expires_at > statement_timestamp() LIMIT 40
                        """, (row, index) -> sendAsync(acceptRequest(riders.get(row.getObject("rider_id", UUID.class)),
                                row.getObject("id", UUID.class))));
                for (var response : requests) {
                    assertThat(response.join().status()).isEqualTo(200);
                }
                peakViolations.accumulateAndGet(capacityViolations(), Math::max);
            }), 0, 100, TimeUnit.MILLISECONDS);
            try {
                var tasks = IntStream.range(0, 200).mapToObj(index -> CompletableFuture.runAsync(() ->
                        capture(errors, () -> {
                            UUID order = create(fixture);
                            submitted.incrementAndGet();
                            pay(order);
                            assertStatus(update(order, fixture.restaurant(), "ACCEPTED"), "ACCEPTED");
                            assertStatus(update(order, fixture.restaurant(), "READY"), "READY");
                            ready.incrementAndGet();
                        }), submissions)).toArray(CompletableFuture<?>[]::new);
                CompletableFuture.allOf(tasks).orTimeout(75, TimeUnit.SECONDS).join();
                await().atMost(Duration.ofSeconds(60)).until(() -> acceptedCount() == ready.get());
            } finally {
                accepts.cancel(false);
                dispatches.cancel(false);
                pings.cancel(false);
            }
        }

        int accepted = acceptedCount();
        int created = scalar("SELECT count(*) FROM tomato.dispatch_offers");
        int outstanding = scalar("SELECT count(*) FROM tomato.dispatch_jobs");
        int duplicates = scalar("""
                SELECT count(*) FROM (SELECT order_id FROM tomato.dispatch_offers
                WHERE status IN ('ACCEPTED', 'COMPLETED') GROUP BY order_id HAVING count(*) > 1) conflicts
                """);
        int violations = Math.max(peakViolations.get(), capacityViolations());
        Map<String, Object> latency = jdbc.queryForMap("""
                SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY millis) AS median,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY millis) AS p95
                FROM (
                    SELECT extract(epoch FROM (min(f.created_at) - o.updated_at)) * 1000 AS millis
                    FROM tomato.orders o JOIN tomato.dispatch_offers f ON f.order_id = o.id
                    GROUP BY o.id
                ) durations
                """);
        System.out.printf(Locale.ROOT, """
                DISPATCH_LOAD submitted=%d ready=%d offers_created=%d offers_accepted=%d assigned=%d duplicate_assignments=%d capacity_violations=%d median_ms=%.2f p95_ms=%.2f errors=%d retries=%.0f outstanding=%d rider_pings=%d%n\
                """, submitted.get(), ready.get(), created, accepted, accepted, duplicates, violations,
                ((Number) latency.get("median")).doubleValue(), ((Number) latency.get("p95")).doubleValue(),
                errors.get(), meters.counter("tomato.dispatch.retries").count() - retriesBefore, outstanding, pingCount.get());
        assertThat(List.of(submitted.get(), ready.get(), accepted)).containsOnly(200);
        assertThat(List.of(errors.get(), duplicates, violations, outstanding)).containsOnly(0);
    }

    private int capacityViolations() {
        return scalar("""
                SELECT count(*) FROM (
                    SELECT a.id FROM tomato.actors a JOIN tomato.dispatch_offers f ON a.id = f.rider_id
                    WHERE f.status = 'ACCEPTED' OR (f.status = 'PENDING' AND f.expires_at > statement_timestamp())
                    GROUP BY a.id HAVING count(*) > a.capacity
                ) violations
                """);
    }

    private int acceptedCount() {
        return scalar("SELECT count(*) FROM tomato.dispatch_offers WHERE status = 'ACCEPTED'");
    }

    private void pingWave(Fixture fixture, AtomicInteger pings, AtomicInteger errors) {
        var pending = IntStream.range(0, fixture.riders().size()).mapToObj(index ->
                sendAsync(locationRequest(fixture, fixture.riders().get(index), .00002 * index))).toList();
        for (var response : pending) {
            capture(errors, () -> {
                assertThat(response.join().status()).isEqualTo(204);
                pings.incrementAndGet();
            });
        }
    }

    private static void capture(AtomicInteger errors, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException | AssertionError ex) {
            if (errors.getAndIncrement() == 0) {
                System.out.println("DISPATCH_LOAD first_error=" + ex.getMessage());
            }
        }
    }

    private ConfigurableApplicationContext startWorker(String... overrides) {
        return new SpringApplicationBuilder(TomatoLiveApplication.class)
                .initializers(context -> TestPropertyValues.of(
                        "server.port=0",
                        "spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "spring.datasource.username=" + POSTGRES.getUsername(),
                        "spring.datasource.password=" + POSTGRES.getPassword(),
                        "spring.data.redis.host=" + REDIS.getHost(),
                        "spring.data.redis.port=" + REDIS.getMappedPort(6379),
                        "tomato.auth.jwt-secret-base64=" + JWT_KEY,
                        "tomato.dispatch.worker-enabled=true").and(overrides).applyTo(context))
                .run();
    }

    private void installFailure(String table) {
        jdbc.execute("CREATE CONSTRAINT TRIGGER fail_dispatch AFTER INSERT ON tomato." + table
                + " DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION tomato.fail_dispatch_fixture()");
    }

    private void removeFailure(String table) {
        jdbc.execute("DROP TRIGGER fail_dispatch ON tomato." + table);
    }

    private void lockRow(Connection connection, String table, UUID id) throws Exception {
        connection.setAutoCommit(false);
        try (var statement = connection.prepareStatement("SELECT id FROM tomato." + table + " WHERE id = ? FOR UPDATE")) {
            statement.setObject(1, id);
            statement.executeQuery().close();
        }
    }

    private void waitForLocks(String sql, int count) {
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock' AND query ILIKE ?
                """, Integer.class, sql)).isEqualTo(count));
    }

    private void expireDeadline(UUID order, UUID offer) {
        jdbc.update("""
                UPDATE tomato.dispatch_offers SET created_at = clock_timestamp() - interval '31 seconds',
                    expires_at = clock_timestamp() - interval '1 millisecond' WHERE id = ?
                """, offer);
        jdbc.update("UPDATE tomato.dispatch_jobs SET due_at = clock_timestamp() WHERE order_id = ?", order);
    }

    private void awaitOffer(Credential rider, UUID order) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            worker.cycle();
            onlyOffer(rider, order);
        });
    }

    private int scalar(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private long count(String table, UUID order) {
        return jdbc.queryForObject("SELECT count(*) FROM tomato." + table + " WHERE order_id = ?", Long.class, order);
    }

    private long occupied(Credential rider) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM tomato.dispatch_offers WHERE rider_id = ? AND
                (status = 'ACCEPTED' OR (status = 'PENDING' AND expires_at > clock_timestamp()))
                """, Long.class, rider.id());
    }

    private String offerStatus(UUID offer) {
        return jdbc.queryForObject("SELECT status FROM tomato.dispatch_offers WHERE id = ?", String.class, offer);
    }

    private UUID onlyOffer(Credential rider, UUID order) {
        JsonNode group = offers(rider);
        assertThat(group.size()).isEqualTo(1);
        JsonNode offer = group.get(0);
        assertThat(offer.size()).isEqualTo(2);
        assertThat(offer.path("order_id").asString()).isEqualTo(order.toString());
        return UUID.fromString(offer.path("offer_id").asString());
    }

    private JsonNode offers(Credential rider) {
        Reply reply = send(request("GET", offersPath(rider), rider.token(), null));
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().size()).isEqualTo(1);
        JsonNode group = reply.body().path("offers");
        assertThat(group.isArray()).isTrue();
        return group;
    }

    private Fixture fixture(int riderCount, int capacity) {
        Reply response = send(request("POST", "/api/eval/actors", null, """
                {"riders":%d,"restaurants":1,"customers":1,"near":{"lat":28,"lng":77},"rider_capacity":%d}
                """.formatted(riderCount, capacity)));
        assertThat(response.status()).isEqualTo(200);
        JsonNode all = response.body().path("riders");
        assertThat(all.size()).isEqualTo(riderCount);
        var riders = IntStream.range(0, all.size()).mapToObj(index -> credential(all.get(index))).toList();
        Credential restaurant = credential(response.body().path("restaurants").get(0));
        Credential customer = credential(response.body().path("customers").get(0));
        var point = jdbc.queryForMap("SELECT latitude, longitude FROM tomato.actors WHERE id = ?", restaurant.id());
        return new Fixture(customer, restaurant, riders, (Double) point.get("latitude"), (Double) point.get("longitude"));
    }

    private static Credential credential(JsonNode actor) {
        return new Credential(UUID.fromString(actor.path("id").asString()), actor.path("token").asString());
    }

    private void ping(Fixture fixture, Credential rider, double offset) {
        assertThat(send(locationRequest(fixture, rider, offset)).status()).isEqualTo(204);
    }

    private HttpRequest locationRequest(Fixture fixture, Credential rider, double offset) {
        return request("POST", "/api/riders/" + rider.id() + "/location", rider.token(),
                "{\"lat\":" + (fixture.lat() + offset) + ",\"lng\":" + fixture.lng() + "}");
    }

    private UUID ready(Fixture fixture) {
        UUID order = paidAndAccepted(fixture);
        assertStatus(update(order, fixture.restaurant(), "READY"), "READY");
        return order;
    }

    private UUID paidAndAccepted(Fixture fixture) {
        UUID order = create(fixture);
        pay(order);
        assertStatus(update(order, fixture.restaurant(), "ACCEPTED"), "ACCEPTED");
        return order;
    }

    private UUID create(Fixture fixture) {
        HttpRequest request = builder("POST", "/api/orders", fixture.customer().token(), """
                {"restaurant_id":"%s","total":249.50,"delivery_lat":31.0,"delivery_lng":80.0}
                """.formatted(fixture.restaurant().id())).header("Idempotency-Key", UUID.randomUUID().toString()).build();
        Reply reply = send(request);
        assertThat(reply.status()).isEqualTo(201);
        return UUID.fromString(reply.body().path("id").asString());
    }

    private void pay(UUID order) {
        String event = TestWebhook.event("evt_" + order, order, "249.50");
        Reply reply = send(builder("POST", TestWebhook.PATH, null, event)
                .header("X-Signature", TestWebhook.sign(event)).build());
        assertThat(reply.status()).isEqualTo(200);
    }

    private Reply update(UUID order, Credential actor, String status) {
        return send(request("POST", orderPath(order) + "/status", actor.token(), "{\"status\":\"" + status + "\"}"));
    }

    private HttpRequest acceptRequest(Credential rider, UUID offer) {
        return request("POST", offersPath(rider) + "/" + offer + "/accept", rider.token(), null);
    }

    private static String offersPath(Credential rider) {
        return "/api/riders/" + rider.id() + "/offers";
    }

    private static String orderPath(UUID order) {
        return "/api/orders/" + order;
    }

    private static void assertStatus(Reply reply, String status) {
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("status").asString()).isEqualTo(status);
    }

    private static void assertError(Reply reply, int status, String code) {
        assertThat(reply.status()).isEqualTo(status);
        assertThat(reply.body().path("code").asString()).isEqualTo(code);
    }

    private HttpRequest request(String method, String path, String token, String body) {
        return builder(method, path, token, body).build();
    }

    private HttpRequest.Builder builder(String method, String path, String token, String body) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
    }

    private Reply send(HttpRequest request) {
        return sendAsync(request).join();
    }

    private CompletableFuture<Reply> sendAsync(HttpRequest request) {
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> new Reply(response.statusCode(),
                        response.body().isEmpty() ? null : json.readTree(response.body())));
    }

    private static String signingKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private record Fixture(Credential customer, Credential restaurant, List<Credential> riders, double lat, double lng) {
    }

    private record Credential(UUID id, String token) {
    }

    private record Reply(int status, JsonNode body) {
    }
}
