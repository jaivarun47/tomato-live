package com.tomato.live.order;

import com.tomato.live.TomatoLiveApplication;
import com.tomato.live.actor.ActorRole;
import com.tomato.live.auth.AdminProvisioning;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.testing.LocalContainers;
import com.tomato.live.testing.TestWebhook;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.sql.Connection;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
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
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = "tomato.eval.enabled=true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OrderIT {

    private static final String ORDERS = "/api/orders";
    private static final String JWT_KEY = signingKey();
    private static final UUID LEGACY_ACTOR = UUID.randomUUID();

    @Container
    static final PostgreSQLContainer POSTGRES = LocalContainers.postgres();

    @Container
    static final GenericContainer<?> REDIS = LocalContainers.redis();

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry properties) {
        Flyway existingSchema = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .defaultSchema("tomato").target("2").load();
        assertThat(existingSchema.migrate().migrationsExecuted).isEqualTo(2);
        JdbcTemplate legacy = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        legacy.update("INSERT INTO tomato.actors (id, role) VALUES (?, 'CUSTOMER')", LEGACY_ACTOR);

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
    ObjectMapper json;

    @Autowired
    AdminProvisioning admins;

    @Autowired
    OrderService orders;

    @Autowired
    PlatformTransactionManager transactions;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void upgradesPhaseTwoAndServesReadinessAndOrderDocumentation() {
        List<String> versions = jdbc.queryForList("""
                SELECT version FROM tomato.flyway_schema_history
                WHERE success AND version IS NOT NULL ORDER BY installed_rank
                """, String.class);
        assertThat(versions).containsExactly("1", "2", "3", "4", "5");
        assertThat(jdbc.queryForObject("SELECT role FROM tomato.actors WHERE id = ?", String.class, LEGACY_ACTOR))
                .isEqualTo("CUSTOMER");
        Reply health = request(port, "GET", "/actuator/health/readiness", null, null, null);
        assertThat(health.status()).isEqualTo(200);
        assertThat(health.body().path("status").asString()).isEqualTo("UP");

        Reply spec = request(port, "GET", "/v3/api-docs", null, null, null);
        assertThat(spec.status()).isEqualTo(200);
        JsonNode paths = spec.body().path("paths");
        JsonNode create = paths.path(ORDERS).path("post");
        assertThat(create.path("security").get(0).has("bearerAuth")).isTrue();
        assertThat(create.path("parameters").get(0).path("name").asString()).isEqualTo("Idempotency-Key");
        assertThat(create.path("parameters").get(0).path("required").asBoolean()).isTrue();
        for (String status : List.of("200", "201", "400", "401", "403", "409")) {
            assertThat(create.path("responses").has(status)).as("response %s", status).isTrue();
        }
        assertThat(paths.path(ORDERS + "/{id}").has("get")).isTrue();
        assertThat(paths.path(ORDERS + "/{id}/status").has("post")).isTrue();
    }

    @Test
    void createsAnOrderForTheAuthenticatedCustomerAndPersistsExactValues() {
        Actors actors = provision(port);
        String key = UUID.randomUUID().toString();
        String body = payload(actors.restaurant(), "124.57").replaceFirst("}", """
                ,"customer_id":"%s"}
                """.formatted(actors.otherCustomer().id()));
        Reply created = create(port, actors.customer().token(), key, body);
        assertThat(created.status()).isEqualTo(201);
        assertThat(created.body().path("status").asString()).isEqualTo("PLACED");
        assertThat(created.body().path("total").decimalValue()).isEqualByComparingTo("124.57");
        UUID id = orderId(created);
        assertThat(created.response().headers().firstValue("Location")).contains(ORDERS + "/" + id);

        Map<String, Object> row = jdbc.queryForMap("""
                SELECT customer_id, restaurant_id, total, delivery_lat, delivery_lng, status,
                       created_at = updated_at AS fresh
                FROM tomato.orders WHERE id = ?
                """, id);
        assertThat(row).containsEntry("customer_id", actors.customer().id())
                .containsEntry("restaurant_id", actors.restaurant().id())
                .containsEntry("status", "PLACED")
                .containsEntry("fresh", true);
        assertThat((BigDecimal) row.get("total")).isEqualByComparingTo("124.57");
        assertThat((BigDecimal) row.get("delivery_lat")).isEqualByComparingTo("28.4744");
        assertThat((BigDecimal) row.get("delivery_lng")).isEqualByComparingTo("77.504");
        assertThat(read(id, actors.customer().token()).body()).isEqualTo(created.body());
        assertThat(read(id, actors.restaurant().token()).body()).isEqualTo(created.body());
    }

    @Test
    void distinguishesAuthenticationAuthorizationAndMissingOrders() {
        Actors actors = provision(port);
        UUID id = place(actors);
        String request = payload(actors.restaurant(), "125");
        String key = UUID.randomUUID().toString();

        assertError(create(port, null, key, request), 401, "UNAUTHORIZED");
        assertError(read(id, "invalid-jwt"), 401, "UNAUTHORIZED");
        assertError(create(port, actors.restaurant().token(), key, request), 403, "FORBIDDEN");
        assertError(read(id, actors.otherCustomer().token()), 403, "FORBIDDEN");
        assertError(read(id, actors.otherRestaurant().token()), 403, "FORBIDDEN");
        assertError(read(id, actors.rider().token()), 403, "FORBIDDEN");
        assertError(update(id, actors.otherRestaurant(), "ACCEPTED"), 403, "FORBIDDEN");
        assertError(update(id, actors.otherCustomer(), "CANCELLED"), 403, "FORBIDDEN");
        assertError(update(id, actors.rider(), "PICKED_UP"), 403, "FORBIDDEN");

        AdminProvisioning.Credentials admin = admins.issue(null);
        assertThat(read(id, admin.token()).status()).isEqualTo(200);
        assertError(update(id, new Credential(admin.id(), admin.token()), "ACCEPTED"), 403, "FORBIDDEN");
        assertError(read(UUID.randomUUID(), actors.customer().token()), 404, "NOT_FOUND");
        assertError(request(port, "GET", ORDERS + "/bad-id", actors.customer().token(), null, null),
                400, "INVALID_REQUEST");
        assertThat(read(id, actors.customer().token()).body().path("status").asString()).isEqualTo("PLACED");
    }

    @Test
    void rejectsInvalidOrderPayloadsAndRestaurantReferences() {
        Actors actors = provision(port);
        String token = actors.customer().token();
        String key = UUID.randomUUID().toString();
        String valid = payload(actors.restaurant(), "125");

        assertError(create(port, token, key, payload(actors.customer(), "125")), 400, "INVALID_RESTAURANT");
        assertError(create(port, token, key, valid.replace(actors.restaurant().id().toString(),
                UUID.randomUUID().toString())), 400, "INVALID_RESTAURANT");
        assertError(create(port, token, key, valid.replace(actors.restaurant().id().toString(), "bad")),
                400, "MALFORMED_JSON");
        assertError(create(port, token, key, "{"), 400, "MALFORMED_JSON");
        assertError(create(port, token, key, "{}"), 400, "VALIDATION_FAILED");
        assertError(create(port, token, key, payload(actors.restaurant(), "0")), 400, "VALIDATION_FAILED");
        assertError(create(port, token, key, payload(actors.restaurant(), "-1")), 400, "VALIDATION_FAILED");
        assertError(create(port, token, key, payload(actors.restaurant(), "125.001")), 400, "VALIDATION_FAILED");
        assertError(create(port, token, key, payload(actors.restaurant(), "10000000000")), 400, "VALIDATION_FAILED");
        Reply coordinates = create(port, token, key, valid.replace("28.4744", "91"));
        assertError(coordinates, 400, "VALIDATION_FAILED");
        assertThat(coordinates.body().path("violations").get(0).path("field").asString()).isEqualTo("delivery_lat");
        assertError(create(port, token, key, valid.replace("77.504", "-181")), 400, "VALIDATION_FAILED");
        assertThat(count(actors.customer().id(), key)).isZero();
        assertThat(create(port, token, key, valid).status()).isEqualTo(201);
    }

    @Test
    void rejectsMissingMalformedAndRepeatedKeyHeaders() {
        Actors actors = provision(port);
        String token = actors.customer().token();
        String body = payload(actors.restaurant(), "125");
        assertError(create(port, token, null, body), 400, "INVALID_IDEMPOTENCY_KEY");
        assertError(create(port, token, "has spaces", body), 400, "INVALID_IDEMPOTENCY_KEY");
        assertError(create(port, token, "x".repeat(129), body), 400, "INVALID_IDEMPOTENCY_KEY");

        HttpRequest repeated = requestBuilder(port, "POST", ORDERS, token, "first", body)
                .header("Idempotency-Key", "second").build();
        assertError(send(repeated).join(), 400, "INVALID_IDEMPOTENCY_KEY");
    }

    @Test
    void appliesOnlyAuthorizedTransitionsAndTreatsRepeatedTargetsAsNoOps() {
        Actors actors = provision(port);
        UUID id = place(actors);

        assertError(request(port, "POST", ORDERS + "/" + id + "/status", actors.restaurant().token(),
                null, "{}"), 400, "VALIDATION_FAILED");
        assertError(request(port, "POST", ORDERS + "/" + id + "/status", actors.restaurant().token(),
                null, "{\"status\":1}"), 400, "MALFORMED_JSON");
        assertError(update(id, actors.restaurant(), "1"), 400, "MALFORMED_JSON");
        assertError(update(id, actors.restaurant(), "UNKNOWN"), 400, "MALFORMED_JSON");
        assertError(update(id, actors.restaurant(), "READY"), 409, "INVALID_ORDER_TRANSITION");
        assertError(update(id, actors.customer(), "ACCEPTED"), 403, "FORBIDDEN");

        pay(id);
        JsonNode accepted = assertStatus(update(id, actors.restaurant(), "ACCEPTED"), "ACCEPTED");
        assertThat(assertStatus(update(id, actors.restaurant(), "ACCEPTED"), "ACCEPTED")).isEqualTo(accepted);
        assertError(update(id, actors.customer(), "CANCELLED"), 409, "INVALID_ORDER_TRANSITION");
        assertStatus(update(id, actors.restaurant(), "READY"), "READY");
        assertError(update(id, actors.restaurant(), "CANCELLED"), 409, "INVALID_ORDER_TRANSITION");
        assertError(update(id, actors.restaurant(), "PICKED_UP"), 403, "FORBIDDEN");
        assertError(update(id, actors.restaurant(), "DELIVERED"), 403, "FORBIDDEN");

        UUID customerCancellation = place(actors);
        JsonNode cancelled = assertStatus(update(customerCancellation, actors.customer(), "CANCELLED"), "CANCELLED");
        assertThat(assertStatus(update(customerCancellation, actors.customer(), "CANCELLED"), "CANCELLED"))
                .isEqualTo(cancelled);
        assertError(update(customerCancellation, actors.restaurant(), "ACCEPTED"), 409, "INVALID_ORDER_TRANSITION");

        UUID restaurantCancellation = place(actors);
        pay(restaurantCancellation);
        assertStatus(update(restaurantCancellation, actors.restaurant(), "ACCEPTED"), "ACCEPTED");
        assertStatus(update(restaurantCancellation, actors.restaurant(), "CANCELLED"), "CANCELLED");
    }

    @Test
    void scopesIdempotencyByCustomerAndComparesAllImmutableOrderDetails() {
        Actors actors = provision(port);
        String key = UUID.randomUUID().toString();
        String token = actors.customer().token();
        String request = payload(actors.restaurant(), "125");
        Reply created = create(port, token, key, request);
        assertThat(created.status()).isEqualTo(201);
        UUID id = orderId(created);
        pay(id);
        assertStatus(update(id, actors.restaurant(), "ACCEPTED"), "ACCEPTED");
        Reply replay = create(port, token, key, payload(actors.restaurant(), "125.00").replace("77.504", "77.5040"));
        assertThat(orderId(replay)).isEqualTo(id);
        assertStatus(replay, "ACCEPTED");

        for (String different : List.of(payload(actors.restaurant(), "126"), payload(actors.otherRestaurant(), "125"),
                request.replace("28.4744", "28.4745"), request.replace("77.504", "77.505"))) {
            assertError(create(port, token, key, different), 409, "IDEMPOTENCY_CONFLICT");
        }
        Reply other = create(port, actors.otherCustomer().token(), key, request);
        Reply separate = create(port, token, key + "-separate", request);
        assertThat(other.status()).isEqualTo(201);
        assertThat(separate.status()).isEqualTo(201);
        assertThat(List.of(id, orderId(other), orderId(separate))).doesNotHaveDuplicates();
        assertThat(count(actors.customer().id(), key)).isOne();
        assertThat(count(actors.otherCustomer().id(), key)).isOne();
    }

    @Test
    void createsOneOrderWhenEquivalentHttpRequestsOverlap() throws Exception {
        Actors actors = provision(port);
        String key = UUID.randomUUID().toString();
        String request = payload(actors.restaurant(), "125");
        CompletableFuture<Reply> first;
        CompletableFuture<Reply> second;

        try (Connection gate = dataSource.getConnection()) {
            gate.setAutoCommit(false);
            try (var statement = gate.createStatement()) {
                statement.execute("LOCK TABLE tomato.orders IN SHARE MODE");
            }
            first = async("POST", ORDERS, actors.customer(), key, request);
            second = async("POST", ORDERS, actors.customer(), key, request);
            awaitWaiters("%insert into tomato.orders%");
            gate.commit();
        }

        Reply a = first.join();
        Reply b = second.join();
        assertThat(List.of(a.status(), b.status())).containsExactlyInAnyOrder(201, 200);
        assertThat(orderId(a)).isEqualTo(orderId(b));
        assertThat(count(actors.customer().id(), key)).isOne();
    }

    @Test
    void serializesConflictingHttpTransitionsOnTheSameRow() throws Exception {
        Actors actors = provision(port);
        UUID id = place(actors);
        pay(id);
        String path = ORDERS + "/" + id + "/status";
        CompletableFuture<Reply> accept;
        CompletableFuture<Reply> cancel;

        try (Connection gate = dataSource.getConnection()) {
            gate.setAutoCommit(false);
            try (var statement = gate.prepareStatement("SELECT id FROM tomato.orders WHERE id = ? FOR UPDATE")) {
                statement.setObject(1, id);
                statement.executeQuery().close();
            }
            accept = async("POST", path, actors.restaurant(), null, "{\"status\":\"ACCEPTED\"}");
            cancel = async("POST", path, actors.customer(), null, "{\"status\":\"CANCELLED\"}");
            awaitWaiters("%from tomato.orders%for%");
            gate.commit();
        }

        Reply a = accept.join();
        Reply b = cancel.join();
        assertThat(List.of(a.status(), b.status())).containsExactlyInAnyOrder(200, 409);
        Reply winner = a.status() == 200 ? a : b;
        Reply loser = a.status() == 409 ? a : b;
        assertError(loser, 409, "INVALID_ORDER_TRANSITION");
        assertThat(jdbc.queryForObject("SELECT status FROM tomato.orders WHERE id = ?", String.class, id))
                .isEqualTo(winner.body().path("status").asString());
    }

    @Test
    void rolledBackCreationDoesNotReserveTheKey() {
        Actors actors = provision(port);
        String key = UUID.randomUUID().toString();
        AuthenticatedActor customer = new AuthenticatedActor(actors.customer().id(), ActorRole.CUSTOMER);
        CreateOrderRequest request = new CreateOrderRequest(actors.restaurant().id(), new BigDecimal("125"),
                new BigDecimal("28.4744"), new BigDecimal("77.504"));
        TransactionTemplate transaction = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> transaction.executeWithoutResult(ignored -> {
            assertThat(orders.create(customer, key, request).created()).isTrue();
            throw new IllegalStateException("Simulated failure after order insert");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Simulated failure after order insert");

        assertThat(count(customer.id(), key)).isZero();
        assertThat(create(port, actors.customer().token(), key, payload(actors.restaurant(), "125")).status())
                .isEqualTo(201);
        assertThat(count(customer.id(), key)).isOne();
    }

    @Test
    void keepsTheOrderAndIdempotencyKeyAfterApplicationRestart() {
        Actors actors = provision(port);
        String key = UUID.randomUUID().toString();
        String body = payload(actors.restaurant(), "125");
        UUID id;
        try (ConfigurableApplicationContext first = startApp()) {
            Reply created = create(portOf(first), actors.customer().token(), key, body);
            assertThat(created.status()).isEqualTo(201);
            id = orderId(created);
        }

        try (ConfigurableApplicationContext restarted = startApp()) {
            int restartPort = portOf(restarted);
            Reply read = request(restartPort, "GET", ORDERS + "/" + id, actors.customer().token(), null, null);
            assertThat(read.status()).isEqualTo(200);
            assertThat(orderId(read)).isEqualTo(id);
            Reply replay = create(restartPort, actors.customer().token(), key, body);
            assertThat(replay.status()).isEqualTo(200);
            assertThat(orderId(replay)).isEqualTo(id);
            assertThat(count(actors.customer().id(), key)).isOne();
        }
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
                        "tomato.auth.jwt-secret-base64=" + JWT_KEY).applyTo(context))
                .run();
    }

    private static int portOf(ConfigurableApplicationContext context) {
        return ((ServletWebServerApplicationContext) context).getWebServer().getPort();
    }

    private void awaitWaiters(String queryPattern) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM pg_stat_activity
                WHERE datname = current_database() AND wait_event_type = 'Lock' AND query ILIKE ?
                """, Integer.class, queryPattern)).isEqualTo(2));
    }

    private long count(UUID customer, String key) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM tomato.orders WHERE customer_id = ? AND idempotency_key = ?
                """, Long.class, customer, key);
    }

    private Actors provision(int serverPort) {
        Reply response = request(serverPort, "POST", "/api/eval/actors", null, null, """
                {"riders":1,"restaurants":2,"customers":2,"near":{"lat":28.4744,"lng":77.504},"rider_capacity":2}
                """);
        assertThat(response.status()).isEqualTo(200);
        JsonNode body = response.body();
        return new Actors(credential(body, "customers", 0), credential(body, "customers", 1),
                credential(body, "restaurants", 0), credential(body, "restaurants", 1),
                credential(body, "riders", 0));
    }

    private static Credential credential(JsonNode body, String role, int index) {
        JsonNode actor = body.path(role).get(index);
        return new Credential(UUID.fromString(actor.path("id").asString()), actor.path("token").asString());
    }

    private UUID place(Actors actors) {
        Reply reply = create(port, actors.customer().token(), UUID.randomUUID().toString(),
                payload(actors.restaurant(), "125"));
        assertThat(reply.status()).isEqualTo(201);
        return orderId(reply);
    }

    private Reply create(int serverPort, String token, String key, String body) {
        return request(serverPort, "POST", ORDERS, token, key, body);
    }

    private void pay(UUID id) {
        String body = TestWebhook.event("evt_" + UUID.randomUUID(), id, "125.00");
        HttpRequest signed = requestBuilder(port, "POST", TestWebhook.PATH, null, null, body)
                .header("X-Signature", TestWebhook.sign(body)).build();
        assertThat(send(signed).join().status()).isEqualTo(200);
    }

    private Reply read(UUID id, String token) {
        return request(port, "GET", ORDERS + "/" + id, token, null, null);
    }

    private Reply update(UUID id, Credential actor, String target) {
        return request(port, "POST", ORDERS + "/" + id + "/status", actor.token(), null,
                "{\"status\":\"%s\"}".formatted(target));
    }

    private static UUID orderId(Reply reply) {
        return UUID.fromString(reply.body().path("id").asString());
    }

    private static String payload(Credential restaurant, String total) {
        return """
                {"restaurant_id":"%s","total":%s,"delivery_lat":28.4744,"delivery_lng":77.504}
                """.formatted(restaurant.id(), total);
    }

    private static void assertError(Reply reply, int status, String code) {
        assertThat(reply.status()).isEqualTo(status);
        assertThat(reply.body().size()).isEqualTo(5);
        assertThat(reply.body().path("code").asString()).isEqualTo(code);
        assertThat(reply.body().path("status").asInt()).isEqualTo(status);
        assertThat(reply.body().path("violations").isArray()).isTrue();
    }

    private static JsonNode assertStatus(Reply reply, String target) {
        assertThat(reply.status()).isEqualTo(200);
        assertThat(reply.body().path("status").asString()).isEqualTo(target);
        return reply.body();
    }

    private Reply request(int serverPort, String method, String path, String token, String key, String body) {
        return send(requestBuilder(serverPort, method, path, token, key, body).build()).join();
    }

    private CompletableFuture<Reply> async(String method, String path, Credential actor, String key, String body) {
        return send(requestBuilder(port, method, path, actor.token(), key, body).build());
    }

    private static HttpRequest.Builder requestBuilder(int serverPort, String method, String path,
                                                       String token, String key, String body) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + serverPort + path))
                .timeout(Duration.ofSeconds(30));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        return request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
    }

    private CompletableFuture<Reply> send(HttpRequest request) {
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> new Reply(response, json.readTree(response.body())));
    }

    private static String signingKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return Base64.getEncoder().encodeToString(key);
    }

    private record Reply(HttpResponse<String> response, JsonNode body) {
        int status() {
            return response.statusCode();
        }
    }

    private record Credential(UUID id, String token) {
    }

    private record Actors(Credential customer, Credential otherCustomer, Credential restaurant,
                          Credential otherRestaurant, Credential rider) {
    }
}
