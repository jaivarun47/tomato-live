package com.tomato.live.payment;

import com.tomato.live.demo.DemoJwtTokens;
import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.order.OrderService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class DemoPaymentController {
    private final OrderService orders;
    private final SignedPaymentIngress ingress;
    private final ObjectMapper json;
    private final WebhookSignatureVerifier demoSignatures;

    DemoPaymentController(OrderService orders, SignedPaymentIngress ingress, ObjectMapper json,
                          @Value("${tomato.demo.payment-secret:}") String secret,
                          @Value("${tomato.payment.webhook-tolerance-seconds}") long tolerance) {
        if (secret.length() < 32) {
            throw new IllegalStateException("Configure a separate demo payment secret of at least 32 characters.");
        }
        this.orders = orders;
        this.ingress = ingress;
        this.json = json;
        this.demoSignatures = new WebhookSignatureVerifier(secret, tolerance);
    }

    @PostMapping("/api/demo/orders/{id}/payments/simulate")
    @PreAuthorize("hasRole('DEMO_ADMIN')")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PaymentWebhookController.Acknowledgement simulate(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        ExecutionScope scope = DemoJwtTokens.scope(jwt);
        var order = orders.lockForPayment(scope, id);
        var event = new PaymentWebhookEvent("demo:" + scope.id() + ":" + id, "payment.succeeded",
                new PaymentWebhookEvent.Data(id, order.total()));
        byte[] raw = json.writeValueAsBytes(event);
        Instant now = Instant.now();
        ingress.receive(scope, demoSignatures, List.of(demoSignatures.sign(raw, now)), raw, now);
        return new PaymentWebhookController.Acknowledgement("verified");
    }
}
