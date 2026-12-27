package com.tomato.live.dispatch;

import com.tomato.live.dispatch.DispatchRepository.Offer;
import com.tomato.live.dispatch.DispatchRepository.OfferStatus;
import com.tomato.live.dispatch.DispatchRepository.DueWork;
import com.tomato.live.demo.DemoScopes;
import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.web.ApiException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DispatchTransactions {

    private final DispatchRepository dispatch;
    private final DispatchSettings settings;
    private final DemoScopes scopes;

    DispatchTransactions(DispatchRepository dispatch, DispatchSettings settings, DemoScopes scopes) {
        this.dispatch = dispatch;
        this.settings = settings;
        this.scopes = scopes;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<Plan> prepare(ExecutionScope scope, UUID orderId) {
        if (!scopes.lockDispatch(scope)) {
            return Optional.empty();
        }
        var order = dispatch.lockOrder(scope, orderId);
        var work = dispatch.dueWork(scope, orderId);
        if (order.isEmpty() || work.isEmpty()) {
            return Optional.empty();
        }
        if (order.get().status() != OrderStatus.READY || dispatch.assignedRider(scope, orderId) != null) {
            dispatch.finish(scope, orderId);
            return Optional.empty();
        }
        int expired = dispatch.expire(scope, orderId, dispatch.now());
        return Optional.of(new Plan(scope, orderId, work.get(), order.get().lat(), order.get().lng(),
                dispatch.offeredThisRound(scope, orderId, work.get().round()), expired));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Reservation reserve(Plan plan, UUID rider, OffsetDateTime heartbeatDeadline) {
        ExecutionScope scope = plan.scope();
        if (!stillDue(plan)) {
            return Reservation.STALE;
        }
        Optional<Integer> capacity = dispatch.lockCapacity(scope, rider);
        if (!scopes.active(scope)) {
            return Reservation.STALE;
        }
        OffsetDateTime now = dispatch.now();
        if (capacity.isEmpty() || !now.isBefore(heartbeatDeadline) || dispatch.occupied(scope, rider, now) >= capacity.get()) {
            return Reservation.UNAVAILABLE;
        }
        OffsetDateTime expires = now.plusSeconds(settings.offerSeconds());
        dispatch.offer(scope, plan.orderId(), rider, plan.round(), now, expires);
        dispatch.reschedule(scope, plan.orderId(), plan.round(), expires);
        return Reservation.CREATED;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean retry(Plan plan, boolean resetRound) {
        ExecutionScope scope = plan.scope();
        if (!stillDue(plan)) {
            return false;
        }
        long nextRound = resetRound ? plan.round() + 1 : plan.round();
        dispatch.reschedule(scope, plan.orderId(), nextRound, dispatch.now().plusNanos(settings.retryMillis() * 1_000_000L));
        return true;
    }

    private boolean stillDue(Plan plan) {
        ExecutionScope scope = plan.scope();
        return scopes.lockDispatch(scope) && dispatch.lockOrder(scope, plan.orderId()).filter(order -> order.status() == OrderStatus.READY).isPresent()
                && dispatch.dueWork(scope, plan.orderId()).filter(plan.work()::equals).isPresent();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Acceptance accept(ExecutionScope scope, UUID riderId, UUID offerId) {
        if (!scopes.lockDispatch(scope)) {
            throw offerNotFound();
        }
        Offer original = dispatch.offer(scope, offerId).orElseThrow(DispatchTransactions::offerNotFound);
        if (!original.riderId().equals(riderId)) {
            throw new AccessDeniedException("This offer belongs to another rider.");
        }
        // Every dispatch mutation locks the order first, then at most one rider.
        var order = dispatch.lockOrder(scope, original.orderId()).orElseThrow(DispatchTransactions::offerNotFound);
        Offer offer = dispatch.offer(scope, offerId).orElseThrow(DispatchTransactions::offerNotFound);
        if (offer.status() == OfferStatus.ACCEPTED || offer.status() == OfferStatus.COMPLETED) {
            return new Acceptance(offer, false);
        }
        if (offer.status() == OfferStatus.EXPIRED || !dispatch.now().isBefore(offer.expiresAt())) {
            throw expired();
        }
        if (order.status() != OrderStatus.READY) {
            throw conflict("OFFER_NOT_ACTIONABLE", "The order is no longer available for this offer.");
        }
        int capacity = dispatch.lockCapacity(scope, riderId).orElseThrow(
                () -> conflict("OFFER_NOT_ACTIONABLE", "The rider is no longer eligible."));
        scopes.requireActive(scope);
        OffsetDateTime now = dispatch.now();
        if (!now.isBefore(offer.expiresAt())) {
            throw expired();
        }
        if (dispatch.occupied(scope, riderId, now) > capacity) {
            throw conflict("RIDER_CAPACITY_EXHAUSTED", "The rider does not have capacity for this offer.");
        }

        dispatch.accept(scope, offerId, now);
        dispatch.finish(scope, offer.orderId());
        return new Acceptance(offer, true);
    }

    public java.util.List<RiderOffer> offers(ExecutionScope scope, UUID riderId) {
        return dispatch.actionable(scope, riderId).stream()
                .map(offer -> new RiderOffer(offer.id(), offer.orderId())).toList();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UUID acceptForRider(ExecutionScope scope, UUID riderId, UUID offerId) {
        return accept(scope, riderId, offerId).offer().orderId();
    }

    public record RiderOffer(UUID id, UUID orderId) {}

    private static ApiException offerNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "The offer was not found.");
    }

    private static ApiException expired() {
        return conflict("OFFER_EXPIRED", "The offer has expired.");
    }

    private static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }

    record Plan(ExecutionScope scope, UUID orderId, DueWork work, double lat, double lng, Set<UUID> excluded, int expired) {
        long round() {
            return work.round();
        }
    }

    record Acceptance(Offer offer, boolean created) {
    }

    enum Reservation { CREATED, UNAVAILABLE, STALE }
}
