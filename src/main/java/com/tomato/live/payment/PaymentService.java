package com.tomato.live.payment;

import com.tomato.live.order.OrderService;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.payment.VerifiedPaymentRepository.VerifiedPayment;
import com.tomato.live.web.ApiException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class PaymentService {

    private final OrderService orders;
    private final VerifiedPaymentRepository payments;

    PaymentService(OrderService orders, VerifiedPaymentRepository payments) {
        this.orders = orders;
        this.payments = payments;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void verifyPayment(ExecutionScope scope, PaymentWebhookEvent event) {
        Optional<VerifiedPayment> sameEvent = payments.findByEventId(scope, event.id());
        if (sameEvent.isPresent()) {
            requireEquivalent(sameEvent.get(), event);
            return;
        }

        UUID orderId = event.data().orderId();
        OrderService.PaymentOrder order = orders.lockForPayment(scope, orderId);
        Optional<VerifiedPayment> existing = payments.findByOrderId(scope, orderId);
        if (existing.isPresent()) {
            requireEquivalent(existing.get(), event);
            return;
        }
        if (order.status() != OrderStatus.PLACED) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_PAYABLE", "Only a placed order can receive a new payment.");
        }
        if (order.total().compareTo(event.data().amount()) != 0) {
            throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_AMOUNT_MISMATCH", "The payment amount does not match the order total.");
        }

        if (!payments.insertIfNew(scope, event)) {
            // A simultaneous request can claim this event ID against a different locked order.
            VerifiedPayment winner = payments.findByEventId(scope, event.id())
                    .or(() -> payments.findByOrderId(scope, orderId)).orElseThrow();
            requireEquivalent(winner, event);
        }
    }

    private static void requireEquivalent(VerifiedPayment payment, PaymentWebhookEvent event) {
        if (!payment.eventId().equals(event.id())) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_ALREADY_PAID", "The order already has a verified payment.");
        }
        if (!payment.orderId().equals(event.data().orderId()) || payment.amount().compareTo(event.data().amount()) != 0) {
            throw new ApiException(HttpStatus.CONFLICT, "PAYMENT_EVENT_CONFLICT",
                    "This payment event ID is already associated with different payment details.");
        }
    }
}
