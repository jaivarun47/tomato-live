package com.tomato.live.dispatch;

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
    public void registerReady(UUID orderId) {
        jdbc.sql("""
                INSERT INTO tomato.dispatch_jobs (order_id) VALUES (:id)
                ON CONFLICT (order_id) DO NOTHING
                """).param("id", orderId).update();
    }

    public UUID assignedRider(UUID orderId) {
        return jdbc.sql("""
                SELECT rider_id FROM tomato.dispatch_offers
                WHERE order_id = :id AND status IN ('ACCEPTED', 'COMPLETED')
                """).param("id", orderId).query(UUID.class).optional().orElse(null);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void complete(UUID orderId, UUID riderId) {
        lockCapacity(riderId).orElseThrow();
        int changed = jdbc.sql("""
                UPDATE tomato.dispatch_offers SET status = 'COMPLETED', resolved_at = clock_timestamp()
                WHERE order_id = :orderId AND rider_id = :riderId AND status = 'ACCEPTED'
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

    Optional<DueWork> dueWork(UUID orderId) {
        return jdbc.sql("""
                SELECT retry_round, due_at FROM tomato.dispatch_jobs
                WHERE order_id = :id AND due_at <= clock_timestamp()
                """).param("id", orderId).query((row, index) -> new DueWork(row.getLong("retry_round"),
                        row.getObject("due_at", OffsetDateTime.class))).optional();
    }

    void reschedule(UUID orderId, long round, OffsetDateTime due) {
        jdbc.sql("UPDATE tomato.dispatch_jobs SET due_at = :due, retry_round = :round WHERE order_id = :id")
                .param("id", orderId).param("due", due).param("round", round).update();
    }

    void finish(UUID orderId) {
        jdbc.sql("DELETE FROM tomato.dispatch_jobs WHERE order_id = :id").param("id", orderId).update();
    }

    Optional<DispatchOrder> lockOrder(UUID id) {
        return jdbc.sql("""
                SELECT o.status, restaurant.latitude, restaurant.longitude
                FROM tomato.orders o JOIN tomato.actors restaurant ON restaurant.id = o.restaurant_id
                WHERE o.id = :id FOR NO KEY UPDATE OF o
                """).param("id", id).query((row, index) -> new DispatchOrder(
                        OrderStatus.valueOf(row.getString("status")), row.getDouble("latitude"),
                        row.getDouble("longitude"))).optional();
    }

    Optional<Integer> lockCapacity(UUID riderId) {
        return jdbc.sql("""
                SELECT capacity FROM tomato.actors WHERE id = :id AND role = 'RIDER' FOR NO KEY UPDATE
                """).param("id", riderId).query(Integer.class).optional();
    }

    long occupied(UUID riderId, OffsetDateTime now) {
        return jdbc.sql("""
                SELECT count(*) FROM tomato.dispatch_offers
                WHERE rider_id = :rider AND status IN ('PENDING', 'ACCEPTED')
                  AND (status = 'ACCEPTED' OR expires_at > :now)
                """).param("rider", riderId).param("now", now).query(Long.class).single();
    }

    Set<UUID> withAvailableCapacity(List<UUID> riders) {
        if (riders.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(jdbc.sql("""
                SELECT a.id FROM tomato.actors a WHERE a.id IN (:riders) AND a.role = 'RIDER'
                  AND a.capacity > (
                      SELECT count(*) FROM tomato.dispatch_offers f
                      WHERE f.rider_id = a.id AND f.status IN ('PENDING', 'ACCEPTED')
                        AND (f.status = 'ACCEPTED' OR f.expires_at > statement_timestamp())
                  )
                """).param("riders", riders).query(UUID.class).list());
    }

    Optional<Offer> offer(UUID id) {
        return jdbc.sql("""
                SELECT id, order_id, rider_id, status, expires_at FROM tomato.dispatch_offers WHERE id = :id
                """).param("id", id).query(OFFER).optional();
    }

    List<Offer> actionable(UUID riderId) {
        return jdbc.sql("""
                SELECT f.id, f.order_id, f.rider_id, f.status, f.expires_at
                FROM tomato.dispatch_offers f JOIN tomato.orders o ON o.id = f.order_id
                WHERE f.rider_id = :rider AND f.status = 'PENDING' AND o.status = 'READY'
                  AND f.expires_at > statement_timestamp()
                ORDER BY f.expires_at, f.id
                """).param("rider", riderId).query(OFFER).list();
    }

    Set<UUID> offeredThisRound(UUID orderId, long round) {
        return new HashSet<>(jdbc.sql("""
                SELECT rider_id FROM tomato.dispatch_offers WHERE order_id = :id AND retry_round = :round
                """).param("id", orderId).param("round", round).query(UUID.class).list());
    }

    int expire(UUID orderId, OffsetDateTime now) {
        return jdbc.sql("""
                UPDATE tomato.dispatch_offers SET status = 'EXPIRED', resolved_at = :now
                WHERE order_id = :id AND status = 'PENDING' AND expires_at <= :now
                """).param("id", orderId).param("now", now).update();
    }

    void offer(UUID orderId, UUID riderId, long round, OffsetDateTime now, OffsetDateTime expires) {
        jdbc.sql("""
                INSERT INTO tomato.dispatch_offers (id, order_id, rider_id, retry_round, status, created_at, expires_at)
                VALUES (:id, :order, :rider, :round, 'PENDING', :now, :expires)
                """).param("id", UUID.randomUUID()).param("order", orderId).param("rider", riderId)
                .param("round", round).param("now", now).param("expires", expires).update();
    }

    void accept(UUID offerId, OffsetDateTime now) {
        jdbc.sql("UPDATE tomato.dispatch_offers SET status = 'ACCEPTED', accepted_at = :now WHERE id = :id")
                .param("id", offerId).param("now", now).update();
    }

    OffsetDateTime now() {
        return jdbc.sql("SELECT clock_timestamp()").query(OffsetDateTime.class).single();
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
