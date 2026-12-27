package com.tomato.live.payment;

import com.tomato.live.demo.DemoJwtTokens;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class DemoPaymentController {
    private final DemoPayments payments;

    DemoPaymentController(DemoPayments payments) {
        this.payments = payments;
    }

    @PostMapping("/api/demo/orders/{id}/payments/simulate")
    @PreAuthorize("hasRole('DEMO_ADMIN')")
    public PaymentWebhookController.Acknowledgement simulate(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        payments.simulate(DemoJwtTokens.scope(jwt), id);
        return new PaymentWebhookController.Acknowledgement("verified");
    }
}
