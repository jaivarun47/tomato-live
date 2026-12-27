package com.tomato.live.support;

import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.tracking.TrackingProjection.Order;
import com.tomato.live.tracking.TrackingSnapshot.Position;
import com.tomato.live.web.ApiException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Repository;

@Repository
class SupportRepository {

    // The owner, payment, status and offer are observed in one read-committed statement.
    private static final String SELECT = """
            SELECT o.status, o.created_at, o.updated_at, statement_timestamp() AS observed_at,
                   o.delivery_lat, o.delivery_lng, restaurant.latitude, restaurant.longitude,
                   p.order_id IS NOT NULL AS payment_verified,
                   CASE WHEN offer.status IN ('ACCEPTED', 'COMPLETED') THEN offer.rider_id END AS rider_id,
                   CASE
                       WHEN offer.status = 'COMPLETED' THEN 'COMPLETED'
                       WHEN offer.status = 'ACCEPTED' THEN 'ASSIGNED'
                       WHEN o.status <> 'READY' THEN 'NOT_READY'
                       WHEN offer.status = 'PENDING' AND offer.expires_at > statement_timestamp() THEN 'OFFER_PENDING'
                       WHEN offer.status = 'PENDING' OR EXISTS (
                           SELECT 1 FROM tomato.dispatch_offers past
                           WHERE past.order_id = o.id AND past.status = 'EXPIRED'
                       ) THEN 'OFFER_EXPIRED'
                       ELSE 'AWAITING_ASSIGNMENT'
                   END AS dispatch_state
            FROM tomato.orders o
            JOIN tomato.actors restaurant ON restaurant.id = o.restaurant_id
            LEFT JOIN tomato.verified_payments p ON p.order_id = o.id
            LEFT JOIN tomato.dispatch_offers offer ON offer.order_id = o.id
                AND offer.status IN ('PENDING', 'ACCEPTED', 'COMPLETED')
            WHERE o.id = :id AND o.customer_id = :customer
            """;

    private final JdbcClient jdbc;

    SupportRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Facts owned(ExecutionScope scope, UUID id, UUID customer) {
        var query = scope.legacy() ? jdbc.sql(SELECT)
                : jdbc.sql(SELECT.replace("tomato.", "tomato_demo.") + " AND o.scope_id = :scope")
                        .param("scope", scope.id());
        return query.param("id", id).param("customer", customer).query((row, index) -> new Facts(
                new Order(id, OrderStatus.valueOf(row.getString("status")), row.getObject("rider_id", UUID.class),
                        new Position(row.getDouble("latitude"), row.getDouble("longitude")),
                        new Position(row.getDouble("delivery_lat"), row.getDouble("delivery_lng"))),
                row.getBoolean("payment_verified"), DispatchState.valueOf(row.getString("dispatch_state")),
                row.getObject("created_at", OffsetDateTime.class).toInstant(),
                row.getObject("updated_at", OffsetDateTime.class).toInstant(),
                row.getObject("observed_at", OffsetDateTime.class).toInstant())).optional()
                .orElseThrow(() -> inaccessible(scope, id));
    }

    private RuntimeException inaccessible(ExecutionScope scope, UUID id) {
        var query = scope.legacy() ? jdbc.sql("SELECT 1 FROM tomato.orders WHERE id = :id")
                : jdbc.sql("SELECT 1 FROM tomato_demo.orders WHERE id = :id AND scope_id = :scope")
                        .param("scope", scope.id());
        if (query.param("id", id).query(Integer.class)
                .optional().isPresent()) {
            return new AccessDeniedException("The order belongs to another actor.");
        }
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "The requested resource was not found.");
    }

    enum DispatchState { NOT_READY, AWAITING_ASSIGNMENT, OFFER_PENDING, OFFER_EXPIRED, ASSIGNED, COMPLETED }

    record Facts(Order order, boolean paymentVerified, DispatchState dispatch, Instant createdAt,
                 Instant updatedAt, Instant observedAt) {
    }
}
