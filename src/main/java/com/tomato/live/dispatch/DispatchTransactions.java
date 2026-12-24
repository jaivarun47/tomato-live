package com.tomato.live.dispatch;

import com.tomato.live.dispatch.DispatchRepository.Offer;
import com.tomato.live.dispatch.DispatchRepository.OfferStatus;
import com.tomato.live.dispatch.DispatchRepository.DueWork;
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
class DispatchTransactions {

    private final DispatchRepository dispatch;
    private final DispatchSettings settings;

    DispatchTransactions(DispatchRepository dispatch, DispatchSettings settings) {
        this.dispatch = dispatch;
        this.settings = settings;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<Plan> prepare(UUID orderId) {
        var order = dispatch.lockOrder(orderId);
        var work = dispatch.dueWork(orderId);
        if (order.isEmpty() || work.isEmpty()) {
            return Optional.empty();
        }
        if (order.get().status() != OrderStatus.READY || dispatch.assignedRider(orderId) != null) {
            dispatch.finish(orderId);
            return Optional.empty();
        }
        int expired = dispatch.expire(orderId, dispatch.now());
        return Optional.of(new Plan(orderId, work.get(), order.get().lat(), order.get().lng(),
                dispatch.offeredThisRound(orderId, work.get().round()), expired));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Reservation reserve(Plan plan, UUID rider, OffsetDateTime heartbeatDeadline) {
        if (!stillDue(plan)) {
            return Reservation.STALE;
        }
        Optional<Integer> capacity = dispatch.lockCapacity(rider);
        OffsetDateTime now = dispatch.now();
        if (capacity.isEmpty() || !now.isBefore(heartbeatDeadline) || dispatch.occupied(rider, now) >= capacity.get()) {
            return Reservation.UNAVAILABLE;
        }
        OffsetDateTime expires = now.plusSeconds(settings.offerSeconds());
        dispatch.offer(plan.orderId(), rider, plan.round(), now, expires);
        dispatch.reschedule(plan.orderId(), plan.round(), expires);
        return Reservation.CREATED;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean retry(Plan plan, boolean resetRound) {
        if (!stillDue(plan)) {
            return false;
        }
        long nextRound = resetRound ? plan.round() + 1 : plan.round();
        dispatch.reschedule(plan.orderId(), nextRound, dispatch.now().plusNanos(settings.retryMillis() * 1_000_000L));
        return true;
    }

    private boolean stillDue(Plan plan) {
        return dispatch.lockOrder(plan.orderId()).filter(order -> order.status() == OrderStatus.READY).isPresent()
                && dispatch.dueWork(plan.orderId()).filter(plan.work()::equals).isPresent();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Acceptance accept(UUID riderId, UUID offerId) {
        Offer original = dispatch.offer(offerId).orElseThrow(DispatchTransactions::offerNotFound);
        if (!original.riderId().equals(riderId)) {
            throw new AccessDeniedException("This offer belongs to another rider.");
        }
        // Every dispatch mutation locks the order first, then at most one rider.
        var order = dispatch.lockOrder(original.orderId()).orElseThrow(DispatchTransactions::offerNotFound);
        Offer offer = dispatch.offer(offerId).orElseThrow(DispatchTransactions::offerNotFound);
        if (offer.status() == OfferStatus.ACCEPTED || offer.status() == OfferStatus.COMPLETED) {
            return new Acceptance(offer, false);
        }
        if (offer.status() == OfferStatus.EXPIRED || !dispatch.now().isBefore(offer.expiresAt())) {
            throw expired();
        }
        if (order.status() != OrderStatus.READY) {
            throw conflict("OFFER_NOT_ACTIONABLE", "The order is no longer available for this offer.");
        }
        int capacity = dispatch.lockCapacity(riderId).orElseThrow(
                () -> conflict("OFFER_NOT_ACTIONABLE", "The rider is no longer eligible."));
        OffsetDateTime now = dispatch.now();
        if (!now.isBefore(offer.expiresAt())) {
            throw expired();
        }
        if (dispatch.occupied(riderId, now) > capacity) {
            throw conflict("RIDER_CAPACITY_EXHAUSTED", "The rider does not have capacity for this offer.");
        }

        dispatch.accept(offerId, now);
        dispatch.finish(offer.orderId());
        return new Acceptance(offer, true);
    }

    private static ApiException offerNotFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "OFFER_NOT_FOUND", "The offer was not found.");
    }

    private static ApiException expired() {
        return conflict("OFFER_EXPIRED", "The offer has expired.");
    }

    private static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message);
    }

    record Plan(UUID orderId, DueWork work, double lat, double lng, Set<UUID> excluded, int expired) {
        long round() {
            return work.round();
        }
    }

    record Acceptance(Offer offer, boolean created) {
    }

    enum Reservation { CREATED, UNAVAILABLE, STALE }
}
