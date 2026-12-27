package com.tomato.live.order;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.web.ApiException;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class DemoOrders {
    private static final String SELECT = """
            SELECT id, customer_id, restaurant_id, total, delivery_lat, delivery_lng, status, created_at, updated_at
            FROM tomato_demo.orders WHERE scope_id = :scope
            """;
    private static final RowMapper<CustomerOrder> ROW = (row, number) -> CustomerOrder.restored(
            row.getObject("id", UUID.class), row.getObject("customer_id", UUID.class),
            row.getObject("restaurant_id", UUID.class), row.getBigDecimal("total"),
            row.getBigDecimal("delivery_lat"), row.getBigDecimal("delivery_lng"),
            OrderStatus.valueOf(row.getString("status")), row.getObject("created_at", OffsetDateTime.class).toInstant(),
            row.getObject("updated_at", OffsetDateTime.class).toInstant());

    private final JdbcClient jdbc;

    DemoOrders(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<CustomerOrder> find(ExecutionScope scope, UUID order, boolean lock) {
        return jdbc.sql(SELECT + " AND id = :id" + (lock ? " FOR NO KEY UPDATE" : ""))
                .param("scope", scope.id()).param("id", order).query(ROW).optional();
    }

    Optional<CustomerOrder> byKey(ExecutionScope scope, UUID customer, String key) {
        return jdbc.sql(SELECT + " AND customer_id = :customer AND idempotency_key = :key")
                .param("scope", scope.id()).param("customer", customer).param("key", key).query(ROW).optional();
    }

    List<AdminOrder> forAdmin(ExecutionScope scope) {
        return jdbc.sql("""
                SELECT o.id, o.total, o.status, p.order_id IS NOT NULL AS payment_verified
                FROM tomato_demo.orders o
                LEFT JOIN tomato_demo.verified_payments p ON p.order_id = o.id AND p.scope_id = o.scope_id
                WHERE o.scope_id = :scope ORDER BY o.created_at DESC, o.id
                """).param("scope", scope.id()).query((row, index) -> new AdminOrder(row.getObject("id", UUID.class),
                row.getBigDecimal("total"), OrderStatus.valueOf(row.getString("status")),
                row.getBoolean("payment_verified"))).list();
    }

    void lockAdmission(ExecutionScope scope) {
        jdbc.sql("SELECT id FROM tomato_demo.execution_scopes WHERE id = :scope FOR NO KEY UPDATE")
                .param("scope", scope.id()).query(UUID.class).single();
    }

    int insert(ExecutionScope scope, UUID customer, String key, CreateOrderRequest request) {
        boolean full = jdbc.sql("""
                SELECT (SELECT count(*) FROM tomato_demo.orders WHERE scope_id = :scope) >= order_limit
                FROM tomato_demo.execution_scopes WHERE id = :scope
                """).param("scope", scope.id()).query(Boolean.class).single();
        if (full) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "DEMO_ORDER_LIMIT", "This demo session has reached its order limit.");
        }
        return jdbc.sql("""
                INSERT INTO tomato_demo.orders
                    (id, scope_id, customer_id, restaurant_id, total, delivery_lat, delivery_lng, status, idempotency_key)
                VALUES (:id, :scope, :customer, :restaurant, :total, :lat, :lng, 'PLACED', :key)
                ON CONFLICT (customer_id, idempotency_key) DO NOTHING
                """).param("id", UUID.randomUUID()).param("scope", scope.id()).param("customer", customer)
                .param("restaurant", request.restaurantId()).param("total", request.total())
                .param("lat", request.deliveryLat()).param("lng", request.deliveryLng()).param("key", key).update();
    }

    void saveStatus(ExecutionScope scope, CustomerOrder order) {
        jdbc.sql("UPDATE tomato_demo.orders SET status = :status, updated_at = :at WHERE scope_id = :scope AND id = :id")
                .param("scope", scope.id()).param("id", order.getId()).param("status", order.getStatus().name())
                .param("at", order.getUpdatedAt().atOffset(java.time.ZoneOffset.UTC)).update();
    }

    record AdminOrder(UUID id, BigDecimal total, OrderStatus status,
                      @JsonProperty("payment_verified") boolean paymentVerified) {}
}
