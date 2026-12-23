package com.tomato.live.order;

import jakarta.validation.constraints.NotNull;

record UpdateOrderStatusRequest(@NotNull OrderStatus status) {
}
