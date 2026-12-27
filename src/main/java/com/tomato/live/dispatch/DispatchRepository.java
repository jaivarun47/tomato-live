package com.tomato.live.dispatch;

import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.order.OrderStatus;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class DispatchRepository {

    private static final RowMapper<Offer> OFFER = (row, index) -> new Offer(row.getObject("id", UUID.class),
            row.getObject("order_id", UUID.class), row.getObject("rider_id", UUID.class),
            OfferStatus.valueOf(row.getString("status")), row.getObject("expires_at", OffsetDateTime.class));

    private final JdbcClient jdbc;

    DispatchRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void registerReady(ExecutionScope scope, UUID orderId) {
        query(scope, """
                INSERT INTO tomato.dispatch_jobs (order_id/*column*/) VALUES (:id/*value*/)
                ON CONFLICT (order_id) DO NOTHING
                """).param("id", orderId).update();
    }

    public UUID assignedRider(ExecutionScope scope, UUID orderId) {
        return query(scope, """
                SELECT rider_id FROM tomato.dispatch_offers
                WHERE order_id = :id AND status IN ('ACCEPTED', 'COMPLETED') /*scope*/
                """).param("id", orderId).query(UUID.class).optional().orElse(null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void complete(ExecutionScope scope, UUID orderId, UUID riderId) {
        lockCapacity(scope, riderId).orElseThrow();
        int changed = query(scope, """
                UPDATE tomato.dispatch_offers SET status = 'COMPLETED', resolved_at = clock_timestamp()
                WHERE order_id = :orderId AND rider_id = :riderId AND status = 'ACCEPTED' /*scope*/
                """).param("orderId", orderId).param("riderId", riderId).update();
        if (changed != 1) {
            throw new IllegalStateException("Delivery requires one active assignment.");
        }
    }

    List<DueJob> due(int limit) {
        return jdbc.sql("""
                SELECT order_id, due_at FROM tomato.dispatch_jobs
                WHERE due_at <= statement_timestamp() ORDER BY due_at, order_id LIMIT :limit
                """).param("limit", limit)
                .query((row, index) -> new DueJob(row.getObject("order_id", UUID.class),
                        row.getObject("due_at", OffsetDateTime.class))).list();
    }

    Optional<DueWork> dueWork(ExecutionScope scope, UUID orderId) {
        return query(scope, """
                SELECT retry_round, due_at FROM tomato.dispatch_jobs
                WHERE order_id = :id AND due_at <= clock_timestamp() /*scope*/
                """).param("id", orderId).query((row, index) -> new DueWork(row.getLong("retry_round"),
                        row.getObject("due_at", OffsetDateTime.class))).optional();
    }

    void reschedule(ExecutionScope scope, UUID orderId, long round, OffsetDateTime due) {
        query(scope, "UPDATE tomato.dispatch_jobs SET due_at = :due, retry_round = :round WHERE order_id = :id /*scope*/")
                .param("id", orderId).param("due", due).param("round", round).update();
    }

    void finish(ExecutionScope scope, UUID orderId) {
        query(scope, "DELETE FROM tomato.dispatch_jobs WHERE order_id = :id /*scope*/").param("id", orderId).update();
    }

    Optional<DispatchOrder> lockOrder(ExecutionScope scope, UUID id) {
        return query(scope, """
                SELECT o.status, restaurant.latitude, restaurant.longitude
                FROM tomato.orders o JOIN tomato.actors restaurant ON restaurant.id = o.restaurant_id
                WHERE o.id = :id /*scope:o*/ FOR NO KEY UPDATE OF o
                """).param("id", id).query((row, index) -> new DispatchOrder(
                        OrderStatus.valueOf(row.getString("status")), row.getDouble("latitude"),
                        row.getDouble("longitude"))).optional();
    }

    Optional<Integer> lockCapacity(ExecutionScope scope, UUID riderId) {
        return query(scope, """
                SELECT capacity FROM tomato.actors WHERE id = :id AND role = 'RIDER' /*scope*/ FOR NO KEY UPDATE
                """).param("id", riderId).query(Integer.class).optional();
    }

    long occupied(ExecutionScope scope, UUID riderId, OffsetDateTime now) {
        return query(scope, """
                SELECT count(*) FROM tomato.dispatch_offers
                WHERE rider_id = :rider AND status IN ('PENDING', 'ACCEPTED')
                  AND (status = 'ACCEPTED' OR expires_at > :now) /*scope*/
                """).param("rider", riderId).param("now", now).query(Long.class).single();
    }

    Set<UUID> withAvailableCapacity(ExecutionScope scope, List<UUID> riders) {
        if (riders.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(query(scope, """
                SELECT a.id FROM tomato.actors a WHERE a.id IN (:riders) AND a.role = 'RIDER' /*scope:a*/
                  AND a.capacity > (
                      SELECT count(*) FROM tomato.dispatch_offers f
                      WHERE f.rider_id = a.id AND f.status IN ('PENDING', 'ACCEPTED')
                        AND (f.status = 'ACCEPTED' OR f.expires_at > statement_timestamp())
                  )
                """).param("riders", riders).query(UUID.class).list());
    }

    Optional<Offer> offer(ExecutionScope scope, UUID id) {
        return query(scope, """
                SELECT id, order_id, rider_id, status, expires_at FROM tomato.dispatch_offers WHERE id = :id /*scope*/
                """).param("id", id).query(OFFER).optional();
    }

    List<Offer> actionable(ExecutionScope scope, UUID riderId) {
        return query(scope, """
                SELECT f.id, f.order_id, f.rider_id, f.status, f.expires_at
                FROM tomato.dispatch_offers f JOIN tomato.orders o ON o.id = f.order_id
                WHERE f.rider_id = :rider AND f.status = 'PENDING' AND o.status = 'READY'
                  AND f.expires_at > statement_timestamp() /*scope:f*/
                ORDER BY f.expires_at, f.id
                """).param("rider", riderId).query(OFFER).list();
    }

    Set<UUID> offeredThisRound(ExecutionScope scope, UUID orderId, long round) {
        return new HashSet<>(query(scope, """
                SELECT rider_id FROM tomato.dispatch_offers WHERE order_id = :id AND retry_round = :round /*scope*/
                """).param("id", orderId).param("round", round).query(UUID.class).list());
    }

    int expire(ExecutionScope scope, UUID orderId, OffsetDateTime now) {
        return query(scope, """
                UPDATE tomato.dispatch_offers SET status = 'EXPIRED', resolved_at = :now
                WHERE order_id = :id AND status = 'PENDING' AND expires_at <= :now /*scope*/
                """).param("id", orderId).param("now", now).update();
    }

    void offer(ExecutionScope scope, UUID orderId, UUID riderId, long round, OffsetDateTime now, OffsetDateTime expires) {
        query(scope, """
                INSERT INTO tomato.dispatch_offers (id, order_id, rider_id, retry_round, status, created_at, expires_at/*column*/)
                VALUES (:id, :order, :rider, :round, 'PENDING', :now, :expires/*value*/)
                """).param("id", UUID.randomUUID()).param("order", orderId).param("rider", riderId)
                .param("round", round).param("now", now).param("expires", expires).update();
    }

    void accept(ExecutionScope scope, UUID offerId, OffsetDateTime now) {
        query(scope, "UPDATE tomato.dispatch_offers SET status = 'ACCEPTED', accepted_at = :now WHERE id = :id /*scope*/")
                .param("id", offerId).param("now", now).update();
    }

    OffsetDateTime now() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
    }

    List<ScopedDueJob> dueDemo(int limit, boolean simulation) {
        return jdbc.sql("""
                SELECT j.scope_id, j.order_id, j.due_at FROM tomato_demo.dispatch_jobs j
                JOIN tomato_demo.execution_scopes e ON e.id = j.scope_id
                JOIN tomato_demo.demo_sessions s ON s.id = e.session_id
                LEFT JOIN tomato_demo.simulation_runs r ON r.id = e.simulation_run_id
                WHERE j.due_at <= statement_timestamp() AND s.expires_at > clock_timestamp()
                  AND (e.simulation_run_id IS NOT NULL) = :simulation
                  AND (e.simulation_run_id IS NULL OR (r.state = 'RUNNING'
                    AND r.deadline > clock_timestamp() AND r.lease_until > clock_timestamp()))
                ORDER BY j.due_at, j.order_id LIMIT :limit
                """).param("limit", limit).param("simulation", simulation).query((row, index) -> new ScopedDueJob(
                ExecutionScope.demo(row.getObject("scope_id", UUID.class)),
                new DueJob(row.getObject("order_id", UUID.class), row.getObject("due_at", OffsetDateTime.class)))).list();
    }

    // These query templates and table identifiers are fixed. Only bound values come from the caller.
    private JdbcClient.StatementSpec query(ExecutionScope scope, String sql) {
        if (scope.legacy()) {
            return jdbc.sql(sql);
        }
        String scoped = sql.replace("tomato.", "tomato_demo.")
                .replace("/*scope*/", "AND scope_id = :scope")
                .replace("/*scope:o*/", "AND o.scope_id = :scope")
                .replace("/*scope:a*/", "AND a.scope_id = :scope")
                .replace("/*scope:f*/", "AND f.scope_id = :scope")
                .replace("/*column*/", ", scope_id")
                .replace("/*value*/", ", :scope");
        if (!scoped.contains(":scope")) {
            throw new IllegalArgumentException("Demo dispatch queries require a scope.");
        }
        return jdbc.sql(scoped).param("scope", scope.id());
    }

    record ScopedDueJob(ExecutionScope scope, DueJob job) {
    }

    record DueJob(UUID orderId, OffsetDateTime dueAt) {
    }

    record DueWork(long round, OffsetDateTime dueAt) {
    }

    record DispatchOrder(OrderStatus status, double lat, double lng) {
    }

    record Offer(UUID id, UUID orderId, UUID riderId, OfferStatus status, OffsetDateTime expiresAt) {
    }

    enum OfferStatus { PENDING, EXPIRED, ACCEPTED, COMPLETED }
}
