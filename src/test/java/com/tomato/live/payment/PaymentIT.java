package com.tomato.live.payment;

import com.tomato.live.TomatoLiveApplication;
import com.tomato.live.testing.LocalContainers;
import com.tomato.live.testing.TestWebhook;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@Testcontainers
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = "tomato.eval.enabled=true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PaymentIT {

    private static final String JWT_KEY = java.util.Base64.getEncoder().encodeToString(
            UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8));
    private static final UUID LEGACY_CUSTOMER = UUID.randomUUID();
    private static final UUID LEGACY_ACCEPTED = UUID.randomUUID();
    private static final UUID LEGACY_READY = UUID.randomUUID();
    private static final String TOTAL = "249.50";

    @Container
    static final PostgreSQLContainer POSTGRES = LocalContainers.postgres();

    @Container
    static final GenericContainer<?> REDIS = LocalContainers.redis();

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry properties) {
        Flyway phaseThree = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .defaultSchema("tomato").target("3").load();
        assertThat(phaseThree.migrate().migrationsExecuted).isEqualTo(3);
        JdbcTemplate legacy = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        UUID restaurant = UUID.randomUUID();
        legacy.update("INSERT INTO tomato.actors (id, role) VALUES (?, 'CUSTOMER')", LEGACY_CUSTOMER);
        legacy.update("""
                INSERT INTO tomato.actors (id, role, latitude, longitude)
                VALUES (?, 'RESTAURANT', 28, 77)
                """, restaurant);
        legacyOrder(legacy, LEGACY_ACCEPTED, restaurant, "ACCEPTED");
        legacyOrder(legacy, LEGACY_READY, restaurant, "READY");

        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        properties.add("tomato.auth.jwt-secret-base64", () -> JWT_KEY);
        properties.add("tomato.payment.webhook-secret", () -> TestWebhook.SECRET);
    }

    private static void legacyOrder(JdbcTemplate jdbc, UUID id, UUID restaurant, String status) {
        jdbc.update("""
                INSERT INTO tomato.orders (id, customer_id, restaurant_id, total, delivery_lat, delivery_lng,
                                           status, idempotency_key)
                VALUES (?, ?, ?, 249.50, 28, 77, ?, ?)
                """, id, LEGACY_CUSTOMER, restaurant, status, id.toString());
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DataSource dataSource;

    @Autowired
    ObjectMapper json;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void upgradesAnExistingV3DatabaseWithoutPayingOrChangingLegacyOrders() {
        assertThat(jdbc.queryForList("""
                SELECT version FROM tomato.flyway_schema_history
                WHERE version IS NOT NULL AND success ORDER BY installed_rank
                """, String.class)).containsExactly("1", "2", "3", "4", "5");
        assertThat(jdbc.queryForObject("SELECT role FROM tomato.actors WHERE id = ?", String.class, LEGACY_CUSTOMER))
                .isEqualTo("CUSTOMER");
        assertThat(status(LEGACY_ACCEPTED)).isEqualTo("ACCEPTED");
        assertThat(status(LEGACY_READY)).isEqualTo("READY");
        assertError(pay(port, TestWebhook.event(eventId(), LEGACY_ACCEPTED, TOTAL)), 409, "ORDER_NOT_PAYABLE");
        assertError(pay(port, TestWebhook.event(eventId(), LEGACY_READY, TOTAL)), 409, "ORDER_NOT_PAYABLE");
        assertThat(paymentCount(LEGACY_ACCEPTED)).isZero();
        assertThat(paymentCount(LEGACY_READY)).isZero();

        Reply openApi = send(request(port, "GET", "/v3/api-docs", null, null));
        JsonNode post = openApi.body().path("paths").path(TestWebhook.PATH).path("post");
        assertThat(post.path("parameters").get(0).path("name").asString()).isEqualTo("X-Signature");
        assertThat(post.path("parameters").get(0).path("required").asBoolean()).isTrue();
        assertThat(post.path("requestBody").path("content").has("application/json")).isTrue();
        assertThat(post.path("responses").has("409")).isTrue();
        assertThat(send(request(port, "GET", TestWebhook.PATH, null, null)).status()).isEqualTo(401);
    }

    @Test
    void requiresPaymentBeforeAcceptanceAndKeepsOwnershipChecks() {
        Fixture fixture = place(port);
        assertError(send(update(port, fixture, fixture.restaurantToken(), "ACCEPTED")), 409, "ORDER_PAYMENT_REQUIRED");
        assertThat(status(fixture.id())).isEqualTo("PLACED");
        assertThat(paymentCount(fixture.id())).isZero();

        String id = eventId();
        String body = " \r\n" + TestWebhook.event(id, fixture.id(), TOTAL);
        assertVerified(pay(port, body));
        assertThat(status(fixture.id())).isEqualTo("PLACED");
        assertPayment(fixture.id(), id);
        assertError(send(update(port, fixture, fixture.otherRestaurantToken(), "ACCEPTED")), 403, "FORBIDDEN");
        assertThat(send(update(port, fixture, fixture.restaurantToken(), "ACCEPTED")).body().path("status").asString())
                .isEqualTo("ACCEPTED");
        assertThat(send(update(port, fixture, fixture.restaurantToken(), "READY")).body().path("status").asString())
                .isEqualTo("READY");
        assertVerified(pay(port, body));
        assertPayment(fixture.id(), id);
    }

    @Test
    void rejectsBadOrStaleSignaturesWithoutMutatingAnOrder() {
        Fixture fixture = place(port);
        String body = TestWebhook.event(eventId(), fixture.id(), TOTAL);
        long now = Instant.now().getEpochSecond();
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        assertError(send(webhook(port, body, null)), 401, "INVALID_PAYMENT_SIGNATURE");
        assertError(send(webhook(port, body, "t=1,v1=bad")), 401, "INVALID_PAYMENT_SIGNATURE");
        assertError(send(webhook(port, body, TestWebhook.sign("unrelated-test-key", now, bytes))), 401,
                "INVALID_PAYMENT_SIGNATURE");
        assertError(send(webhook(port, body.strip(), TestWebhook.sign(body))), 401, "INVALID_PAYMENT_SIGNATURE");
        assertError(send(webhook(port, body, TestWebhook.sign(TestWebhook.SECRET, now - 301, bytes))), 401,
                "PAYMENT_TIMESTAMP_OUT_OF_RANGE");
        assertError(send(webhook(port, body, TestWebhook.sign(TestWebhook.SECRET, now + 600, bytes))), 401,
                "PAYMENT_TIMESTAMP_OUT_OF_RANGE");
        String header = TestWebhook.sign(body);
        HttpRequest repeatedHeader = baseRequest(port, "POST", TestWebhook.PATH, null, body)
                .header("X-Signature", header).header("X-Signature", header).build();
        assertError(send(repeatedHeader), 401, "INVALID_PAYMENT_SIGNATURE");
        assertThat(status(fixture.id())).isEqualTo("PLACED");
        assertThat(paymentCount(fixture.id())).isZero();
    }

    @Test
    void rejectsInvalidEventsAnUnknownOrderAndMismatchedAmounts() {
        Fixture fixture = place(port);
        String body = TestWebhook.event(eventId(), fixture.id(), TOTAL);
        assertError(pay(port, "{"), 400, "INVALID_PAYMENT_EVENT");
        assertError(pay(port, "null"), 400, "INVALID_PAYMENT_EVENT");
        assertError(pay(port, "{}"), 400, "INVALID_PAYMENT_EVENT");
        assertError(pay(port, body + "{}"), 400, "INVALID_PAYMENT_EVENT");
        assertError(pay(port, TestWebhook.event("invalid event", fixture.id(), TOTAL)), 400, "INVALID_PAYMENT_EVENT");
        assertError(pay(port, body.replace(fixture.id().toString(), "not-a-uuid")), 400, "INVALID_PAYMENT_EVENT");
        for (String invalid : List.of("0", "-1", "249.505", "\"249.50\"")) {
            assertError(pay(port, TestWebhook.event(eventId(), fixture.id(), invalid)), 400, "INVALID_PAYMENT_EVENT");
        }
        UUID unknown = UUID.randomUUID();
        assertError(pay(port, TestWebhook.event(eventId(), unknown, TOTAL)), 404, "NOT_FOUND");
        assertError(pay(port, body.replace("payment.succeeded", "payment.failed")), 400, "UNSUPPORTED_PAYMENT_EVENT");
        assertError(pay(port, body.replace(TOTAL, "248.50")), 409, "PAYMENT_AMOUNT_MISMATCH");
        assertError(pay(port, " ".repeat(16 * 1024) + body), 413, "PAYMENT_PAYLOAD_TOO_LARGE");
        assertThat(paymentCount(fixture.id())).isZero();
        assertThat(paymentCount(unknown)).isZero();
        assertThat(status(fixture.id())).isEqualTo("PLACED");
    }

    @Test
    void replaysIdenticalEventsAndRejectsConflictingIdentitiesAndSecondPayments() {
        Fixture first = place(port);
        Fixture second = place(port);
        String id = eventId();
        String body = TestWebhook.event(id, first.id(), TOTAL);
        assertVerified(pay(port, body));
        assertVerified(pay(port, body));
        assertVerified(pay(port, TestWebhook.event(id, first.id(), "249.5")));
        assertError(pay(port, TestWebhook.event(id, first.id(), "249.51")), 409, "PAYMENT_EVENT_CONFLICT");
        assertError(pay(port, TestWebhook.event(id, second.id(), TOTAL)), 409, "PAYMENT_EVENT_CONFLICT");
        assertError(pay(port, TestWebhook.event(eventId(), first.id(), TOTAL)), 409, "ORDER_ALREADY_PAID");
        assertPayment(first.id(), id);
        assertThat(paymentCount(second.id())).isZero();
    }

    @Test
    void serializesConcurrentDuplicateEvents() throws Exception {
        Fixture fixture = place(port);
        String id = eventId();
        HttpRequest event = signed(port, TestWebhook.event(id, fixture.id(), TOTAL));
        List<Reply> replies = race(fixture.id(), event, event);
        replies.forEach(PaymentIT::assertVerified);
        assertPayment(fixture.id(), id);
    }

    @Test
    void permitsOnlyOneOfTwoConcurrentEventsForTheSameOrder() throws Exception {
        Fixture fixture = place(port);
        String first = eventId();
        String second = eventId();
        List<Reply> replies = race(fixture.id(), signed(port, TestWebhook.event(first, fixture.id(), TOTAL)),
                signed(port, TestWebhook.event(second, fixture.id(), TOTAL)));
        assertThat(replies.stream().map(Reply::status)).containsExactlyInAnyOrder(200, 409);
        assertError(replies.stream().filter(reply -> reply.status() == 409).findFirst().orElseThrow(),
                409, "ORDER_ALREADY_PAID");
        assertPayment(fixture.id(), replies.getFirst().status() == 200 ? first : second);
    }

    @Test
    void enforcesGlobalEventIdUniquenessAcrossDifferentLockedOrders() throws Exception {
        Fixture first = place(port);
        Fixture second = place(port);
        String id = eventId();
        List<Reply> replies = race(null, signed(port, TestWebhook.event(id, first.id(), TOTAL)),
                signed(port, TestWebhook.event(id, second.id(), TOTAL)));
        assertThat(replies.stream().map(Reply::status)).containsExactlyInAnyOrder(200, 409);
        assertError(replies.stream().filter(reply -> reply.status() == 409).findFirst().orElseThrow(),
                409, "PAYMENT_EVENT_CONFLICT");
        assertThat(paymentCount(first.id()) + paymentCount(second.id())).isOne();
    }

    @Test
    void serializesPaymentAndRestaurantAcceptance() throws Exception {
        Fixture fixture = place(port);
        String id = eventId();
        HttpRequest accept = update(port, fixture, fixture.restaurantToken(), "ACCEPTED");
        List<Reply> replies = race(fixture.id(), signed(port, TestWebhook.event(id, fixture.id(), TOTAL)), accept);
        assertVerified(replies.getFirst());
        assertPayment(fixture.id(), id);
        Reply acceptance = replies.getLast();
        if (acceptance.status() == 409) {
            assertError(acceptance, 409, "ORDER_PAYMENT_REQUIRED");
            assertThat(status(fixture.id())).isEqualTo("PLACED");
            assertThat(send(accept).status()).isEqualTo(200);
        } else {
            assertThat(acceptance.status()).isEqualTo(200);
        }
        assertThat(status(fixture.id())).isEqualTo("ACCEPTED");
    }

    @Test
    void serializesPaymentAndCancellationWithTheExistingCancellationPolicy() throws Exception {
        Fixture fixture = place(port);
        String id = eventId();
        String body = TestWebhook.event(id, fixture.id(), TOTAL);
        List<Reply> replies = race(fixture.id(), signed(port, body),
                update(port, fixture, fixture.customerToken(), "CANCELLED"));
        assertThat(replies.getLast().status()).isEqualTo(200);
        assertThat(status(fixture.id())).isEqualTo("CANCELLED");
        Reply payment = replies.getFirst();
        if (payment.status() == 200) {
            assertPayment(fixture.id(), id);
            assertVerified(pay(port, body));
        } else {
            assertError(payment, 409, "ORDER_NOT_PAYABLE");
            assertThat(paymentCount(fixture.id())).isZero();
        }

        Fixture cancelledFirst = place(port);
        assertThat(send(update(port, cancelledFirst, cancelledFirst.customerToken(), "CANCELLED")).status()).isEqualTo(200);
        assertError(pay(port, TestWebhook.event(eventId(), cancelledFirst.id(), TOTAL)), 409, "ORDER_NOT_PAYABLE");
        assertThat(paymentCount(cancelledFirst.id())).isZero();
    }

    @Test
    void rollsBackACommitTimeFailureAndAllowsARetryOfTheSignedEvent() {
        Fixture fixture = place(port);
        String id = "evt_rollback";
        String body = TestWebhook.event(id, fixture.id(), TOTAL);
        jdbc.execute("""
                CREATE FUNCTION tomato.reject_test_payment() RETURNS trigger LANGUAGE plpgsql AS $body$
                BEGIN
                    IF NEW.event_id = 'evt_rollback' THEN
                        RAISE EXCEPTION 'Simulated commit failure';
                    END IF;
                    RETURN NEW;
                END;
                $body$
                """);
        jdbc.execute("""
                CREATE CONSTRAINT TRIGGER payment_test_rollback AFTER INSERT ON tomato.verified_payments
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION tomato.reject_test_payment()
                """);
        try {
            assertError(pay(port, body), 500, "INTERNAL_ERROR");
            assertThat(paymentCount(fixture.id())).isZero();
            assertError(send(update(port, fixture, fixture.restaurantToken(), "ACCEPTED")), 409, "ORDER_PAYMENT_REQUIRED");
        } finally {
            jdbc.execute("DROP TRIGGER payment_test_rollback ON tomato.verified_payments");
            jdbc.execute("DROP FUNCTION tomato.reject_test_payment()");
        }
        assertVerified(pay(port, body));
        assertPayment(fixture.id(), id);
    }

    @Test
    void retainsPaymentDeduplicationAcrossApplicationRestarts() {
        Fixture fixture = place(port);
        String id = eventId();
        String body = TestWebhook.event(id, fixture.id(), TOTAL);
        try (ConfigurableApplicationContext first = startApp()) {
            assertVerified(pay(portOf(first), body));
        }
        try (ConfigurableApplicationContext restarted = startApp()) {
            assertVerified(pay(portOf(restarted), body));
            assertError(pay(portOf(restarted), TestWebhook.event(eventId(), fixture.id(), TOTAL)),
                    409, "ORDER_ALREADY_PAID");
            assertPayment(fixture.id(), id);
        }
    }

    private List<Reply> race(UUID orderId, HttpRequest first, HttpRequest second) throws Exception {
        CompletableFuture<Reply> a;
        CompletableFuture<Reply> b;
        String queryPattern;
        try (var gate = dataSource.getConnection()) {
            gate.setAutoCommit(false);
            if (orderId == null) {
                try (var statement = gate.createStatement()) {
                    statement.execute("LOCK TABLE tomato.verified_payments IN SHARE MODE");
                }
                queryPattern = "%insert into tomato.verified_payments%";
            } else {
                try (var statement = gate.prepareStatement("SELECT id FROM tomato.orders WHERE id = ? FOR UPDATE")) {
                    statement.setObject(1, orderId);
                    statement.executeQuery().close();
                }
                queryPattern = "%from tomato.orders%for%";
            }
            a = sendAsync(first);
            b = sendAsync(second);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE datname = current_database() AND wait_event_type = 'Lock' AND query ILIKE ?
                    """, Integer.class, queryPattern)).isEqualTo(2));
            gate.commit();
        }
        return List.of(a.join(), b.join());
    }

    private Fixture place(int serverPort) {
        Reply actors = send(request(serverPort, "POST", "/api/eval/actors", null, """
                {"riders":0,"restaurants":2,"customers":1,"near":{"lat":28,"lng":77},"rider_capacity":2}
                """));
        assertThat(actors.status()).isEqualTo(200);
        JsonNode restaurant = actors.body().path("restaurants").get(0);
        String customer = actors.body().path("customers").get(0).path("token").asString();
        String body = """
                {"restaurant_id":"%s","total":249.50,"delivery_lat":28,"delivery_lng":77}
                """.formatted(restaurant.path("id").asString());
        Reply created = send(baseRequest(serverPort, "POST", "/api/orders", customer, body)
                .header("Idempotency-Key", UUID.randomUUID().toString()).build());
        assertThat(created.status()).isEqualTo(201);
        return new Fixture(UUID.fromString(created.body().path("id").asString()), customer,
                restaurant.path("token").asString(),
                actors.body().path("restaurants").get(1).path("token").asString());
    }

    private long paymentCount(UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM tomato.verified_payments WHERE order_id = ?", Long.class, id);
    }

    private String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM tomato.orders WHERE id = ?", String.class, id);
    }

    private void assertPayment(UUID order, String event) {
        assertThat(paymentCount(order)).isOne();
        assertThat(jdbc.queryForObject("SELECT event_id FROM tomato.verified_payments WHERE order_id = ?", String.class, order))
                .isEqualTo(event);
        assertThat(jdbc.queryForObject("SELECT amount FROM tomato.verified_payments WHERE order_id = ?", BigDecimal.class, order))
                .isEqualByComparingTo(TOTAL);
    }

    private static void assertError(Reply reply, int status, String code) {
        assertThat(reply.status()).isEqualTo(status);
        assertThat(reply.body().path("status").asInt()).isEqualTo(status);
        assertThat(reply.body().path("code").asString()).isEqualTo(code);
        assertThat(reply.body().path("violations").isArray()).isTrue();
    }

    private static void assertVerified(Reply reply) {
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("status").asString()).isEqualTo("verified");
    }

    private static String eventId() {
        return "evt_" + UUID.randomUUID();
    }

    private Reply pay(int serverPort, String body) {
        return send(signed(serverPort, body));
    }

    private static HttpRequest signed(int serverPort, String body) {
        return webhook(serverPort, body, TestWebhook.sign(body));
    }

    private static HttpRequest webhook(int serverPort, String body, String signature) {
        HttpRequest.Builder request = baseRequest(serverPort, "POST", TestWebhook.PATH, null, body);
        if (signature != null) {
            request.header("X-Signature", signature);
        }
        return request.build();
    }

    private static HttpRequest update(int serverPort, Fixture fixture, String token, String status) {
        return request(serverPort, "POST", "/api/orders/" + fixture.id() + "/status", token,
                "{\"status\":\"%s\"}".formatted(status));
    }

    private static HttpRequest request(int serverPort, String method, String path, String token, String body) {
        return baseRequest(serverPort, method, path, token, body).build();
    }

    private static HttpRequest.Builder baseRequest(int serverPort, String method, String path, String token, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + serverPort + path))
                .timeout(Duration.ofSeconds(30));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        return builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(body.getBytes(StandardCharsets.UTF_8)));
    }

    private Reply send(HttpRequest request) {
        return sendAsync(request).join();
    }

    private CompletableFuture<Reply> sendAsync(HttpRequest request) {
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> new Reply(response.statusCode(), json.readTree(response.body())));
    }

    private ConfigurableApplicationContext startApp() {
        return new SpringApplicationBuilder(TomatoLiveApplication.class)
                .initializers(context -> TestPropertyValues.of(
                        "server.port=0",
                        "spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "spring.datasource.username=" + POSTGRES.getUsername(),
                        "spring.datasource.password=" + POSTGRES.getPassword(),
                        "spring.data.redis.host=" + REDIS.getHost(),
                        "spring.data.redis.port=" + REDIS.getMappedPort(6379),
                        "tomato.auth.jwt-secret-base64=" + JWT_KEY,
                        "tomato.payment.webhook-secret=" + TestWebhook.SECRET).applyTo(context))
                .run();
    }

    private static int portOf(ConfigurableApplicationContext context) {
        return ((ServletWebServerApplicationContext) context).getWebServer().getPort();
    }

    private record Reply(int status, JsonNode body) {
    }

    private record Fixture(UUID id, String customerToken, String restaurantToken, String otherRestaurantToken) {
    }
}
