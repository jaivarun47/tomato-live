package com.tomato.live.order;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.util.UUID;

public record CreateOrderRequest(
        @JsonProperty("restaurant_id") @NotNull UUID restaurantId,
        @NotNull @Positive @Digits(integer = 10, fraction = 2) BigDecimal total,
        @JsonProperty("delivery_lat") @NotNull @Digits(integer = 2, fraction = 8)
        @DecimalMin("-90") @DecimalMax("90") BigDecimal deliveryLat,
        @JsonProperty("delivery_lng") @NotNull @Digits(integer = 3, fraction = 8)
        @DecimalMin("-180") @DecimalMax("180") BigDecimal deliveryLng) {
}
