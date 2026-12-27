package com.tomato.live.simulation;

import com.tomato.live.demo.DemoHttp;
import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.rider.RiderLocations;
import com.tomato.live.testing.LocalContainers;
import com.tomato.live.testing.TestWebhook;
import com.tomato.live.web.ApiException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@Testcontainers
@SpringBootTest(webEnvironment = RANDOM_PORT, properties = {
        "tomato.eval.enabled=true", "tomato.demo.enabled=true", "tomato.demo.admission-enabled=true",
        "tomato.demo.simulator-enabled=true", "tomato.demo.max-active-sessions=24",
        "tomato.support.ai.enabled=false", "spring.data.redis.timeout=650ms"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SimulationIT {
    private static final String PATH = "/api/demo/simulations";
    private static final String INVITATION = DemoHttp.key();
    private static final String KEY = DemoHttp.key();
    private static final String DEMO_KEY = DemoHttp.key();
    private static final String PAYMENT_KEY = DemoHttp.key();

    @Container static final PostgreSQLContainer POSTGRES = LocalContainers.postgres();
    @Container static final GenericContainer<?> REDIS = LocalContainers.redis();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("tomato.auth.jwt-secret-base64", () -> KEY);
        registry.add("tomato.payment.webhook-secret", () -> TestWebhook.SECRET);
        registry.add("tomato.demo.jwt-secret-base64", () -> DEMO_KEY);
        registry.add("tomato.demo.admission-code", () -> INVITATION);
        registry.add("tomato.demo.payment-secret", () -> PAYMENT_KEY);
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired RiderLocations locations;
    @Autowired SimulationRuns runs;
    @Autowired SimulationAudit audit;
    @Autowired ObjectMapper json;
    DemoHttp api;

    @BeforeEach
    void connect() {
        api = new DemoHttp(port);
    }

    @Test
    void smokeUsesRealLifecycleAndGlobalDisabledProviderWins() throws Exception {
        var session = api.demo(INVITATION);
        var config = api.get(PATH, session.admin()).expect(200).json();
        assertThat(config.path("profiles").size()).isEqualTo(4);
        assertThat(config.path("globalAiEnabled").asBoolean()).isFalse();
        UUID id = start(session, "SMOKE", true);
        JsonNode finalRun = cleaned(session, id);
        qualify(finalRun, 8, "smoke");
        assertThat(finalRun.path("aiRequested").asBoolean()).isTrue();
        assertThat(finalRun.path("report").path("lastCheckpoint").path("aiResponses").asInt(-1)).isZero();
        assertThat(finalRun.path("report").path("lastCheckpoint").path("fallbackResponses").asInt(-1)).isEqualTo(3);
        assertThat(api.post(PATH + "/" + id + "/cancel", session.admin(), "{}").expect(200)
                .json().path("state").asString()).isEqualTo("COMPLETED");
    }

    @Test
    void concurrentAdmissionOwnerIsolationCancellationAndInterruptedCleanup() throws Exception {
        var a = api.demo(INVITATION);
        var b = api.demo(INVITATION);
        var legacy = api.legacy();
        UUID manualA = api.place(a.members());
        UUID manualB = api.place(b.members());
        UUID legacyOrder = api.place(legacy);
        api.ping(a.members());
        api.ping(legacy);

        String requestA = startBody("SMOKE", false, UUID.randomUUID());
        String requestB = startBody("SMOKE", false, UUID.randomUUID());
        var first = CompletableFuture.supplyAsync(() -> api.post(PATH, a.admin(), requestA));
        var second = CompletableFuture.supplyAsync(() -> api.post(PATH, b.admin(), requestB));
        DemoHttp.Reply resultA = first.join();
        DemoHttp.Reply resultB = second.join();
        assertThat(new int[]{resultA.code(), resultB.code()}).containsExactlyInAnyOrder(202, 409);
        var owner = resultA.code() == 202 ? a : b;
        var stranger = resultA.code() == 202 ? b : a;
        UUID id = (resultA.code() == 202 ? resultA : resultB).id();
        assertThat(api.post(PATH, owner.admin(), resultA.code() == 202 ? requestA : requestB).expect(202).id()).isEqualTo(id);
        api.get(PATH + "/" + id, stranger.admin()).expect(404);
        api.post(PATH + "/" + id + "/cancel", stranger.admin(), "{}").expect(404);
        api.get(PATH, owner.members().customer().token()).expect(403);
        api.get(PATH, legacy.customer().token()).expect(401);

        await().atMost(Duration.ofSeconds(18)).until(() -> count("dispatch_offers", id) > 0);
        var simulated = jdbc.queryForList("SELECT id FROM tomato_demo.actors WHERE scope_id = ? AND role = 'RIDER'", UUID.class, id);
        var worker = jdbc.queryForObject("SELECT worker_id FROM tomato_demo.simulation_runs WHERE id = ?", UUID.class, id);
        var stale = new SimulationRuns.Lease(id, owner.id(), worker, Instant.now().plusSeconds(60), SimulationProfile.SMOKE);
        UUID simOrder = jdbc.queryForObject("SELECT id FROM tomato_demo.orders WHERE scope_id = ? LIMIT 1", UUID.class, id);
        api.get("/api/demo/orders/" + simOrder, a.members().customer().token()).expect(404);

        jdbc.execute("""
                CREATE TABLE simulation_cleanup_hold (
                    scope_id uuid PRIMARY KEY REFERENCES tomato_demo.execution_scopes(id))
                """);
        jdbc.update("INSERT INTO simulation_cleanup_hold(scope_id) VALUES (?)", id);
        var docker = DockerClientFactory.instance().client();
        docker.pauseContainerCmd(REDIS.getContainerId()).exec();
        try {
            api.post(PATH + "/" + id + "/cancel", owner.admin(), "{}").expect(200);
            api.post(PATH + "/" + id + "/cancel", owner.admin(), "{}").expect(200);
            assertThatThrownBy(() -> runs.command(stale, () -> { throw new AssertionError("Obsolete worker ran."); }))
                    .isInstanceOf(SimulationRuns.Fenced.class);
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                JsonNode run = run(owner, id);
                assertThat(run.path("state").asString()).isEqualTo("CANCELLED");
                assertThat(run.path("cleanupAttempts").asInt()).isPositive();
                assertThat(run.path("cleanedAt").isNull()).isTrue();
                assertThat(run.path("report").path("counts").path("submitted").asInt()).isPositive();
                assertThat(count("orders", id)).isPositive();
            });
            assertThat(api.post(PATH, stranger.admin(), startBody("SMOKE", false, UUID.randomUUID()))
                    .expect(409).json().path("code").asString()).isEqualTo("SIMULATION_BUSY");
        } finally {
            docker.unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
        try {
            await().atMost(Duration.ofSeconds(18)).untilAsserted(() -> {
                // An injected SQL failure follows successful Redis cleanup. The SQL graph must roll back intact.
                verifyKeys(id, simulated);
                assertThat(run(owner, id).path("cleanedAt").isNull()).isTrue();
                assertThat(run(owner, id).path("cleanupAttempts").asInt()).isGreaterThanOrEqualTo(2);
                assertThat(count("orders", id)).isPositive();
            });
        } finally {
            jdbc.update("DELETE FROM simulation_cleanup_hold WHERE scope_id = ?", id);
        }
        JsonNode cancelled = cleaned(owner, id);
        write("cancelled", cancelled);
        assertThat(cancelled.path("state").asString()).isEqualTo("CANCELLED");
        assertThat(cancelled.path("cleanupAttempts").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(cancelled.path("report").path("counts").path("delivered").asInt()).isLessThan(8);
        cleanSql(id);
        verifyKeys(id, simulated);
        audit.cleanup(id);
        assertThat(run(owner, id).path("report")).isEqualTo(cancelled.path("report"));
        assertThatThrownBy(() -> locations.updateSimulation(ExecutionScope.demo(id), simulated.getFirst(), 28.4744, 77.504))
                .isInstanceOf(ApiException.class);
        verifyKeys(id, simulated);

        api.get("/api/demo/orders/" + manualA, a.members().customer().token()).expect(200);
        api.get("/api/demo/orders/" + manualB, b.members().customer().token()).expect(200);
        api.get("/api/orders/" + legacyOrder, legacy.customer().token()).expect(200);
        assertThat(redis.hasKey("tomato:rider:{locations}:geo")).isTrue();
        UUID manualScope = jdbc.queryForObject("SELECT scope_id FROM tomato_demo.orders WHERE id = ?", UUID.class, manualA);
        assertThat(redis.hasKey(ExecutionScope.demo(manualScope).redisPrefix() + "last:" + a.members().rider().id())).isTrue();
    }

    @Test
    void expirationFencesRunAndRetainsPartialReportWithoutLeakingIt() throws Exception {
        var session = api.demo(INVITATION);
        UUID id = start(session, "SMOKE", false);
        await().atMost(Duration.ofSeconds(12)).until(() -> count("orders", id) > 0);
        jdbc.update("""
                UPDATE tomato_demo.demo_sessions SET created_at = clock_timestamp() - interval '10 seconds',
                    expires_at = clock_timestamp() - interval '1 second' WHERE id = ?
                """, session.id());
        api.get(PATH + "/" + id, session.admin()).expect(401);
        await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.queryForObject(
                "SELECT cleaned_at IS NOT NULL FROM tomato_demo.simulation_runs WHERE id = ?", Boolean.class, id));
        var retained = json.readTree(jdbc.queryForObject(
                "SELECT report::text FROM tomato_demo.simulation_runs WHERE id = ?", String.class, id));
        assertThat(retained.path("state").asString()).isEqualTo("CANCELLED");
        assertThat(retained.path("reason").asString()).isEqualTo("SESSION_EXPIRED");
        assertThat(retained.path("counts").path("submitted").asInt()).isPositive();
        api.get(PATH + "/" + id, api.demo(INVITATION).admin()).expect(404);
        cleanSql(id);
    }

    @Test
    void repeatedCancellationAtCompletionKeepsOneAuditedTerminalDecision() {
        var session = api.demo(INVITATION);
        UUID id = start(session, "SMOKE", false);
        await().atMost(Duration.ofSeconds(155)).pollInterval(Duration.ofMillis(120)).until(() ->
                jdbc.queryForObject("""
                        SELECT report IS NOT NULL OR (SELECT count(*) FROM tomato_demo.orders
                            WHERE scope_id = r.id AND status = 'DELIVERED') = 8
                        FROM tomato_demo.simulation_runs r WHERE id = ?
                        """, Boolean.class, id));
        var first = CompletableFuture.supplyAsync(() -> api.post(PATH + "/" + id + "/cancel", session.admin(), "{}"));
        var second = CompletableFuture.supplyAsync(() -> api.post(PATH + "/" + id + "/cancel", session.admin(), "{}"));
        first.join().expect(200);
        second.join().expect(200);
        JsonNode terminal = cleaned(session, id);
        assertThat(terminal.path("state").asString()).isIn("COMPLETED", "CANCELLED");
        assertThat(terminal.path("report").path("state").asString()).isEqualTo(terminal.path("state").asString());
        assertThat(terminal.path("report").path("counts").path("delivered").asInt()).isEqualTo(8);
        assertThat(api.post(PATH + "/" + id + "/cancel", session.admin(), "{}").expect(200)
                .json().path("report")).isEqualTo(terminal.path("report"));
        cleanSql(id);
    }

    @Test
    @EnabledIfSystemProperty(named = "phase102.qualify.load", matches = "true")
    void g2AndEvaluationQualifyOnDisposableStores() throws Exception {
        var session = api.demo(INVITATION);
        qualify(cleaned(session, start(session, "G2", false)), 200, "g2");
        qualify(cleaned(session, start(session, "EVALUATION", false)), 300, "evaluation");
    }

    private void qualify(JsonNode run, int total, String label) throws Exception {
        write(label, run);
        assertThat(run.path("state").asString()).isEqualTo("COMPLETED");
        JsonNode report = run.path("report");
        for (String stage : new String[]{"submitted", "paid", "ready", "assigned", "pickedUp", "delivered"}) {
            assertThat(report.path("counts").path(stage).asInt(-1)).as(stage).isEqualTo(total);
        }
        for (String metric : new String[]{"duplicateAssignments", "duplicatePayments", "historicalCapacityViolations", "invalidPaymentAmounts"}) {
            assertThat(report.path(metric).asInt(-1)).as(metric).isZero();
        }
        assertThat(report.path("peakHistoricalOccupancy").asInt()).isBetween(1, 2);
        assertThat(report.path("counts").path("outstandingJobs").asInt(-1)).isZero();
        assertThat(report.path("counts").path("activeReservations").asInt(-1)).isZero();
        var progress = report.path("lastCheckpoint");
        assertThat(progress.path("unexpectedFailures").asInt(-1)).isZero();
        assertThat(progress.path("streamsOpened").asInt()).isEqualTo(4);
        assertThat(progress.path("terminalClosures").asInt()).isEqualTo(4);
        assertThat(progress.path("ssePropagation").path("samples").asInt()).isPositive();
        assertThat(progress.path("offerDiscovery").path("samples").asInt()).isEqualTo(total);
        assertThat(progress.path("assignment").path("samples").asInt()).isEqualTo(total);
        assertThat(progress.path("completion").path("samples").asInt()).isEqualTo(total);
        cleanSql(UUID.fromString(run.path("id").asString()));
    }

    private void verifyKeys(UUID id, java.util.List<UUID> riders) {
        var scope = ExecutionScope.demo(id);
        var keys = RiderLocations.ownedKeys(scope, riders);
        keys.add(scope.redisPrefix() + "ready");
        assertThat(redis.countExistingKeys(keys)).isZero();
        assertThat(redis.opsForValue().get(scope.simulationPermitKey())).isEqualTo("closed");
    }

    private void cleanSql(UUID id) {
        for (String table : new String[]{"actors", "orders", "verified_payments", "dispatch_offers", "dispatch_jobs"}) {
            assertThat(count(table, id)).as(table).isZero();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tomato_demo.execution_scopes WHERE id = ?", Integer.class, id)).isZero();
    }

    private int count(String table, UUID id) {
        return jdbc.queryForObject("SELECT count(*) FROM tomato_demo." + table + " WHERE scope_id = ?", Integer.class, id);
    }

    private static String startBody(String profile, boolean ai, UUID request) {
        return """
                {"profile":"%s","requestId":"%s","aiRequested":%s}
                """.formatted(profile, request, ai);
    }

    private UUID start(DemoHttp.Session session, String profile, boolean ai) {
        return api.post(PATH, session.admin(), startBody(profile, ai, UUID.randomUUID())).expect(202).id();
    }

    private JsonNode run(DemoHttp.Session session, UUID id) {
        return api.get(PATH + "/" + id, session.admin()).expect(200).json();
    }

    private JsonNode cleaned(DemoHttp.Session session, UUID id) {
        return await().atMost(Duration.ofSeconds(380)).pollInterval(Duration.ofSeconds(1)).until(() -> run(session, id),
                run -> run.path("cleanedAt").isString());
    }

    private void write(String label, JsonNode run) throws Exception {
        Path directory = Files.createDirectories(Path.of("target", "phase10.2c"));
        Files.writeString(directory.resolve(label + ".json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(run));
    }
}
