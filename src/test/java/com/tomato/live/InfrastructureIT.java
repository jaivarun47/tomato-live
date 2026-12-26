package com.tomato.live;

import com.jayway.jsonpath.JsonPath;
import com.tomato.live.testing.LocalContainers;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "tomato.payment.webhook-secret=")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class InfrastructureIT {

    @Container
    static final PostgreSQLContainer POSTGRES = LocalContainers.postgres();

    @Container
    static final GenericContainer<?> REDIS = LocalContainers.redis();

    @DynamicPropertySource
    static void registerDependencyConnections(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username", POSTGRES::getUsername);
        properties.add("spring.datasource.password", POSTGRES::getPassword);
        properties.add("spring.data.redis.host", REDIS::getHost);
        properties.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    EntityManagerFactory entityManagerFactory;

    @Autowired
    StringRedisTemplate redis;

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Test
    void appliesAndRecordsTheInitialMigration() {
        Boolean migrationSucceeded = jdbc.queryForObject("""
                SELECT success FROM tomato.flyway_schema_history
                WHERE version = '1' AND script = 'V1__initialize_tomato_schema.sql'
                """, Boolean.class);
        String schemaComment = jdbc.queryForObject("""
                SELECT obj_description(oid, 'pg_namespace')
                FROM pg_namespace WHERE nspname = 'tomato'
                """, String.class);
        assertThat(migrationSucceeded).isTrue();
        assertThat(schemaComment).isEqualTo("Tomato Live application schema");
    }

    @Test
    void initializesJpaInValidationModeAgainstPostgreSql() {
        assertThat(entityManagerFactory.getProperties())
                .containsEntry("hibernate.hbm2ddl.auto", "validate")
                .containsEntry("hibernate.default_schema", "tomato");
        try (EntityManager entityManager = entityManagerFactory.createEntityManager()) {
            assertThat(entityManager.createNativeQuery("SELECT current_database()").getSingleResult())
                    .isEqualTo(POSTGRES.getDatabaseName());
        }
    }

    @Test
    void writesAndReadsFromRedis() {
        String key = "tomato:infra:" + UUID.randomUUID();
        try {
            redis.opsForValue().set(key, "ok", Duration.ofMinutes(1));
            assertThat(redis.opsForValue().get(key)).isEqualTo("ok");
        } finally {
            redis.delete(key);
        }
    }

    @Test
    void exposesHealthAndDeploymentProbes() throws Exception {
        for (String path : new String[] {
                "/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness"
        }) {
            HttpResponse<String> response = get(URI.create(path));
            assertThat(response.statusCode()).as(path).isEqualTo(200);
            assertThat(JsonPath.<String>read(response.body(), "$.status")).as(path).isEqualTo("UP");
        }
    }

    @Test
    void servesSwaggerUiAtTheDocsEntryPointAndGeneratesOpenApi() throws Exception {
        HttpResponse<String> docs = get(URI.create("/docs"));
        assertThat(docs.statusCode()).isEqualTo(302);

        HttpResponse<String> swaggerUi = get(URI.create(docs.headers().firstValue("Location").orElseThrow()));
        assertThat(swaggerUi.statusCode()).isEqualTo(200);
        assertThat(swaggerUi.body()).contains("Swagger UI");

        HttpResponse<String> spec = get(URI.create("/v3/api-docs"));
        assertThat(spec.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<String>read(spec.body(), "$.openapi")).startsWith("3.");
        assertThat(JsonPath.<String>read(spec.body(), "$.info.title")).isEqualTo("Tomato Live API");
    }

    @Test
    void evaluationHookIsDisabledByDefault() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/eval/actors"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"riders":1,"restaurants":0,"customers":0,"near":{"lat":0,"lng":0},"rider_capacity":1}
                        """))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(JsonPath.<String>read(response.body(), "$.code")).isEqualTo("NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tomato.actors", Long.class)).isZero();
    }

    @Test
    void demoAdmissionAndMigrationAreDisabledByDefault() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/demo/sessions"))
                .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.noBody()).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT to_regnamespace('tomato_demo') IS NULL", Boolean.class)).isTrue();
    }

    @Test
    void unconfiguredWebhookFailsClosed() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/payments/webhook"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(JsonPath.<String>read(response.body(), "$.code")).isEqualTo("PAYMENT_WEBHOOK_UNCONFIGURED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tomato.verified_payments", Long.class)).isZero();
    }

    private HttpResponse<String> get(URI path) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + port).resolve(path);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
