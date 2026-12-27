package com.tomato.live.order;

import com.tomato.live.actor.ActorRole;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.demo.DemoScopes;
import com.tomato.live.demo.ExecutionScope;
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
    private final DemoOrders demoOrders;
    private final DemoScopes scopes;
    private final VerifiedPaymentRepository payments;
    private final DispatchRepository dispatch;

    OrderService(OrderRepository orders, DemoOrders demoOrders, DemoScopes scopes,
                 VerifiedPaymentRepository payments, DispatchRepository dispatch) {
        this.orders = orders;
        this.demoOrders = demoOrders;
        this.scopes = scopes;
        this.payments = payments;
        this.dispatch = dispatch;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Creation create(AuthenticatedActor caller, String key, CreateOrderRequest request) {
        ExecutionScope scope = caller.scope();
        if (caller.role() != ActorRole.CUSTOMER || !scopes.hasActor(scope, caller.id(), ActorRole.CUSTOMER)) {
            throw new AccessDeniedException("Order creation requires a customer.");
        }

        if (!scope.legacy()) {
            demoOrders.lockAdmission(scope);
            scopes.requireActive(scope);
        }
        Optional<CustomerOrder> existing = byKey(caller, key);
        if (existing.isPresent()) {
            return replay(scope, existing.get(), request);
        }

        if (!scopes.hasActor(scope, request.restaurantId(), ActorRole.RESTAURANT)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_RESTAURANT", "restaurant_id must refer to a restaurant.");
        }

        int inserted = scope.legacy() ? orders.insertIfNew(UUID.randomUUID(), caller.id(), request.restaurantId(),
                request.total(), request.deliveryLat(), request.deliveryLng(), key)
                : demoOrders.insert(scope, caller.id(), key, request);
        // READ COMMITTED gives this statement a new snapshot if a competing insert won.
        CustomerOrder order = byKey(caller, key).orElseThrow();
        return inserted == 1 ? new Creation(OrderResponse.from(order, null), true) : replay(scope, order, request);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public OrderResponse get(AuthenticatedActor caller, UUID id) {
        CustomerOrder order = find(caller.scope(), id, false);
        UUID riderId = dispatch.assignedRider(caller.scope(), id);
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

        ExecutionScope scope = caller.scope();
        CustomerOrder order = find(scope, id, true);
        scopes.requireActive(scope);
        UUID riderId = dispatch.assignedRider(scope, id);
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

        if (target == OrderStatus.ACCEPTED && !payments.existsForOrder(scope, id)) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_PAYMENT_REQUIRED",
                    "The order must have a verified payment before acceptance.");
        }
        order.changeStatus(target);
        if (!scope.legacy()) {
            demoOrders.saveStatus(scope, order);
        }
        if (target == OrderStatus.READY) {
            dispatch.registerReady(scope, id);
        } else if (target == OrderStatus.DELIVERED) {
            dispatch.complete(scope, id, riderId);
        }
        return OrderResponse.from(order, riderId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public PaymentOrder lockForPayment(ExecutionScope scope, UUID id) {
        CustomerOrder order = find(scope, id, true);
        scopes.requireActive(scope);
        return new PaymentOrder(order.getStatus(), order.getTotal());
    }

    public record PaymentOrder(OrderStatus status, BigDecimal total) {
    }

    private Optional<CustomerOrder> byKey(AuthenticatedActor caller, String key) {
        return caller.scope().legacy() ? orders.findByCustomerIdAndIdempotencyKey(caller.id(), key)
                : demoOrders.byKey(caller.scope(), caller.id(), key);
    }

    private CustomerOrder find(ExecutionScope scope, UUID id, boolean lock) {
        Optional<CustomerOrder> order = scope.legacy()
                ? (lock ? orders.findByIdForUpdate(id) : orders.findById(id))
                : demoOrders.find(scope, id, lock);
        return order.orElseThrow(OrderService::notFound);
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

    private Creation replay(ExecutionScope scope, CustomerOrder order, CreateOrderRequest request) {
        if (!order.getRestaurantId().equals(request.restaurantId())
                || order.getTotal().compareTo(request.total()) != 0
                || order.getDeliveryLat().compareTo(request.deliveryLat()) != 0
                || order.getDeliveryLng().compareTo(request.deliveryLng()) != 0) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT",
                    "This Idempotency-Key is already associated with different order details.");
        }
        return new Creation(OrderResponse.from(order, dispatch.assignedRider(scope, order.getId())), false);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "The requested resource was not found.");
    }

    public record Creation(OrderResponse order, boolean created) {
    }
}
