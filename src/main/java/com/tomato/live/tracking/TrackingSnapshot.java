package com.tomato.live.tracking;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.order.OrderStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.ALWAYS)
public record TrackingSnapshot(
        @JsonProperty("order_id") UUID orderId,
        OrderStatus status,
        @JsonProperty("rider_id") @Schema(nullable = true) UUID riderId,
        @JsonProperty("rider_location") @Schema(nullable = true) Position riderLocation,
        @JsonProperty("rider_location_updated_at") @JsonFormat(shape = JsonFormat.Shape.STRING)
        @Schema(nullable = true, type = "string", format = "date-time") Instant riderLocationUpdatedAt,
        @JsonProperty("rider_online") @Schema(nullable = true) Boolean riderOnline,
        @JsonProperty("eta_seconds") @Schema(nullable = true, minimum = "0") Long etaSeconds) {

    boolean terminal() {
        return status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED;
    }

    public record Position(double lat, double lng) {
    }
}
