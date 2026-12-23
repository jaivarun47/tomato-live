package com.tomato.live.payment;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.UUID;

record PaymentWebhookEvent(
        @NotNull @Pattern(regexp = "[A-Za-z0-9._:-]{1,128}") String id,
        @NotBlank @Size(max = 128) String type,
        @NotNull @Valid Data data) {

    record Data(
            @JsonProperty("order_id") @NotNull UUID orderId,
            @NotNull @Positive @Digits(integer = 10, fraction = 2) BigDecimal amount) {
    }
}
