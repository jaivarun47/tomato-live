package com.tomato.live.payment;

import com.tomato.live.web.ApiError;
import com.tomato.live.web.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Validator;
import java.io.IOException;
import java.time.Instant;
import java.util.Collections;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@RestController
class PaymentWebhookController {

    private static final int MAX_BODY_BYTES = 16 * 1024;
    private static final String SIGNATURE_HEADER = "X-Signature";

    private final WebhookSignatureVerifier signatures;
    private final ObjectMapper json;
    private final Validator validator;
    private final PaymentService payments;

    PaymentWebhookController(WebhookSignatureVerifier signatures, ObjectMapper json,
                             Validator validator, PaymentService payments) {
        this.signatures = signatures;
        this.json = json;
        this.validator = validator;
        this.payments = payments;
    }

    @PostMapping(path = "/api/payments/webhook", consumes = "application/json", produces = "application/json")
    @Operation(summary = "Verify a signed payment webhook",
            description = "The provider signs the exact request bytes. Fresh, equivalent retries are acknowledged.",
            parameters = @Parameter(name = SIGNATURE_HEADER, in = ParameterIn.HEADER, required = true,
                    description = "t=<unix_seconds>,v1=<64 hex HMAC-SHA256 characters>"),
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = "application/json", schema = @Schema(implementation = PaymentWebhookEvent.class))))
    @ApiResponse(responseCode = "200", description = "Verified payment or equivalent retry", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "Malformed or unsupported event",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "401", description = "Invalid signature or timestamp outside the configured window",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "404", description = "Order not found",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "409", description = "Payment amount, order state, or event conflict",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "413", description = "Body exceeds 16 KiB",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "503", description = "Webhook verification is unconfigured",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    Acknowledgement receive(HttpServletRequest request) throws IOException {
        byte[] raw = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (raw.length > MAX_BODY_BYTES) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "PAYMENT_PAYLOAD_TOO_LARGE",
                    "The payment event exceeds the maximum body size.");
        }

        signatures.verify(Collections.list(request.getHeaders(SIGNATURE_HEADER)), raw, Instant.now());
        PaymentWebhookEvent event = readEvent(raw);
        if (!event.type().equals("payment.succeeded")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "UNSUPPORTED_PAYMENT_EVENT", "The payment event type is unsupported.");
        }

        payments.verifyPayment(event);
        return new Acknowledgement("verified");
    }

    private PaymentWebhookEvent readEvent(byte[] raw) {
        PaymentWebhookEvent event;
        try {
            event = json.readValue(raw, PaymentWebhookEvent.class);
        } catch (JacksonException ex) {
            throw invalidEvent();
        }
        if (event == null || !validator.validate(event).isEmpty()) {
            throw invalidEvent();
        }
        return event;
    }

    private static ApiException invalidEvent() {
        return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_PAYMENT_EVENT",
                "The payment event body is invalid.");
    }

    record Acknowledgement(String status) {
    }
}
