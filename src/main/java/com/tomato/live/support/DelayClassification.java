package com.tomato.live.support;

import com.tomato.live.support.SupportRepository.DispatchState;
import com.tomato.live.support.SupportRepository.Facts;
import com.tomato.live.tracking.TrackingSnapshot;

record DelayClassification(Stage stage, Reason reason) {

    static DelayClassification from(Facts facts, TrackingSnapshot tracking) {
        Stage stage = switch (facts.order().status()) {
            case PLACED -> facts.paymentVerified() ? Stage.AWAITING_RESTAURANT : Stage.AWAITING_PAYMENT;
            case ACCEPTED -> Stage.PREPARING;
            case READY -> switch (facts.dispatch()) {
                case ASSIGNED -> Stage.RIDER_ASSIGNED;
                case OFFER_PENDING -> Stage.AWAITING_OFFER_ACCEPTANCE;
                default -> Stage.AWAITING_RIDER;
            };
            case PICKED_UP -> Stage.IN_TRANSIT;
            case DELIVERED -> Stage.DELIVERED;
            case CANCELLED -> Stage.CANCELLED;
        };
        Reason reason = switch (stage) {
            case AWAITING_RIDER -> facts.dispatch() == DispatchState.OFFER_EXPIRED ? Reason.OFFER_EXPIRED : null;
            case RIDER_ASSIGNED, IN_TRANSIT -> trackingReason(tracking);
            default -> null;
        };
        return new DelayClassification(stage, reason);
    }

    private static Reason trackingReason(TrackingSnapshot snapshot) {
        if (snapshot.riderId() == null) {
            return null;
        }
        if (snapshot.riderOnline() == null) {
            return Reason.TRACKING_UNAVAILABLE;
        }
        if (!snapshot.riderOnline()) {
            return snapshot.riderLocationUpdatedAt() == null ? Reason.RIDER_LOCATION_UNAVAILABLE : Reason.RIDER_LOCATION_STALE;
        }
        return null;
    }

    enum Stage {
        AWAITING_PAYMENT, AWAITING_RESTAURANT, PREPARING, AWAITING_RIDER, AWAITING_OFFER_ACCEPTANCE,
        RIDER_ASSIGNED, IN_TRANSIT, DELIVERED, CANCELLED
    }

    enum Reason { OFFER_EXPIRED, RIDER_LOCATION_STALE, RIDER_LOCATION_UNAVAILABLE, TRACKING_UNAVAILABLE }
}
