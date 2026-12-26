package com.tomato.live.payment;

import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.web.ApiException;
import jakarta.validation.Validator;
import java.time.Instant;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
class SignedPaymentIngress {
    private final ObjectMapper json;
    private final Validator validator;
    private final PaymentService payments;

    SignedPaymentIngress(ObjectMapper json, Validator validator, PaymentService payments) {
        this.json = json;
        this.validator = validator;
        this.payments = payments;
    }

    void receive(ExecutionScope scope, WebhookSignatureVerifier signatures, List<String> headers,
                 byte[] raw, Instant now) {
        signatures.verify(headers, raw, now);
        PaymentWebhookEvent event;
        try {
            event = json.readValue(raw, PaymentWebhookEvent.class);
        } catch (JacksonException ex) {
            throw invalidEvent();
        }
        if (event == null || !validator.validate(event).isEmpty()) {
            throw invalidEvent();
        }
        if (!event.type().equals("payment.succeeded")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_PAYMENT_EVENT", "The payment event type is unsupported.");
        }
        payments.verifyPayment(scope, event);
    }

    private static ApiException invalidEvent() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYMENT_EVENT", "The payment event body is invalid.");
    }
}
