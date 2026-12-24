package com.tomato.live.rider;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;

record UpdateRiderLocationRequest(
        @NotNull @DecimalMin("-" + RiderLocations.MAX_LATITUDE)
        @DecimalMax(RiderLocations.MAX_LATITUDE) BigDecimal lat,
        @NotNull @DecimalMin("-180") @DecimalMax("180") BigDecimal lng) {
}
