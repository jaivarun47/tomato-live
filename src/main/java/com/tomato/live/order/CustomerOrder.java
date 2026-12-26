package com.tomato.live.order;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Entity
@Table(name = "orders")
class CustomerOrder {

    @Id
    private UUID id;

    @Column(nullable = false, updatable = false)
    private UUID customerId;

    @Column(nullable = false, updatable = false)
    private UUID restaurantId;

    @Column(nullable = false, updatable = false, precision = 12, scale = 2)
    private BigDecimal total;

    @Column(nullable = false, updatable = false, precision = 10, scale = 8)
    private BigDecimal deliveryLat;

    @Column(nullable = false, updatable = false, precision = 11, scale = 8)
    private BigDecimal deliveryLng;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private OrderStatus status;

    @Column(nullable = false, updatable = false, length = 128)
    private String idempotencyKey;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    protected CustomerOrder() {
    }

    static CustomerOrder restored(UUID id, UUID customerId, UUID restaurantId, BigDecimal total,
                                  BigDecimal deliveryLat, BigDecimal deliveryLng, OrderStatus status,
                                  Instant createdAt, Instant updatedAt) {
        CustomerOrder order = new CustomerOrder();
        order.id = id;
        order.customerId = customerId;
        order.restaurantId = restaurantId;
        order.total = total;
        order.deliveryLat = deliveryLat;
        order.deliveryLng = deliveryLng;
        order.status = status;
        order.createdAt = createdAt;
        order.updatedAt = updatedAt;
        return order;
    }

    void changeStatus(OrderStatus next) {
        status = next;
        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        if (now.isAfter(updatedAt)) {
            updatedAt = now;
        }
    }

    UUID getId() {
        return id;
    }

    UUID getCustomerId() {
        return customerId;
    }

    UUID getRestaurantId() {
        return restaurantId;
    }

    BigDecimal getTotal() {
        return total;
    }

    BigDecimal getDeliveryLat() {
        return deliveryLat;
    }

    BigDecimal getDeliveryLng() {
        return deliveryLng;
    }

    OrderStatus getStatus() {
        return status;
    }

    Instant getCreatedAt() {
        return createdAt;
    }

    Instant getUpdatedAt() {
        return updatedAt;
    }
}
