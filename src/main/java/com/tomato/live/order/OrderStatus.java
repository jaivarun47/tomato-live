package com.tomato.live.order;

import com.fasterxml.jackson.annotation.JsonCreator;

public enum OrderStatus {
    PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static OrderStatus fromJson(String name) {
        return valueOf(name);
    }

    boolean canTransitionTo(OrderStatus next) {
        return switch (this) {
            case PLACED -> next == ACCEPTED || next == CANCELLED;
            case ACCEPTED -> next == READY || next == CANCELLED;
            case READY -> next == PICKED_UP;
            case PICKED_UP -> next == DELIVERED;
            case DELIVERED, CANCELLED -> false;
        };
    }
}
