package com.tomato.live.payment;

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

    Optional<VerifiedPayment> findByEventId(String eventId) {
        return jdbc.sql("SELECT event_id, order_id, amount FROM tomato.verified_payments WHERE event_id = :id")
                .param("id", eventId).query(PAYMENT_ROW).optional();
    }

    Optional<VerifiedPayment> findByOrderId(UUID orderId) {
        return jdbc.sql("SELECT event_id, order_id, amount FROM tomato.verified_payments WHERE order_id = :id")
                .param("id", orderId).query(PAYMENT_ROW).optional();
    }

    public boolean existsForOrder(UUID orderId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM tomato.verified_payments WHERE order_id = :id)")
                .param("id", orderId).query(Boolean.class).single();
    }

    boolean insertIfNew(PaymentWebhookEvent event) {
        return jdbc.sql("""
                INSERT INTO tomato.verified_payments (event_id, order_id, amount)
                VALUES (:eventId, :orderId, :amount)
                ON CONFLICT DO NOTHING
                """).param("eventId", event.id())
                .param("orderId", event.data().orderId())
                .param("amount", event.data().amount())
                .update() == 1;
    }

    record VerifiedPayment(String eventId, UUID orderId, BigDecimal amount) {
    }
}
