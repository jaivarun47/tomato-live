package com.tomato.live.support;

import com.tomato.live.order.OrderStatus;
import com.tomato.live.support.SupportRepository.Facts;
import com.tomato.live.tracking.TrackingSnapshot;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

record SupportAnswers(List<String> required, List<String> optional) {

    private static final Pattern TIME_QUESTION = Pattern.compile(
            "\\b(late|lateness|delay|delayed|eta|when|time|long|taking|arrival|arrive)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern MOVEMENT_QUESTION = Pattern.compile(
            "\\b(move|moving|movement|stopped|stop|stuck|stationary)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAYMENT_QUESTION = Pattern.compile("\\b(pay|paid|payment)\\b", Pattern.CASE_INSENSITIVE);
    private static final String DEADLINE = "There is no promised delivery time on record, so I cannot tell whether it is late.";
    private static final String MOVEMENT = "A single location report cannot tell whether the rider is moving.";

    static SupportAnswers from(String question, Facts facts, TrackingSnapshot tracking, DelayClassification classification) {
        List<String> required = new ArrayList<>();
        List<String> optional = new ArrayList<>();
        required.add(switch (classification.stage()) {
            case AWAITING_PAYMENT -> "Your order is placed and is awaiting verified payment.";
            case AWAITING_RESTAURANT -> "Payment is verified and the order is awaiting restaurant acceptance.";
            case PREPARING -> "The restaurant has accepted your order, and preparation is the current stage.";
            case AWAITING_RIDER -> "Your order is ready and is awaiting a rider assignment.";
            case AWAITING_OFFER_ACCEPTANCE -> "Your order is ready and a rider offer is awaiting acceptance.";
            case RIDER_ASSIGNED -> "Your order is ready and a rider is assigned. Pickup has not been recorded yet.";
            case IN_TRANSIT -> "The rider has picked up your order and it is in transit.";
            case DELIVERED -> "Your order was delivered.";
            case CANCELLED -> "Your order was cancelled.";
        });
        if (classification.reason() != null) {
            required.add(switch (classification.reason()) {
                case OFFER_EXPIRED -> "An earlier rider offer expired.";
                case TRACKING_UNAVAILABLE -> "Rider tracking is temporarily unavailable.";
                case RIDER_LOCATION_STALE -> "The rider has no fresh location. Only a last-known point is available.";
                case RIDER_LOCATION_UNAVAILABLE -> "The rider has no fresh location and no last-known point is available.";
            });
        }
        boolean timeQuestion = TIME_QUESTION.matcher(question).find();
        boolean active = tracking.status() != OrderStatus.DELIVERED && tracking.status() != OrderStatus.CANCELLED;
        if (active && tracking.etaSeconds() != null) {
            required.add("The straight-line ETA is approximately " + tracking.etaSeconds() + " seconds.");
        } else if (active && timeQuestion) {
            required.add("A current arrival estimate is unavailable.");
        }
        required.add(DEADLINE);
        if (active && tracking.riderId() != null && tracking.riderLocation() != null) {
            (MOVEMENT_QUESTION.matcher(question).find() ? required : optional).add(MOVEMENT);
        }
        if (facts.paymentVerified() && classification.stage() != DelayClassification.Stage.AWAITING_RESTAURANT) {
            (PAYMENT_QUESTION.matcher(question).find() ? required : optional).add("Payment is verified.");
        }
        return new SupportAnswers(List.copyOf(required), List.copyOf(optional));
    }

    String fallback() {
        return String.join(" ", required);
    }

    /** Accepts only a composition of server-authored lines, including every required fact. */
    String validate(String content) {
        if (content.isBlank() || content.length() > 1_800) {
            return null;
        }
        List<String> lines = content.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
        Set<String> allowed = new HashSet<>(required);
        allowed.addAll(optional);
        Set<String> unique = new HashSet<>(lines);
        if (unique.size() != lines.size() || !unique.containsAll(required) || !allowed.containsAll(unique)) {
            return null;
        }
        return String.join(" ", lines);
    }
}
