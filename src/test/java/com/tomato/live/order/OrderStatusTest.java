package com.tomato.live.order;

import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static com.tomato.live.order.OrderStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

class OrderStatusTest {

    @Test
    void permitsOnlyTheLifecycleEdges() {
        Map<OrderStatus, Set<OrderStatus>> allowed = Map.of(
                PLACED, Set.of(ACCEPTED, CANCELLED),
                ACCEPTED, Set.of(READY, CANCELLED),
                READY, Set.of(PICKED_UP),
                PICKED_UP, Set.of(DELIVERED),
                DELIVERED, Set.of(),
                CANCELLED, Set.of());
        for (OrderStatus current : OrderStatus.values()) {
            for (OrderStatus target : OrderStatus.values()) {
                assertThat(current.canTransitionTo(target)).as("%s -> %s", current, target)
                        .isEqualTo(allowed.get(current).contains(target));
            }
        }
    }
}
