package com.tomato.live.simulation;

import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.rider.RiderLocations;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Repository
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class SimulationAudit {
    private static final RedisScript<Long> CLOSE_PERMIT = RedisScript.of("""
            redis.call('SET', KEYS[1], 'closed', 'EX', 420)
            return redis.call('DEL', unpack(KEYS, 2))
            """, Long.class);
    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    SimulationAudit(JdbcClient jdbc, StringRedisTemplate redis, ObjectMapper json) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.json = json;
    }

    Counts counts(UUID scope) {
        return jdbc.sql("""
                WITH offer_history AS (
                    SELECT rider_id, order_id, created_at, accepted_at,
                        CASE WHEN accepted_at IS NOT NULL
                            THEN COALESCE(resolved_at, statement_timestamp()) ELSE expires_at END AS ended_at
                    FROM tomato_demo.dispatch_offers WHERE scope_id = :scope
                ), edges AS (
                    SELECT rider_id, created_at AS at, 1 AS change FROM offer_history
                    UNION ALL SELECT rider_id, ended_at, -1 FROM offer_history
                ), intervals AS (
                    SELECT rider_id, sum(sum(change)) OVER (PARTITION BY rider_id ORDER BY at) AS occupied
                    FROM edges GROUP BY rider_id, at
                )
                SELECT count(*) AS submitted, count(p.order_id) AS paid,
                    count(*) FILTER (WHERE o.status IN ('READY', 'PICKED_UP', 'DELIVERED')) AS ready,
                    count(*) FILTER (WHERE EXISTS (SELECT 1 FROM offer_history f
                        WHERE f.order_id = o.id AND f.accepted_at IS NOT NULL)) AS assigned,
                    count(*) FILTER (WHERE o.status IN ('PICKED_UP', 'DELIVERED')) AS picked_up,
                    count(*) FILTER (WHERE o.status = 'DELIVERED') AS delivered,
                    (SELECT count(*) FROM tomato_demo.dispatch_jobs WHERE scope_id = :scope) AS jobs,
                    (SELECT count(*) FROM tomato_demo.dispatch_offers WHERE scope_id = :scope
                        AND (status = 'ACCEPTED' OR (status = 'PENDING' AND expires_at > statement_timestamp()))) AS reservations,
                    (SELECT count(*) FROM (SELECT order_id FROM offer_history WHERE accepted_at IS NOT NULL
                        GROUP BY order_id HAVING count(*) > 1) d) AS duplicate_assignments,
                    (SELECT COALESCE(max(occupied), 0) FROM intervals) AS peak,
                    (SELECT count(*) FROM intervals i JOIN tomato_demo.actors a
                        ON a.id = i.rider_id AND a.scope_id = :scope WHERE i.occupied > a.capacity) AS capacity_violations
                FROM tomato_demo.orders o LEFT JOIN tomato_demo.verified_payments p
                    ON p.scope_id = o.scope_id AND p.order_id = o.id WHERE o.scope_id = :scope
                """).param("scope", scope).query((row, index) -> new Counts(row.getInt("submitted"),
                row.getInt("paid"), row.getInt("ready"), row.getInt("assigned"), row.getInt("picked_up"),
                row.getInt("delivered"), row.getInt("jobs"), row.getInt("reservations"), row.getInt("duplicate_assignments"),
                row.getInt("peak"), row.getInt("capacity_violations"))).single();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 15)
    public Report audit(UUID scope) {
        return jdbc.sql("""
                WITH payments AS (
                    SELECT count(*) - count(DISTINCT p.order_id) + count(*) - count(DISTINCT p.event_id) AS duplicates,
                        count(*) FILTER (WHERE p.amount <> o.total OR o.id IS NULL) AS invalid_amounts,
                        COALESCE(sum(p.amount), 0) AS amount
                    FROM tomato_demo.verified_payments p LEFT JOIN tomato_demo.orders o
                        ON o.scope_id = p.scope_id AND o.id = p.order_id WHERE p.scope_id = :scope
                )
                SELECT r.terminal_state, r.reason, r.progress, r.profile,
                    (SELECT count(*) FROM tomato_demo.actors WHERE scope_id = :scope) AS actors,
                    (SELECT count(*) FROM tomato_demo.dispatch_offers WHERE scope_id = :scope) AS offers,
                    (SELECT COALESCE(sum(o.total), 0) FROM tomato_demo.orders o WHERE o.scope_id = :scope) AS order_total,
                    payments.amount AS paid_total, payments.duplicates AS duplicate_payments, payments.invalid_amounts
                FROM tomato_demo.simulation_runs r CROSS JOIN payments WHERE r.id = :scope AND r.state = 'FINALIZING'
                """).param("scope", scope).query((row, index) -> {
            Counts counts = counts(scope);
            int target = SimulationProfile.valueOf(row.getString("profile")).configuration.orders();
            String state = row.getString("terminal_state");
            String reason = row.getString("reason");
            int duplicates = counts.duplicateAssignments();
            int duplicatePayments = row.getInt("duplicate_payments");
            int invalidAmounts = row.getInt("invalid_amounts");
            int violations = counts.historicalCapacityViolations();
            String progress = row.getString("progress");
            JsonNode checkpoint = progress == null ? null : json.readTree(progress);
            boolean complete = counts.submitted() == target && counts.paid() == target && counts.delivered() == target
                    && counts.ready() == target && counts.assigned() == target && counts.pickedUp() == target
                    && counts.outstandingJobs() == 0 && counts.activeReservations() == 0;
            if ("COMPLETED".equals(state) && (!complete || duplicates + duplicatePayments + invalidAmounts + violations > 0)) {
                state = "FAILED";
                reason = "AUDIT_MISMATCH";
            }
            if ("COMPLETED".equals(state) && (checkpoint == null || checkpoint.path("unexpectedFailures").asInt(-1) != 0
                    || checkpoint.path("streamsOpened").asInt() != SimulationProfile.TRACKING_SAMPLES
                    || checkpoint.path("terminalClosures").asInt() != SimulationProfile.TRACKING_SAMPLES
                    || checkpoint.path("aiResponses").asInt() + checkpoint.path("fallbackResponses").asInt()
                        != SimulationProfile.SUPPORT_SAMPLES)) {
                state = "FAILED";
                reason = "OBSERVATION_FAILED";
            }
            return new Report(state, reason, Instant.now().toString(), counts, row.getInt("actors"),
                    row.getInt("offers"), row.getBigDecimal("order_total"), row.getBigDecimal("paid_total"), duplicates,
                    duplicatePayments, invalidAmounts, counts.peakHistoricalOccupancy(), violations, checkpoint);
        }).optional().orElse(null);
    }

    @Transactional(timeout = 8)
    public void persist(UUID run, Report report) {
        jdbc.sql("""
                UPDATE tomato_demo.simulation_runs SET state = :state, reason = :reason, finished_at = clock_timestamp(),
                    report = CAST(:report AS jsonb)
                WHERE id = :id AND state = 'FINALIZING'
                """).param("id", run).param("state", report.state()).param("reason", report.reason())
                .param("report", json.writeValueAsString(report)).update();
    }

    @Transactional(timeout = 12)
    public void cleanup(UUID run) {
        if (jdbc.sql("""
                SELECT id FROM tomato_demo.simulation_runs WHERE id = :id AND report IS NOT NULL AND cleaned_at IS NULL
                  AND cleanup_after <= clock_timestamp() FOR UPDATE SKIP LOCKED
                """).param("id", run).query(UUID.class).optional().isEmpty()) {
            return;
        }
        List<UUID> riders = jdbc.sql("SELECT id FROM tomato_demo.actors WHERE scope_id = :scope AND role = 'RIDER'")
                .param("scope", run).query(UUID.class).list();
        var scope = ExecutionScope.demo(run);
        List<String> owned = RiderLocations.ownedKeys(scope, riders);
        owned.add(scope.redisPrefix() + "ready");
        var guarded = new java.util.ArrayList<String>();
        guarded.add(scope.simulationPermitKey());
        guarded.addAll(owned);
        redis.execute(CLOSE_PERMIT, guarded);
        if (!Long.valueOf(0).equals(redis.countExistingKeys(owned))
                || !"closed".equals(redis.opsForValue().get(scope.simulationPermitKey()))) {
            throw new IllegalStateException("Simulation Redis cleanup could not be verified.");
        }
        // The ownership FK and equality guard keep a corrupt or unrelated scope outside this cleanup.
        for (String table : List.of("dispatch_offers", "dispatch_jobs", "verified_payments", "orders", "actors")) {
            jdbc.sql("DELETE FROM tomato_demo." + table + " WHERE scope_id = :scope AND EXISTS "
                    + "(SELECT 1 FROM tomato_demo.execution_scopes e WHERE e.id = :scope AND e.simulation_run_id = :scope)")
                    .param("scope", run).update();
        }
        int removedScope = jdbc.sql("""
                DELETE FROM tomato_demo.execution_scopes WHERE id = :id AND simulation_run_id = :id
                """).param("id", run).update();
        if (removedScope != 1) {
            throw new IllegalStateException("Simulation SQL cleanup could not be verified.");
        }
        jdbc.sql("""
                UPDATE tomato_demo.simulation_runs SET cleaned_at = clock_timestamp(),
                    cleanup_attempts = cleanup_attempts + 1 WHERE id = :id
                """).param("id", run).update();
    }

    @Transactional(timeout = 8)
    public void deferCleanup(UUID run) {
        jdbc.sql("""
                UPDATE tomato_demo.simulation_runs SET cleanup_attempts = cleanup_attempts + 1,
                    cleanup_after = clock_timestamp() + interval '5 seconds' WHERE id = :id AND cleaned_at IS NULL
                """).param("id", run).update();
    }

    record Counts(int submitted, int paid, int ready, int assigned, int pickedUp, int delivered,
                  int outstandingJobs, int activeReservations, int duplicateAssignments,
                  int peakHistoricalOccupancy, int historicalCapacityViolations) {}

    record Report(String state, String reason, String auditedAt, Counts counts, int actors, int offers,
                  BigDecimal orderTotal, BigDecimal paidTotal, int duplicateAssignments, int duplicatePayments,
                  int invalidPaymentAmounts, int peakHistoricalOccupancy, int historicalCapacityViolations,
                  JsonNode lastCheckpoint) {}
}
