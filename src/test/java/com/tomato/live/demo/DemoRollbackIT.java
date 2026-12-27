package com.tomato.live.demo;

import com.tomato.live.testing.LocalContainers;
import com.tomato.live.testing.TestWebhook;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@EnabledIfSystemProperty(named = "phase102.baseline.jar", matches = ".+")
class DemoRollbackIT {
    private static final String INVITATION = DemoHttp.key();
    private static final String LEGACY_KEY = DemoHttp.key();
    private static final String DEMO_KEY = DemoHttp.key();
    private static final String DEMO_PAYMENT_KEY = DemoHttp.key();

    @Container
    static final PostgreSQLContainer POSTGRES = LocalContainers.postgres();
    @Container
    static final GenericContainer<?> REDIS = LocalContainers.redis();

    @Test
    void exactBaselineRunsLegacyWorkflowAndNewBinaryRecoversRetainedDemoWork() throws Exception {
        Path baseline = Path.of(System.getProperty("phase102.baseline.jar")).toAbsolutePath();
        Path candidate = Path.of("target", "tomato-live-0.1.0-SNAPSHOT.jar").toAbsolutePath();
        assertThat(baseline).isRegularFile();
        assertThat(candidate).isRegularFile();
        assertThat(Files.mismatch(baseline, candidate)).isNotNegative();
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        DemoHttp.Session session;
        UUID pending;
        UUID retainedRun;
        UUID interruptedRun;
        List<String> versions;
        List<Map<String, Object>> snapshot;
        String retainedReport;
        List<Map<String, Object>> interruptedOrders;
        try (Backend running = start(candidate, "candidate-before-rollback", true, false)) {
            DemoHttp api = running.api();
            session = api.demo(INVITATION);
            pending = api.place(session.members());
            api.pay(session, pending).expect(200);
            api.status(session.members(), pending, "ACCEPTED").expect(200);
            api.status(session.members(), pending, "READY").expect(200);
            api.ping(session.members());
            versions = history(jdbc);
            assertThat(versions).containsExactly("1", "2", "3");
            snapshot = records(jdbc, pending);
            assertThat(snapshot).hasSize(1);
            assertThat(snapshot.getFirst().get("status")).isEqualTo("READY");

            retainedRun = startSimulation(api, session);
            await().atMost(Duration.ofSeconds(15)).until(() -> simulationOrders(jdbc, retainedRun).size() > 0);
            api.post("/api/demo/simulations/" + retainedRun + "/cancel", session.admin(), "{}").expect(200);
            await().atMost(Duration.ofSeconds(15)).until(() -> cleaned(jdbc, retainedRun));
            retainedReport = report(jdbc, retainedRun);
            assertThat(retainedReport).contains("CANCELLED");

            interruptedRun = startSimulation(api, session);
            await().atMost(Duration.ofSeconds(15)).until(() -> jdbc.queryForObject(
                    "SELECT count(*) FROM tomato_demo.dispatch_jobs WHERE scope_id = ?", Integer.class, interruptedRun) > 0);
            running.process().destroyForcibly();
            assertThat(running.process().waitFor(10, TimeUnit.SECONDS)).isTrue();
            interruptedOrders = simulationOrders(jdbc, interruptedRun);
            assertThat(interruptedOrders).isNotEmpty();
        }

        try (Backend running = start(baseline, "baseline-898cd62", false, true)) {
            DemoHttp api = running.api();
            var legacy = api.legacy();
            UUID order = api.place(legacy);
            api.get("/api/orders/" + pending, legacy.customer().token()).expect(404);
            api.get("/api/orders/" + pending, session.members().customer().token()).expect(401);
            api.externalPayment(pending).expect(404);
            api.status(legacy, order, "ACCEPTED").expect(409);
            api.externalPayment(order).expect(200);
            api.status(legacy, order, "ACCEPTED").expect(200);
            api.status(legacy, order, "READY").expect(200);
            api.ping(legacy);
            UUID offer = api.awaitOffer(legacy, order);
            api.accept(legacy, offer).expect(200);
            assertThat(jdbc.queryForObject("SELECT rider_id FROM tomato.dispatch_offers WHERE order_id = ?",
                    UUID.class, order)).isEqualTo(legacy.rider().id());
            assertThat(records(jdbc, pending)).isEqualTo(snapshot);
            assertThat(simulationOrders(jdbc, interruptedRun)).isEqualTo(interruptedOrders);
            assertThat(report(jdbc, retainedRun)).isEqualTo(retainedReport);
            assertThat(report(jdbc, interruptedRun)).isNull();
            assertThat(history(jdbc)).isEqualTo(versions);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM tomato_demo.dispatch_offers", Integer.class)).isZero();
            assertThat(jdbc.queryForList("SELECT version FROM tomato.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank",
                    String.class)).containsExactly("1", "2", "3", "4", "5");
        }

        try (Backend running = start(candidate, "candidate-restored", true, true)) {
            DemoHttp api = running.api();
            api.ping(session.members());
            api.accept(session.members(), api.awaitOffer(session.members(), pending)).expect(200);
            assertThat(api.get("/api/demo/orders/" + pending, session.members().customer().token()).expect(200)
                    .json().path("rider_id").asString()).isEqualTo(session.members().rider().id().toString());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM tomato_demo.dispatch_jobs WHERE order_id = ?",
                    Integer.class, pending)).isZero();
            assertThat(history(jdbc)).isEqualTo(versions);
            await().atMost(Duration.ofSeconds(40)).until(() -> cleaned(jdbc, interruptedRun));
            assertThat(report(jdbc, interruptedRun)).contains("INTERRUPTED", "WORKER_LEASE_EXPIRED");
            assertThat(simulationOrders(jdbc, interruptedRun)).isEmpty();
            assertThat(report(jdbc, retainedRun)).isEqualTo(retainedReport);
        }
    }

    private static UUID startSimulation(DemoHttp api, DemoHttp.Session session) {
        return api.post("/api/demo/simulations", session.admin(), """
                {"profile":"SMOKE","requestId":"%s","aiRequested":false}
                """.formatted(UUID.randomUUID())).expect(202).id();
    }

    private static boolean cleaned(JdbcTemplate jdbc, UUID run) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT cleaned_at IS NOT NULL FROM tomato_demo.simulation_runs WHERE id = ?", Boolean.class, run));
    }

    private static String report(JdbcTemplate jdbc, UUID run) {
        return jdbc.queryForObject("SELECT report::text FROM tomato_demo.simulation_runs WHERE id = ?", String.class, run);
    }

    private static List<Map<String, Object>> simulationOrders(JdbcTemplate jdbc, UUID run) {
        return jdbc.queryForList("""
                SELECT o.id, o.status, o.updated_at, p.event_id, p.amount, j.due_at
                FROM tomato_demo.orders o
                LEFT JOIN tomato_demo.verified_payments p ON p.order_id = o.id AND p.scope_id = o.scope_id
                LEFT JOIN tomato_demo.dispatch_jobs j ON j.order_id = o.id AND j.scope_id = o.scope_id
                WHERE o.scope_id = ? ORDER BY o.id
                """, run);
    }

    private static List<String> history(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT version FROM tomato_demo.flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank",
                String.class);
    }

    private static List<Map<String, Object>> records(JdbcTemplate jdbc, UUID pending) {
        return jdbc.queryForList("""
                SELECT o.id, o.scope_id, o.status, o.updated_at, p.event_id, p.amount, p.verified_at, j.due_at, j.retry_round
                FROM tomato_demo.orders o
                JOIN tomato_demo.verified_payments p ON p.order_id = o.id
                JOIN tomato_demo.dispatch_jobs j ON j.order_id = o.id WHERE o.id = ?
                """, pending);
    }

    private static Backend start(Path jar, String label, boolean demo, boolean worker) throws Exception {
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        Path log = Path.of("target", "phase10.2c", label + ".log");
        Files.createDirectories(log.getParent());
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var builder = new ProcessBuilder(java, "-Xmx256m", "-jar", jar.toString());
        builder.redirectErrorStream(true).redirectOutput(log.toFile());
        var env = builder.environment();
        env.put("PORT", Integer.toString(port));
        env.put("SERVER_ADDRESS", "127.0.0.1");
        env.put("SPRING_DATASOURCE_URL", POSTGRES.getJdbcUrl());
        env.put("SPRING_DATASOURCE_USERNAME", POSTGRES.getUsername());
        env.put("SPRING_DATASOURCE_PASSWORD", POSTGRES.getPassword());
        env.put("SPRING_DATA_REDIS_HOST", REDIS.getHost());
        env.put("SPRING_DATA_REDIS_PORT", REDIS.getMappedPort(6379).toString());
        env.put("TOMATO_EVAL_ENABLED", "true");
        env.put("TOMATO_AUTH_JWT_SECRET_BASE64", LEGACY_KEY);
        env.put("TOMATO_PAYMENT_WEBHOOK_SECRET", TestWebhook.SECRET);
        env.put("TOMATO_DEMO_ENABLED", Boolean.toString(demo));
        env.put("TOMATO_DEMO_ADMISSION_ENABLED", Boolean.toString(demo));
        env.put("TOMATO_DEMO_SIMULATOR_ENABLED", Boolean.toString(demo));
        env.put("TOMATO_DEMO_ADMISSION_CODE", INVITATION);
        env.put("TOMATO_DEMO_JWT_SECRET_BASE64", DEMO_KEY);
        env.put("TOMATO_DEMO_PAYMENT_SECRET", DEMO_PAYMENT_KEY);
        env.put("TOMATO_DISPATCH_WORKER_ENABLED", Boolean.toString(worker));
        env.put("TOMATO_RIDER_HEARTBEAT_TIMEOUT_SECONDS", "120");
        env.put("TOMATO_SUPPORT_AI_ENABLED", "false");
        env.remove("TOMATO_SUPPORT_AI_API_KEY");
        Backend backend = new Backend(builder.start(), new DemoHttp(port));
        try {
            await().atMost(Duration.ofSeconds(45)).ignoreException(IllegalStateException.class).until(() -> {
                assertThat(backend.process().isAlive()).as("Backend %s stayed alive", label).isTrue();
                var response = backend.api().get("/actuator/health/readiness", null);
                return response.code() == 200 && "UP".equals(response.json().path("status").asString());
            });
            return backend;
        } catch (RuntimeException | AssertionError ex) {
            backend.close();
            throw ex;
        }
    }

    private record Backend(Process process, DemoHttp api) implements AutoCloseable {
        @Override
        public void close() throws InterruptedException {
            if (!process.isAlive()) {
                return;
            }
            process.destroy();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            }
        }
    }
}
