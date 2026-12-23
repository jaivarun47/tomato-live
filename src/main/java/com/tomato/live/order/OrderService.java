package com.tomato.live.order;

import com.tomato.live.actor.ActorRepository;
import com.tomato.live.actor.ActorRole;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.web.ApiException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class OrderService {

    private final OrderRepository orders;
    private final ActorRepository actors;

    OrderService(OrderRepository orders, ActorRepository actors) {
        this.orders = orders;
        this.actors = actors;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Creation create(AuthenticatedActor caller, String key, CreateOrderRequest request) {
        if (caller.role() != ActorRole.CUSTOMER || !hasActorRole(caller.id(), ActorRole.CUSTOMER)) {
            throw new AccessDeniedException("Order creation requires a customer.");
        }

        Optional<CustomerOrder> existing = orders.findByCustomerIdAndIdempotencyKey(caller.id(), key);
        if (existing.isPresent()) {
            return replay(existing.get(), request);
        }

        if (!hasActorRole(request.restaurantId(), ActorRole.RESTAURANT)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_RESTAURANT", "restaurant_id must refer to a restaurant.");
        }

        boolean inserted = orders.insertIfNew(UUID.randomUUID(), caller.id(), request.restaurantId(),
                request.total(), request.deliveryLat(), request.deliveryLng(), key) == 1;
        // READ COMMITTED gives this statement a new snapshot if a competing insert won.
        CustomerOrder order = orders.findByCustomerIdAndIdempotencyKey(caller.id(), key).orElseThrow();
        return inserted ? new Creation(OrderResponse.from(order), true) : replay(order, request);
    }

    @Transactional(readOnly = true)
    public OrderResponse get(AuthenticatedActor caller, UUID id) {
        CustomerOrder order = orders.findById(id).orElseThrow(OrderService::notFound);
        if (caller.role() != ActorRole.ADMIN && !owns(caller, order)) {
            throw new AccessDeniedException("The order belongs to another actor.");
        }
        return OrderResponse.from(order);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public OrderResponse updateStatus(AuthenticatedActor caller, UUID id, OrderStatus target) {
        if (!canRequestStatus(caller.role(), target)) {
            throw new AccessDeniedException("This actor cannot request the target status.");
        }

        CustomerOrder order = orders.findByIdForUpdate(id).orElseThrow(OrderService::notFound);
        if (!owns(caller, order)) {
            throw new AccessDeniedException("The order belongs to another actor.");
        }

        OrderStatus current = order.getStatus();
        if (current == target) {
            return OrderResponse.from(order);
        }
        if (!current.canTransitionTo(target)
                || (caller.role() == ActorRole.CUSTOMER && current != OrderStatus.PLACED)) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_ORDER_TRANSITION",
                    "Cannot change order status from " + current + " to " + target + ".");
        }

        order.changeStatus(target);
        return OrderResponse.from(order);
    }

    private boolean hasActorRole(UUID id, ActorRole expected) {
        return actors.findById(id).filter(actor -> actor.getRole() == expected).isPresent();
    }

    private static boolean owns(AuthenticatedActor caller, CustomerOrder order) {
        return switch (caller.role()) {
            case CUSTOMER -> caller.id().equals(order.getCustomerId());
            case RESTAURANT -> caller.id().equals(order.getRestaurantId());
            case RIDER, ADMIN -> false;
        };
    }

    private static boolean canRequestStatus(ActorRole role, OrderStatus target) {
        return switch (role) {
            case CUSTOMER -> target == OrderStatus.CANCELLED;
            case RESTAURANT -> target == OrderStatus.ACCEPTED || target == OrderStatus.READY
                    || target == OrderStatus.CANCELLED;
            case RIDER, ADMIN -> false;
        };
    }

    private static Creation replay(CustomerOrder order, CreateOrderRequest request) {
        if (!order.getRestaurantId().equals(request.restaurantId())
                || order.getTotal().compareTo(request.total()) != 0
                || order.getDeliveryLat().compareTo(request.deliveryLat()) != 0
                || order.getDeliveryLng().compareTo(request.deliveryLng()) != 0) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT",
                    "This Idempotency-Key is already associated with different order details.");
        }
        return new Creation(OrderResponse.from(order), false);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "The requested resource was not found.");
    }

    record Creation(OrderResponse order, boolean created) {
    }
}
