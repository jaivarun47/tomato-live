package com.tomato.live.order;

import com.tomato.live.actor.ActorRepository;
import com.tomato.live.actor.ActorRole;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.dispatch.DispatchRepository;
import com.tomato.live.payment.VerifiedPaymentRepository;
import com.tomato.live.web.ApiException;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {

    private final OrderRepository orders;
    private final ActorRepository actors;
    private final VerifiedPaymentRepository payments;
    private final DispatchRepository dispatch;

    OrderService(OrderRepository orders, ActorRepository actors, VerifiedPaymentRepository payments,
                 DispatchRepository dispatch) {
        this.orders = orders;
        this.actors = actors;
        this.payments = payments;
        this.dispatch = dispatch;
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
        return inserted ? new Creation(OrderResponse.from(order, null), true) : replay(order, request);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public OrderResponse get(AuthenticatedActor caller, UUID id) {
        CustomerOrder order = orders.findById(id).orElseThrow(OrderService::notFound);
        UUID riderId = dispatch.assignedRider(id);
        if (caller.role() != ActorRole.ADMIN && !owns(caller, order, riderId)) {
            throw new AccessDeniedException("The order belongs to another actor.");
        }
        return OrderResponse.from(order, riderId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public OrderResponse updateStatus(AuthenticatedActor caller, UUID id, OrderStatus target) {
        if (!canRequestStatus(caller.role(), target)) {
            throw new AccessDeniedException("This actor cannot request the target status.");
        }

        CustomerOrder order = orders.findByIdForUpdate(id).orElseThrow(OrderService::notFound);
        UUID riderId = dispatch.assignedRider(id);
        if (!owns(caller, order, riderId)) {
            throw new AccessDeniedException("The order belongs to another actor.");
        }

        OrderStatus current = order.getStatus();
        if (current == target) {
            return OrderResponse.from(order, riderId);
        }
        if (!current.canTransitionTo(target)
                || (caller.role() == ActorRole.CUSTOMER && current != OrderStatus.PLACED)) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_ORDER_TRANSITION",
                    "Cannot change order status from " + current + " to " + target + ".");
        }

        if (target == OrderStatus.ACCEPTED && !payments.existsForOrder(id)) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_PAYMENT_REQUIRED",
                    "The order must have a verified payment before acceptance.");
        }
        order.changeStatus(target);
        if (target == OrderStatus.READY) {
            dispatch.registerReady(id);
        } else if (target == OrderStatus.DELIVERED) {
            dispatch.complete(id, riderId);
        }
        return OrderResponse.from(order, riderId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentOrder lockForPayment(UUID id) {
        CustomerOrder order = orders.findByIdForUpdate(id).orElseThrow(OrderService::notFound);
        return new PaymentOrder(order.getStatus(), order.getTotal());
    }

    public record PaymentOrder(OrderStatus status, BigDecimal total) {
    }

    private boolean hasActorRole(UUID id, ActorRole expected) {
        return actors.findById(id).filter(actor -> actor.getRole() == expected).isPresent();
    }

    private static boolean owns(AuthenticatedActor caller, CustomerOrder order, UUID riderId) {
        return switch (caller.role()) {
            case CUSTOMER -> caller.id().equals(order.getCustomerId());
            case RESTAURANT -> caller.id().equals(order.getRestaurantId());
            case RIDER -> caller.id().equals(riderId);
            case ADMIN -> false;
        };
    }

    private static boolean canRequestStatus(ActorRole role, OrderStatus target) {
        return switch (role) {
            case CUSTOMER -> target == OrderStatus.CANCELLED;
            case RESTAURANT -> target == OrderStatus.ACCEPTED || target == OrderStatus.READY
                    || target == OrderStatus.CANCELLED;
            case RIDER -> target == OrderStatus.PICKED_UP || target == OrderStatus.DELIVERED;
            case ADMIN -> false;
        };
    }

    private Creation replay(CustomerOrder order, CreateOrderRequest request) {
        if (!order.getRestaurantId().equals(request.restaurantId())
                || order.getTotal().compareTo(request.total()) != 0
                || order.getDeliveryLat().compareTo(request.deliveryLat()) != 0
                || order.getDeliveryLng().compareTo(request.deliveryLng()) != 0) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT",
                    "This Idempotency-Key is already associated with different order details.");
        }
        return new Creation(OrderResponse.from(order, dispatch.assignedRider(order.getId())), false);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "The requested resource was not found.");
    }

    record Creation(OrderResponse order, boolean created) {
    }
}
