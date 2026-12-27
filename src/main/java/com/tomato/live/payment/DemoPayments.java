package com.tomato.live.payment;

import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.order.OrderService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
public class DemoPayments {
    private final OrderService orders;
    private final SignedPaymentIngress ingress;
    private final ObjectMapper json;
    private final WebhookSignatureVerifier signatures;

    DemoPayments(OrderService orders, SignedPaymentIngress ingress, ObjectMapper json,
                 @Value("${tomato.demo.payment-secret:}") String secret,
                 @Value("${tomato.payment.webhook-tolerance-seconds}") long tolerance) {
        if (secret.length() < 32) {
            throw new IllegalStateException("Configure a separate demo payment secret of at least 32 characters.");
        }
        this.orders = orders;
        this.ingress = ingress;
        this.json = json;
        this.signatures = new WebhookSignatureVerifier(secret, tolerance);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void simulate(ExecutionScope scope, UUID id) {
        var order = orders.lockForPayment(scope, id);
        var event = new PaymentWebhookEvent("demo:" + scope.id() + ":" + id, "payment.succeeded",
                new PaymentWebhookEvent.Data(id, order.total()));
        byte[] raw = json.writeValueAsBytes(event);
        Instant now = Instant.now();
        ingress.receive(scope, signatures, List.of(signatures.sign(raw, now)), raw, now);
    }
}
