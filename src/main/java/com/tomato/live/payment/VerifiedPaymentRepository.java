package com.tomato.live.payment;

import com.tomato.live.demo.ExecutionScope;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class VerifiedPaymentRepository {

    private static final RowMapper<VerifiedPayment> PAYMENT_ROW = (row, index) ->
            new VerifiedPayment(row.getString("event_id"), row.getObject("order_id", UUID.class),
                    row.getBigDecimal("amount"));

    private final JdbcClient jdbc;

    VerifiedPaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<VerifiedPayment> findByEventId(ExecutionScope scope, String eventId) {
        return matching(scope, "event_id")
                .param("id", eventId).query(PAYMENT_ROW).optional();
    }

    Optional<VerifiedPayment> findByOrderId(ExecutionScope scope, UUID orderId) {
        return matching(scope, "order_id")
                .param("id", orderId).query(PAYMENT_ROW).optional();
    }

    public boolean existsForOrder(ExecutionScope scope, UUID orderId) {
        return findByOrderId(scope, orderId).isPresent();
    }

    private JdbcClient.StatementSpec matching(ExecutionScope scope, String column) {
        String select = "SELECT event_id, order_id, amount FROM ";
        String filter = " WHERE " + column + " = :id";
        return scope.legacy() ? jdbc.sql(select + "tomato.verified_payments" + filter)
                : jdbc.sql(select + "tomato_demo.verified_payments" + filter + " AND scope_id = :scope")
                        .param("scope", scope.id());
    }

    boolean insertIfNew(ExecutionScope scope, PaymentWebhookEvent event) {
        var insert = scope.legacy() ? jdbc.sql("""
                INSERT INTO tomato.verified_payments (event_id, order_id, amount)
                VALUES (:eventId, :orderId, :amount)
                ON CONFLICT DO NOTHING
                """) : jdbc.sql("""
                INSERT INTO tomato_demo.verified_payments (event_id, order_id, amount, scope_id)
                VALUES (:eventId, :orderId, :amount, :scope)
                ON CONFLICT DO NOTHING
                """).param("scope", scope.id());
        return insert.param("eventId", event.id())
                .param("orderId", event.data().orderId())
                .param("amount", event.data().amount())
                .update() == 1;
    }

    record VerifiedPayment(String eventId, UUID orderId, BigDecimal amount) {
    }
}
