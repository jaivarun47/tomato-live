package com.tomato.live.actor;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;

record EvaluationActorsRequest(
        @NotNull @Min(0) @Max(1000) Integer riders,
        @NotNull @Min(0) @Max(1000) Integer restaurants,
        @NotNull @Min(0) @Max(1000) Integer customers,
        @NotNull @Valid Near near,
        @JsonProperty("rider_capacity") @NotNull @Positive Integer riderCapacity) {

    record Near(
            @NotNull @DecimalMin("-90") @DecimalMax("90") BigDecimal lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") BigDecimal lng) {
    }
}
