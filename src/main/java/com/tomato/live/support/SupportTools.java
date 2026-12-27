package com.tomato.live.support;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.support.SupportRepository.DispatchState;
import com.tomato.live.support.SupportRepository.Facts;
import com.tomato.live.tracking.TrackingProjection;
import com.tomato.live.tracking.TrackingSnapshot;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
class SupportTools {

    private final SupportRepository repository;
    private final TrackingProjection tracking;
    private final MeterRegistry meters;

    SupportTools(SupportRepository repository, TrackingProjection tracking, MeterRegistry meters) {
        this.repository = repository;
        this.tracking = tracking;
        this.meters = meters;
    }

    Session open(UUID order, ExecutionScope scope, UUID customer, String question) {
        return new Session(scope, repository.owned(scope, order, customer), question);
    }

    final class Session {
        private final Facts facts;
        private final ExecutionScope scope;
        private final String question;
        private final Map<Tool, Object> results = new EnumMap<>(Tool.class);
        private TrackingSnapshot snapshot;
        private DelayClassification classification;
        private SupportAnswers answers;

        private Session(ExecutionScope scope, Facts facts, String question) {
            this.scope = scope;
            this.facts = facts;
            this.question = question;
        }

        Object execute(Tool tool) {
            Object result = results.get(tool);
            if (result != null) {
                return result;
            }
            result = switch (tool) {
                case ORDER -> new OrderEvidence(facts.order().status(), facts.paymentVerified(),
                        facts.createdAt(), facts.updatedAt(), facts.observedAt());
                case DISPATCH -> new DispatchEvidence(facts.dispatch(), facts.order().riderId() != null);
                case TRACKING -> {
                    snapshot = tracking.read(scope, facts.order());
                    yield TrackingEvidence.from(snapshot);
                }
                case DELAY -> {
                    execute(Tool.ORDER);
                    execute(Tool.DISPATCH);
                    execute(Tool.TRACKING);
                    classification = DelayClassification.from(facts, snapshot);
                    answers = SupportAnswers.from(question, facts, snapshot, classification);
                    yield new DelayEvidence(classification.stage(), classification.reason(), answers);
                }
            };
            results.put(tool, result);
            meters.counter("tomato.support.tools", "tool", tool.function).increment();
            return result;
        }

        SupportAnswers prepare() {
            execute(Tool.DELAY);
            return answers;
        }

        SupportResponse response(String answer, SupportResponse.Mode mode) {
            return new SupportResponse(facts.order().id(), answer, facts.order().status(), classification.stage(),
                    classification.reason(), SupportResponse.Lateness.NO_PROMISED_DEADLINE,
                    facts.paymentVerified(), facts.dispatch(), facts.observedAt(),
                    (TrackingEvidence) execute(Tool.TRACKING),
                    results.keySet().stream().map(tool -> tool.function).toList(), mode);
        }
    }

    enum Tool {
        ORDER("get_order_status", "Read the order lifecycle, payment verification and order timestamps"),
        DISPATCH("get_dispatch_status", "Read the current dispatch offer or accepted assignment state"),
        TRACKING("get_tracking_snapshot", "Read rider assignment, presence, location freshness and ETA"),
        DELAY("classify_delay", "Read the deterministic classification and approved answer lines");

        final String function;
        final String description;

        Tool(String function, String description) {
            this.function = function;
            this.description = description;
        }

        static Tool named(String name) {
            for (Tool tool : values()) {
                if (tool.function.equals(name)) {
                    return tool;
                }
            }
            return null;
        }
    }

    record OrderEvidence(@JsonProperty("order_status") OrderStatus status,
                         @JsonProperty("payment_verified") boolean paymentVerified,
                         @JsonProperty("created_at") @JsonFormat(shape = JsonFormat.Shape.STRING) Instant createdAt,
                         @JsonProperty("updated_at") @JsonFormat(shape = JsonFormat.Shape.STRING) Instant updatedAt,
                         @JsonProperty("evidence_at") @JsonFormat(shape = JsonFormat.Shape.STRING) Instant observedAt) {
    }

    record DispatchEvidence(@JsonProperty("dispatch_state") DispatchState dispatch,
                            @JsonProperty("rider_assigned") boolean assigned) {
    }

    record DelayEvidence(@JsonProperty("fulfilment_stage") DelayClassification.Stage stage,
                         @JsonProperty("delay_reason") DelayClassification.Reason reason,
                         @JsonProperty("answer_lines") SupportAnswers answers) {
    }

    record TrackingEvidence(@JsonProperty("rider_assigned") boolean assigned,
                            @JsonProperty("rider_online") Boolean online,
                            @JsonProperty("location_state") LocationState locationState,
                            @JsonProperty("rider_location_updated_at") @JsonFormat(shape = JsonFormat.Shape.STRING)
                            Instant updatedAt,
                            @JsonProperty("eta_seconds") Long etaSeconds) {

        static TrackingEvidence from(TrackingSnapshot snapshot) {
            LocationState state;
            if (snapshot.riderLocationUpdatedAt() != null) {
                state = Boolean.TRUE.equals(snapshot.riderOnline()) ? LocationState.FRESH : LocationState.LAST_KNOWN;
            } else if (snapshot.riderId() == null || snapshot.status() == OrderStatus.DELIVERED
                    || snapshot.status() == OrderStatus.CANCELLED) {
                state = LocationState.NOT_APPLICABLE;
            } else {
                state = LocationState.UNAVAILABLE;
            }
            return new TrackingEvidence(snapshot.riderId() != null, snapshot.riderOnline(), state,
                    snapshot.riderLocationUpdatedAt(), snapshot.etaSeconds());
        }
    }

    enum LocationState { FRESH, LAST_KNOWN, UNAVAILABLE, NOT_APPLICABLE }
}
