package com.tomato.live;

import com.jayway.jsonpath.JsonPath;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class InfrastructureIT {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17-alpine");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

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

    private HttpResponse<String> get(URI path) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + port).resolve(path);
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
