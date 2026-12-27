package com.tomato.live.order;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record OrderResponse(
        UUID id,
        OrderStatus status,
        BigDecimal total,
        @JsonProperty("customer_id") UUID customerId,
        @JsonProperty("restaurant_id") UUID restaurantId,
        @JsonProperty("delivery_lat") BigDecimal deliveryLat,
        @JsonProperty("delivery_lng") BigDecimal deliveryLng,
        @JsonProperty("created_at") Instant createdAt,
        @JsonProperty("updated_at") Instant updatedAt,
        @JsonProperty("rider_id") @JsonInclude(JsonInclude.Include.NON_NULL) UUID riderId) {

    static OrderResponse from(CustomerOrder order, UUID riderId) {
        return new OrderResponse(order.getId(), order.getStatus(), order.getTotal(), order.getCustomerId(),
                order.getRestaurantId(), order.getDeliveryLat(), order.getDeliveryLng(),
                order.getCreatedAt(), order.getUpdatedAt(), riderId);
    }
}
