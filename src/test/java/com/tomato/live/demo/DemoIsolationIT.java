package com.tomato.live.demo;

import com.tomato.live.testing.LocalContainers;
import com.tomato.live.testing.TestWebhook;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@Testcontainers
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "tomato.eval.enabled=true", "tomato.demo.enabled=true", "tomato.demo.admission-enabled=true",
        "tomato.demo.max-active-sessions=3", "tomato.dispatch.poll-millis=100", "tomato.dispatch.retry-millis=200",
        "tomato.dispatch.offer-seconds=3", "spring.data.redis.timeout=1s", "tomato.support.ai.enabled=false",
        "spring.datasource.hikari.maximum-pool-size=2"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DemoIsolationIT {
    private static final String INVITATION = DemoHttp.key();
    private static final String LEGACY_KEY = DemoHttp.key();
    private static final String DEMO_KEY = DemoHttp.key();
    private static final String DEMO_PAYMENT_KEY = DemoHttp.key();

    @Container
    static final PostgreSQLContainer POSTGRES = LocalContainers.postgres();
    @Container
    static final GenericContainer<?> REDIS = LocalContainers.redis();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("tomato.auth.jwt-secret-base64", () -> LEGACY_KEY);
        registry.add("tomato.payment.webhook-secret", () -> TestWebhook.SECRET);
        registry.add("tomato.demo.jwt-secret-base64", () -> DEMO_KEY);
        registry.add("tomato.demo.admission-code", () -> INVITATION);
        registry.add("tomato.demo.payment-secret", () -> DEMO_PAYMENT_KEY);
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired MeterRegistry meters;
    @Autowired StringRedisTemplate redis;
    DemoHttp api;

    @BeforeEach
    void retireFixtures() {
        api = new DemoHttp(port);
        // Tests share disposable stores. Prior records remain for isolation checks.
        jdbc.update("""
                UPDATE tomato_demo.demo_sessions SET created_at = clock_timestamp() - interval '10 seconds',
                    expires_at = clock_timestamp() - interval '1 second'
                """);
    }

    @Test
    void separatesMigrationsAndRejectsForeignCredentialsOrdersActorsAndOffers() {
        assertThat(jdbc.queryForList("SELECT version FROM tomato.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank",
                String.class)).containsExactly("1", "2", "3", "4", "5");
        assertThat(jdbc.queryForList("SELECT version FROM tomato_demo.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank",
                String.class)).containsExactly("1", "2", "3");
        var first = api.demo(INVITATION);
        var second = api.demo(INVITATION);
        api.get("/api/demo/simulations", first.admin()).expect(404);
        var legacy = api.legacy();
        var a = first.members();
        var b = second.members();
        UUID orderA = api.place(a);
        UUID orderB = api.place(b);
        UUID old = api.place(legacy);
        api.get("/api/orders/" + orderA, a.customer().token()).expect(401);
        api.get("/api/demo/orders/" + old, legacy.customer().token()).expect(401);
        api.get("/api/demo/orders/" + orderA, b.customer().token()).expect(404);
        api.order(a, b.restaurant().id(), "foreign-demo").expect(400);
        api.order(a, legacy.restaurant().id(), "foreign-legacy").expect(400);
        api.order(legacy, a.restaurant().id(), "foreign-demo").expect(400);
        api.pay(second, orderA).expect(404);
        api.post("/api/demo/orders/" + orderA + "/payments/simulate", a.customer().token(), null).expect(403);
        api.externalPayment(orderA).expect(404);
        api.get("/api/orders/" + old, legacy.customer().token()).expect(200);
        assertThatThrownBy(() -> jdbc.update("UPDATE tomato_demo.orders SET restaurant_id = ? WHERE id = ?",
                b.restaurant().id(), orderA)).isInstanceOf(DataIntegrityViolationException.class);

        api.ping(legacy);
        api.ping(a);
        api.ping(b);
        assertThat(redis.hasKey("tomato:rider:{locations}:geo")).isTrue();
        UUID scope = jdbc.queryForObject("SELECT scope_id FROM tomato_demo.orders WHERE id = ?", UUID.class, orderA);
        assertThat(redis.hasKey(ExecutionScope.demo(scope).redisPrefix() + "last:" + a.rider().id())).isTrue();
        ready(first, orderA);
        ready(second, orderB);
        UUID offerA = api.awaitOffer(a, orderA);
        UUID offerB = api.awaitOffer(b, orderB);
        assertThat(api.offers(a).size()).isEqualTo(1);
        assertThat(api.offers(b).size()).isEqualTo(1);
        assertThat(api.offers(legacy).isEmpty()).isTrue();
        api.accept(b, offerA).expect(404);
        var acceptOne = CompletableFuture.supplyAsync(() -> api.accept(a, offerA));
        var acceptTwo = CompletableFuture.supplyAsync(() -> api.accept(a, offerA));
        acceptOne.join().expect(200);
        acceptTwo.join().expect(200);
        api.accept(b, offerB).expect(200);
        assertThat(count("SELECT count(*) FROM tomato_demo.dispatch_offers WHERE order_id = ? AND accepted_at IS NOT NULL",
                orderA)).isEqualTo(1);

        UUID overCapacity = api.place(a);
        ready(first, overCapacity);
        await().atMost(Duration.ofSeconds(6)).untilAsserted(() -> assertThat(count("""
                SELECT count(*) FROM tomato_demo.dispatch_jobs WHERE order_id = ? AND due_at > ready_at
                """, overCapacity)).isEqualTo(1));
        assertThat(count("SELECT count(*) FROM tomato_demo.dispatch_offers WHERE order_id = ?", overCapacity)).isZero();
        assertThat(api.offers(a).isEmpty()).isTrue();
    }

    @Test
    void paymentReplayAndTransactionFailuresLeaveNoPartialWrites() throws Exception {
        var session = api.demo(INVITATION);
        var members = session.members();
        String key = UUID.randomUUID().toString();
        UUID order = api.order(members, members.restaurant().id(), key).expect(201).id();
        assertThat(api.order(members, members.restaurant().id(), key).expect(200).id()).isEqualTo(order);
        assertThat(api.status(members, order, "ACCEPTED").expect(409).json().path("code").asString())
                .isEqualTo("ORDER_PAYMENT_REQUIRED");

        jdbc.execute("ALTER TABLE tomato_demo.verified_payments ADD CONSTRAINT reject_test_payment CHECK (false) NOT VALID");
        try {
            api.pay(session, order).expect(500);
            assertThat(count("SELECT count(*) FROM tomato_demo.verified_payments WHERE order_id = ?", order)).isZero();
        } finally {
            jdbc.execute("ALTER TABLE tomato_demo.verified_payments DROP CONSTRAINT reject_test_payment");
        }
        var replayOne = CompletableFuture.supplyAsync(() -> api.pay(session, order));
        var replayTwo = CompletableFuture.supplyAsync(() -> api.pay(session, order));
        replayOne.get(8, TimeUnit.SECONDS).expect(200);
        replayTwo.get(8, TimeUnit.SECONDS).expect(200);
        assertThat(jdbc.queryForObject("SELECT amount FROM tomato_demo.verified_payments WHERE order_id = ?",
                java.math.BigDecimal.class, order)).isEqualByComparingTo("249.50");
        api.status(members, order, "ACCEPTED").expect(200);

        jdbc.execute("ALTER TABLE tomato_demo.dispatch_jobs ADD CONSTRAINT reject_test_ready CHECK (false) NOT VALID");
        try {
            api.status(members, order, "READY").expect(500);
            assertThat(jdbc.queryForObject("SELECT status FROM tomato_demo.orders WHERE id = ?", String.class, order))
                    .isEqualTo("ACCEPTED");
            assertThat(count("SELECT count(*) FROM tomato_demo.dispatch_jobs WHERE order_id = ?", order)).isZero();
        } finally {
            jdbc.execute("ALTER TABLE tomato_demo.dispatch_jobs DROP CONSTRAINT reject_test_ready");
        }

        // READY can insert its job. Reserve must roll back the offer when rescheduling fails.
        jdbc.execute("""
                ALTER TABLE tomato_demo.dispatch_jobs ADD CONSTRAINT reject_test_reservation
                    CHECK (due_at <= ready_at + interval '2 seconds') NOT VALID
                """);
        try {
            double before = meters.counter("tomato.dispatch.failures").count();
            api.ping(members);
            api.status(members, order, "READY").expect(200);
            await().atMost(Duration.ofSeconds(6)).until(() -> meters.counter("tomato.dispatch.failures").count() > before);
            assertThat(count("SELECT count(*) FROM tomato_demo.dispatch_offers WHERE order_id = ?", order)).isZero();
            assertThat(count("SELECT count(*) FROM tomato_demo.dispatch_jobs WHERE order_id = ?", order)).isEqualTo(1);
        } finally {
            jdbc.execute("ALTER TABLE tomato_demo.dispatch_jobs DROP CONSTRAINT reject_test_reservation");
        }
        api.accept(members, api.awaitOffer(members, order)).expect(200);
    }

    @Test
    void retryRecoversFromRedisInterruptionAndExpiredOffer() {
        var session = api.demo(INVITATION);
        var members = session.members();
        UUID order = api.place(members);
        api.pay(session, order).expect(200);
        api.status(members, order, "ACCEPTED").expect(200);
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            double before = meters.counter("tomato.dispatch.failures").count();
            api.status(members, order, "READY").expect(200);
            await().atMost(Duration.ofSeconds(6)).until(() -> meters.counter("tomato.dispatch.failures").count() > before);
            assertThat(count("SELECT count(*) FROM tomato_demo.dispatch_jobs WHERE order_id = ?", order)).isEqualTo(1);
            assertThat(count("SELECT count(*) FROM tomato_demo.dispatch_offers WHERE order_id = ?", order)).isZero();
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        api.ping(members);
        UUID expired = api.awaitOffer(members, order);
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(jdbc.queryForObject(
                "SELECT status FROM tomato_demo.dispatch_offers WHERE id = ?", String.class, expired)).isEqualTo("EXPIRED"));
        api.accept(members, expired).expect(409);
        UUID replacement = api.awaitOffer(members, order);
        assertThat(replacement).isNotEqualTo(expired);
        api.accept(members, replacement).expect(200);
    }

    @Test
    void administratorListingAndCustomerEvidenceStayInTheirScope() {
        var first = api.demo(INVITATION);
        var second = api.demo(INVITATION);
        var legacy = api.legacy();
        UUID order = api.place(first.members());
        UUID other = api.place(second.members());
        String listing = "/api/demo/admin/orders";
        assertThat(api.get(listing, first.admin()).expect(200).json().get(0).path("id").asString()).isEqualTo(order.toString());
        assertThat(api.get(listing, first.admin()).expect(200).json().size()).isEqualTo(1);
        assertThat(api.get(listing, second.admin()).expect(200).json().get(0).path("id").asString()).isEqualTo(other.toString());
        api.get(listing, first.members().customer().token()).expect(403);
        api.get(listing, legacy.customer().token()).expect(401);
        api.pay(first, order).expect(200);
        assertThat(api.get(listing, first.admin()).expect(200).json().get(0).path("payment_verified").asBoolean()).isTrue();
        assertThat(api.get(listing, second.admin()).expect(200).json().get(0).path("payment_verified").asBoolean()).isFalse();
        String track = "/api/demo/orders/" + order + "/track";
        api.get(track, second.members().customer().token()).expect(404);
        api.get(track, legacy.customer().token()).expect(401);
        api.get("/api/orders/" + order + "/track", first.members().customer().token()).expect(401);
        String ask = """
                {"order_id":"%s","question":"Where is my order?"}
                """.formatted(order);
        var support = api.post("/api/demo/support/ask", first.members().customer().token(), ask).expect(200).json();
        assertThat(support.path("response_mode").asString()).isEqualTo("FALLBACK");
        assertThat(support.path("payment_verified").asBoolean()).isTrue();
        assertThat(support.path("order_id").asString()).isEqualTo(order.toString());
        api.post("/api/demo/support/ask", second.members().customer().token(), ask).expect(404);
        api.post("/api/demo/support/ask", legacy.customer().token(), ask).expect(401);
        api.post("/api/support/ask", first.members().customer().token(), ask).expect(401);
    }

    @Test
    void enforcesInvitationAdmissionProvisioningOrderQuotasAndExpiry() {
        api.post("/api/demo/sessions", null, null).expect(403);
        var first = api.demo(INVITATION);
        api.demo(INVITATION);
        api.demo(INVITATION);
        api.post("/api/demo/sessions", null, null, "X-Demo-Invitation", INVITATION).expect(429);
        api.post("/api/demo/actors", first.admin(), DemoHttp.ACTORS).expect(409);
        var members = first.members();
        for (int index = 0; index < 32; index++) {
            api.order(members, members.restaurant().id(), "quota-" + index).expect(201);
        }
        api.order(members, members.restaurant().id(), "another-order").expect(429);
        UUID existing = api.order(members, members.restaurant().id(), "quota-0").expect(200).id();
        jdbc.update("""
                UPDATE tomato_demo.demo_sessions SET created_at = clock_timestamp() - interval '10 seconds',
                    expires_at = clock_timestamp() - interval '1 second' WHERE id = ?
                """, first.id());
        api.pay(first, existing).expect(401);
        api.get("/api/demo/orders/" + existing, members.customer().token()).expect(401);
        api.post("/api/demo/sessions", null, null, "X-Demo-Invitation", INVITATION).expect(201);
    }

    private void ready(DemoHttp.Session session, UUID order) {
        api.pay(session, order).expect(200);
        api.status(session.members(), order, "ACCEPTED").expect(200);
        api.status(session.members(), order, "READY").expect(200);
    }

    private int count(String sql, UUID id) {
        return jdbc.queryForObject(sql, Integer.class, id);
    }
}
