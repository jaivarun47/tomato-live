package com.tomato.live;

import com.tomato.live.auth.AdminProvisioning;
import com.tomato.live.testing.LocalContainers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@Testcontainers
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = "tomato.eval.enabled=true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(Phase2IT.ProbeController.class)
class Phase2IT {

    private static final String EVAL = "/api/eval/actors";
    private static final String IDENTITY = "/api/test/identity";
    private static final String RIDER_ONLY = "/api/test/rider";
    private static final String ADMIN_ONLY = "/api/test/admin";
    private static final byte[] SIGNING_KEY = randomKey();
    private static final String ACTORS_REQUEST = """
            {"riders":100,"restaurants":10,"customers":50,"near":{"lat":28.4744,"lng":77.5040},"rider_capacity":2}
            """;

    @Container
    static final PostgreSQLContainer POSTGRES = LocalContainers.postgres();

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry properties) {
        // Recreate a database used by Phase 1 before Boot applies V2.
        Flyway phaseOne = Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .defaultSchema("tomato")
                .target("1")
                .load();
        assertThat(phaseOne.migrate().migrationsExecuted).isEqualTo(1);
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("tomato.auth.jwt-secret-base64", () -> Base64.getEncoder().encodeToString(SIGNING_KEY));
    }

    @LocalServerPort
    int port;

    @Autowired
    ObjectMapper json;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AdminProvisioning admins;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    void upgradesPhaseOneAndProvisionsTheExactContractAtEvaluationScale() throws Exception {
        HttpResponse<String> response = request("POST", EVAL, ACTORS_REQUEST, null);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        JsonNode body = json.readTree(response.body());
        assertThat(body.size()).isEqualTo(3);
        assertThat(body.path("riders").size()).isEqualTo(100);
        assertThat(body.path("restaurants").size()).isEqualTo(10);
        assertThat(body.path("customers").size()).isEqualTo(50);

        Set<UUID> ids = new HashSet<>();
        verifyActors(body.path("riders"), "RIDER", ids);
        verifyActors(body.path("restaurants"), "RESTAURANT", ids);
        verifyActors(body.path("customers"), "CUSTOMER", ids);
        assertThat(ids).hasSize(160);

        List<String> migrations = jdbc.queryForList("""
                SELECT version FROM tomato.flyway_schema_history
                WHERE version IS NOT NULL AND success ORDER BY installed_rank
                """, String.class);
        assertThat(migrations).containsExactly("1", "2", "3", "4", "5");

        String spec = request("GET", "/v3/api-docs", null, null).body();
        JsonNode openApi = json.readTree(spec);
        assertThat(openApi.path("paths").path(EVAL).path("post").path("responses").has("400")).isTrue();
        assertThat(openApi.at("/components/securitySchemes/bearerAuth/scheme").asString()).isEqualTo("bearer");
    }

    @Test
    void acceptsValidActorTokensAndEnforcesRoles() throws Exception {
        JsonNode actors = provisionSmallBatch();
        JsonNode rider = actors.path("riders").get(0);
        JsonNode customer = actors.path("customers").get(0);
        JsonNode restaurant = actors.path("restaurants").get(0);

        assertIdentity(rider.path("id").asString(), rider.path("token").asString(), "RIDER");
        assertIdentity(customer.path("id").asString(), customer.path("token").asString(), "CUSTOMER");
        assertIdentity(restaurant.path("id").asString(), restaurant.path("token").asString(), "RESTAURANT");

        assertThat(request("GET", RIDER_ONLY, null, rider.path("token").asString()).statusCode()).isEqualTo(200);
        assertError(request("GET", RIDER_ONLY, null, customer.path("token").asString()),
                403, "FORBIDDEN", RIDER_ONLY);
        assertError(request("GET", ADMIN_ONLY, null, restaurant.path("token").asString()),
                403, "FORBIDDEN", ADMIN_ONLY);
        assertError(request("GET", IDENTITY, null, null), 401, "UNAUTHORIZED", IDENTITY);
    }

    @Test
    void issuesAndRenewsAdminTokensThroughPrivilegedProvisioning() throws Exception {
        AdminProvisioning.Credentials created = admins.issue(null);
        AdminProvisioning.Credentials renewed = admins.issue(created.id());
        assertThat(renewed.id()).isEqualTo(created.id());
        assertIdentity(created.id().toString(), renewed.token(), "ADMIN");
        assertThat(request("GET", ADMIN_ONLY, null, renewed.token()).statusCode()).isEqualTo(200);
        assertError(request("GET", RIDER_ONLY, null, renewed.token()), 403, "FORBIDDEN", RIDER_ONLY);
        assertThat(jdbc.queryForObject("SELECT role FROM tomato.actors WHERE id = ?", String.class, created.id()))
                .isEqualTo("ADMIN");

        JsonNode rider = provisionSmallBatch().path("riders").get(0);
        UUID riderId = UUID.fromString(rider.path("id").asString());
        assertThatThrownBy(() -> admins.issue(riderId)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsExpiredMalformedWronglySignedAndInvalidClaimTokens() throws Exception {
        List<String> rejectedTokens = List.of(
                "not-a-jwt",
                signedToken(SIGNING_KEY, Instant.now().minusSeconds(60), "RIDER", "tomato-live-api"),
                signedToken(randomKey(), Instant.now().plusSeconds(60), "RIDER", "tomato-live-api"),
                signedToken(SIGNING_KEY, Instant.now().plusSeconds(60), "UNKNOWN", "tomato-live-api"),
                signedToken(SIGNING_KEY, Instant.now().plusSeconds(60), "RIDER", "elsewhere"));
        for (String token : rejectedTokens) {
            HttpResponse<String> response = request("GET", IDENTITY, null, token);
            assertError(response, 401, "UNAUTHORIZED", IDENTITY);
            assertThat(response.headers().firstValue("WWW-Authenticate")).contains("Bearer");
        }
    }

    @ParameterizedTest
    @CsvSource({
            "'{\"riders\":-1,\"restaurants\":0,\"customers\":0,\"near\":{\"lat\":0,\"lng\":0},\"rider_capacity\":1}', riders",
            "'{\"riders\":1001,\"restaurants\":0,\"customers\":0,\"near\":{\"lat\":0,\"lng\":0},\"rider_capacity\":1}', riders",
            "'{\"riders\":1,\"restaurants\":0,\"customers\":0,\"near\":{\"lat\":90.1,\"lng\":0},\"rider_capacity\":1}', near.lat",
            "'{\"riders\":1,\"restaurants\":0,\"customers\":0,\"near\":{\"lat\":0,\"lng\":-181},\"rider_capacity\":1}', near.lng",
            "'{\"riders\":1,\"restaurants\":0,\"customers\":0,\"near\":{\"lat\":0,\"lng\":0},\"rider_capacity\":0}', rider_capacity",
            "'{\"riders\":1,\"restaurants\":0,\"near\":{\"lat\":0,\"lng\":0},\"rider_capacity\":1}', customers",
            "'{\"riders\":1,\"restaurants\":0,\"customers\":0,\"near\":null,\"rider_capacity\":1}', near"
    })
    void rejectsInvalidFields(String body, String field) throws Exception {
        long before = actorCount();
        HttpResponse<String> response = request("POST", EVAL, body, null);
        assertError(response, 400, "VALIDATION_FAILED", EVAL);
        assertThat(json.readTree(response.body()).path("violations").get(0).path("field").asString()).isEqualTo(field);
        assertThat(actorCount()).isEqualTo(before);
    }

    @Test
    void rejectsMalformedAndIncorrectlyTypedJson() throws Exception {
        for (String input : List.of("{", "{\"riders\":[]}", "{\"riders\":1.5}", "{\"riders\":\"1\"}", ACTORS_REQUEST + "{}")) {
            assertError(request("POST", EVAL, input, null), 400, "MALFORMED_JSON", EVAL);
        }
    }

    @Test
    void supportsZeroCountsAndCoordinatesAtTheBoundary() throws Exception {
        HttpResponse<String> response = request("POST", EVAL, """
                {"riders":1,"restaurants":1,"customers":0,"near":{"lat":90,"lng":-180},"rider_capacity":1}
                """, null);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode body = json.readTree(response.body());
        assertThat(body.path("customers").size()).isZero();
        UUID id = UUID.fromString(body.path("restaurants").get(0).path("id").asString());
        Map<String, Object> actor = jdbc.queryForMap("SELECT latitude, longitude FROM tomato.actors WHERE id = ?", id);
        assertThat((Double) actor.get("latitude")).isBetween(89.99975, 90.0);
        assertThat((Double) actor.get("longitude")).isBetween(-180.0, -179.99975);
    }

    private void verifyActors(JsonNode group, String expectedRole, Set<UUID> ids) {
        for (JsonNode actor : group) {
            UUID id = UUID.fromString(actor.path("id").asString());
            assertThat(ids.add(id)).isTrue();
            assertThat(actor.path("token").asString()).isNotBlank();
            Map<String, Object> row = jdbc.queryForMap("""
                    SELECT role, capacity, latitude, longitude FROM tomato.actors WHERE id = ?
                    """, id);
            assertThat(row.get("role")).isEqualTo(expectedRole);
            if (expectedRole.equals("RIDER")) {
                assertThat(actor.size()).isEqualTo(3);
                assertThat(actor.path("capacity").asInt()).isEqualTo(2);
                assertThat(row.get("capacity")).isEqualTo(2);
            } else {
                assertThat(actor.size()).isEqualTo(2);
                assertThat(row.get("capacity")).isNull();
            }

            if (expectedRole.equals("CUSTOMER")) {
                assertThat(row.get("latitude")).isNull();
                assertThat(row.get("longitude")).isNull();
            } else {
                assertThat((Double) row.get("latitude")).isBetween(28.47415, 28.47465);
                assertThat((Double) row.get("longitude")).isBetween(77.50375, 77.50425);
            }
        }
    }

    private JsonNode provisionSmallBatch() throws Exception {
        HttpResponse<String> response = request("POST", EVAL, """
                {"riders":1,"restaurants":1,"customers":1,"near":{"lat":28.5,"lng":77.5},"rider_capacity":2}
                """, null);
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body());
    }

    private long actorCount() {
        return jdbc.queryForObject("SELECT count(*) FROM tomato.actors", Long.class);
    }

    private void assertIdentity(String id, String token, String role) throws Exception {
        HttpResponse<String> response = request("GET", IDENTITY, null, token);
        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode identity = json.readTree(response.body());
        assertThat(identity.path("id").asString()).isEqualTo(id);
        assertThat(identity.path("role").asString()).isEqualTo(role);
    }

    private void assertError(HttpResponse<String> response, int status, String code, String path) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
        JsonNode body = json.readTree(response.body());
        assertThat(body.size()).isEqualTo(5);
        assertThat(body.path("status").asInt()).isEqualTo(status);
        assertThat(body.path("code").asString()).isEqualTo(code);
        assertThat(body.path("message").asString()).isNotBlank();
        assertThat(body.path("path").asString()).isEqualTo(path);
        assertThat(body.path("violations").isArray()).isTrue();
    }

    private HttpResponse<String> request(String method, String path, String body, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            request.header("Content-Type", "application/json");
        }
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String signedToken(byte[] key, Instant expiration, String role, String audience) {
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer("tomato-live")
                .audience(List.of(audience))
                .subject(UUID.randomUUID().toString())
                .issuedAt(Instant.now().minusSeconds(120))
                .expiresAt(expiration)
                .claim("role", role)
                .build();
        return NimbusJwtEncoder.withSecretKey(new SecretKeySpec(key, "HmacSHA256")).build()
                .encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    private static byte[] randomKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return key;
    }

    @TestComponent
    @RestController
    static class ProbeController {

        @GetMapping(IDENTITY)
        Map<String, String> identity(@AuthenticationPrincipal Jwt actor) {
            return Map.of("id", actor.getSubject(), "role", actor.getClaimAsString("role"));
        }

        @GetMapping(RIDER_ONLY)
        @PreAuthorize("hasRole('RIDER')")
        String rider() {
            return "rider";
        }

        @GetMapping(ADMIN_ONLY)
        @PreAuthorize("hasRole('ADMIN')")
        String admin() {
            return "admin";
        }
    }
}
