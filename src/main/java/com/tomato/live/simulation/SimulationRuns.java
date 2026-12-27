package com.tomato.live.simulation;

import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.web.ApiException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Repository
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class SimulationRuns {
    private static final int REPORTS_PER_SESSION = 20;
    private static final int LEASE_SECONDS = 30;

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    SimulationRuns(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(timeout = 8)
    public Run start(UUID session, UUID request, SimulationProfile profile, boolean ai) {
        // Serialize starts across processes. The partial unique index is the final admission guard.
        jdbc.sql("SELECT singleton FROM tomato_demo.admission FOR UPDATE").query(Boolean.class).single();
        var prior = jdbc.sql("""
                SELECT * FROM tomato_demo.simulation_runs WHERE session_id = :session AND request_id = :request
                """).param("session", session).param("request", request).query(this::map).optional();
        if (prior.isPresent()) {
            Run run = prior.get();
            if (!run.profile().equals(profile.configuration) || run.aiRequested() != ai) {
                throw conflict("SIMULATION_REQUEST_CONFLICT", "This request already used a different workload configuration.");
            }
            return run;
        }
        if (slotOccupied()) {
            throw conflict("SIMULATION_BUSY", "A simulation is running or awaiting verified cleanup.");
        }
        int retained = jdbc.sql("SELECT count(*) FROM tomato_demo.simulation_runs WHERE session_id = :session")
                .param("session", session).query(Integer.class).single();
        if (retained >= REPORTS_PER_SESSION) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "SIMULATION_REPORT_LIMIT",
                    "This session has reached its retained run limit.");
        }
        UUID id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO tomato_demo.simulation_runs
                    (id, session_id, request_id, profile, ai_requested, state, deadline)
                SELECT :id, id, :request, :profile, :ai, 'QUEUED',
                    LEAST(expires_at, clock_timestamp() + :seconds * interval '1 second')
                FROM tomato_demo.demo_sessions WHERE id = :session AND expires_at > clock_timestamp()
                """).param("id", id).param("session", session).param("request", request).param("profile", profile.name())
                .param("ai", ai).param("seconds", SimulationProfile.DEADLINE_SECONDS).update();
        if (inserted != 1) {
            throw new ApiException(HttpStatus.FORBIDDEN, "DEMO_SESSION_INACTIVE", "The demo session has expired.");
        }
        jdbc.sql("""
                INSERT INTO tomato_demo.execution_scopes(id, session_id, simulation_run_id, order_limit)
                VALUES (:id, :session, :id, :limit)
                """).param("id", id).param("session", session).param("limit", profile.configuration.orders()).update();
        return owned(session, id);
    }

    boolean slotOccupied() {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM tomato_demo.simulation_runs WHERE cleaned_at IS NULL)")
                .query(Boolean.class).single();
    }

    List<Summary> summaries(UUID session) {
        return jdbc.sql("""
                SELECT id, profile, state, cleaned_at IS NOT NULL AS cleaned
                FROM tomato_demo.simulation_runs WHERE session_id = :session ORDER BY created_at DESC
                """).param("session", session).query((row, index) -> new Summary(row.getObject("id", UUID.class),
                row.getString("profile"), row.getString("state"), row.getBoolean("cleaned"))).list();
    }

    Run owned(UUID session, UUID id) {
        return jdbc.sql("SELECT * FROM tomato_demo.simulation_runs WHERE session_id = :session AND id = :id")
                .param("session", session).param("id", id).query(this::map).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SIMULATION_NOT_FOUND", "This run was not found."));
    }

    @Transactional(timeout = 8)
    public Run cancel(UUID session, UUID id) {
        jdbc.sql("""
                UPDATE tomato_demo.simulation_runs SET state = 'CANCELLING', terminal_state = 'CANCELLED',
                    reason = 'CANCEL_REQUESTED', worker_id = NULL, lease_until = NULL
                WHERE id = :id AND session_id = :session AND state IN ('QUEUED', 'RUNNING')
                """).param("id", id).param("session", session).update();
        return owned(session, id);
    }

    @Transactional(timeout = 8)
    public Optional<Lease> claim() {
        UUID worker = UUID.randomUUID();
        return jdbc.sql("""
                UPDATE tomato_demo.simulation_runs
                SET state = 'RUNNING', worker_id = :worker, started_at = clock_timestamp(),
                    lease_until = clock_timestamp() + :seconds * interval '1 second'
                WHERE state = 'QUEUED' AND deadline > clock_timestamp()
                RETURNING id, session_id, deadline, profile
                """).param("worker", worker).param("seconds", LEASE_SECONDS)
                .query((row, n) -> new Lease(row.getObject("id", UUID.class), row.getObject("session_id", UUID.class),
                        worker, time(row, "deadline"), SimulationProfile.valueOf(row.getString("profile"))))
                .optional();
    }

    @Transactional(timeout = 8)
    public <T> T command(Lease lease, Supplier<T> operation) {
        if (jdbc.sql("""
                SELECT r.id FROM tomato_demo.simulation_runs r JOIN tomato_demo.demo_sessions s ON s.id = r.session_id
                WHERE r.id = :id AND r.worker_id = :worker AND r.state = 'RUNNING'
                  AND r.deadline > clock_timestamp() AND r.lease_until > clock_timestamp()
                  AND s.expires_at > clock_timestamp() FOR SHARE OF r
                """).param("id", lease.id()).param("worker", lease.worker()).query(UUID.class).optional().isEmpty()) {
            throw new Fenced();
        }
        return operation.get();
    }

    @Transactional(timeout = 8)
    public boolean heartbeat(Lease lease, SimulationMetrics.Progress progress) {
        return jdbc.sql("""
                UPDATE tomato_demo.simulation_runs SET progress = CAST(:progress AS jsonb),
                    lease_until = clock_timestamp() + :seconds * interval '1 second'
                WHERE id = :id AND worker_id = :worker AND state = 'RUNNING'
                  AND deadline > clock_timestamp() AND lease_until > clock_timestamp()
                  AND EXISTS (SELECT 1 FROM tomato_demo.demo_sessions s
                      WHERE s.id = simulation_runs.session_id AND s.expires_at > clock_timestamp())
                """).param("progress", json.writeValueAsString(progress)).param("seconds", LEASE_SECONDS)
                .param("id", lease.id()).param("worker", lease.worker()).update() == 1;
    }

    @Transactional(timeout = 8)
    public void finish(Lease lease, String outcome, String reason, SimulationMetrics.Progress progress) {
        jdbc.sql("""
                UPDATE tomato_demo.simulation_runs SET state = 'FINALIZING', terminal_state = :outcome,
                    reason = :reason, progress = CAST(:progress AS jsonb), worker_id = NULL, lease_until = NULL
                WHERE id = :id AND worker_id = :worker AND state = 'RUNNING'
                  AND deadline > clock_timestamp() AND lease_until > clock_timestamp()
                  AND EXISTS (SELECT 1 FROM tomato_demo.demo_sessions s
                      WHERE s.id = simulation_runs.session_id AND s.expires_at > clock_timestamp())
                """).param("id", lease.id()).param("worker", lease.worker()).param("outcome", outcome)
                .param("reason", reason).param("progress", json.writeValueAsString(progress)).update();
    }

    @Transactional(timeout = 8)
    public void recover(boolean enabled) {
        jdbc.sql("""
                UPDATE tomato_demo.simulation_runs r SET state = 'FINALIZING',
                    terminal_state = CASE WHEN r.state = 'CANCELLING' THEN 'CANCELLED'
                        WHEN s.expires_at <= clock_timestamp() THEN 'CANCELLED'
                        WHEN r.deadline <= clock_timestamp() THEN 'FAILED' ELSE 'INTERRUPTED' END,
                    reason = CASE WHEN r.state = 'CANCELLING' THEN 'CANCEL_REQUESTED'
                        WHEN s.expires_at <= clock_timestamp() THEN 'SESSION_EXPIRED'
                        WHEN r.deadline <= clock_timestamp() THEN 'DEADLINE_EXCEEDED'
                        WHEN NOT :enabled THEN 'SIMULATOR_DISABLED' ELSE 'WORKER_LEASE_EXPIRED' END,
                    worker_id = NULL, lease_until = NULL
                FROM tomato_demo.demo_sessions s WHERE s.id = r.session_id AND
                  (r.state = 'CANCELLING' OR (r.state IN ('QUEUED', 'RUNNING') AND
                    (NOT :enabled OR r.deadline <= clock_timestamp() OR s.expires_at <= clock_timestamp()
                      OR (r.state = 'RUNNING' AND r.lease_until <= clock_timestamp()))))
                """).param("enabled", enabled).update();
    }

    Optional<UUID> awaitingAudit() {
        return jdbc.sql("SELECT id FROM tomato_demo.simulation_runs WHERE state = 'FINALIZING'")
                .query(UUID.class).optional();
    }

    Optional<UUID> awaitingCleanup() {
        return jdbc.sql("""
                SELECT id FROM tomato_demo.simulation_runs WHERE report IS NOT NULL AND cleaned_at IS NULL
                  AND cleanup_after <= clock_timestamp()
                """).query(UUID.class).optional();
    }

    private Run map(ResultSet row, int index) throws SQLException {
        String progress = row.getString("progress");
        String report = row.getString("report");
        Instant cleaned = time(row, "cleaned_at");
        return new Run(row.getObject("id", UUID.class), SimulationProfile.valueOf(row.getString("profile")).configuration,
                row.getBoolean("ai_requested"), row.getString("state"), row.getString("reason"),
                time(row, "created_at"), time(row, "started_at"), time(row, "deadline"), time(row, "finished_at"),
                cleaned, row.getInt("cleanup_attempts"), progress == null ? null : json.readTree(progress),
                report == null ? null : json.readTree(report));
    }

    static Instant time(ResultSet row, String name) throws SQLException {
        var value = row.getObject(name, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }

    record Run(UUID id, SimulationProfile.Configuration profile, boolean aiRequested, String state, String reason,
               Instant createdAt, Instant startedAt, Instant deadline, Instant finishedAt, Instant cleanedAt,
               int cleanupAttempts, JsonNode progress, JsonNode report) {}

    record Summary(UUID id, String profile, String state, boolean cleaned) {}

    record Lease(UUID id, UUID session, UUID worker, Instant deadline, SimulationProfile profile) {
        ExecutionScope scope() {
            return ExecutionScope.demo(id);
        }
    }

    static final class Fenced extends RuntimeException {}
}
