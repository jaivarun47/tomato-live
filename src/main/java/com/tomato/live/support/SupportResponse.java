package com.tomato.live.support;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.support.SupportRepository.DispatchState;
import com.tomato.live.support.SupportTools.TrackingEvidence;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

record SupportResponse(
        @JsonProperty("order_id") UUID orderId,
        String answer,
        @JsonProperty("order_status") OrderStatus orderStatus,
        @JsonProperty("fulfilment_stage") DelayClassification.Stage fulfilmentStage,
        @JsonProperty("delay_reason") DelayClassification.Reason delayReason,
        Lateness lateness,
        @JsonProperty("payment_verified") boolean paymentVerified,
        @JsonProperty("dispatch_state") DispatchState dispatchState,
        @JsonProperty("evidence_at") @JsonFormat(shape = JsonFormat.Shape.STRING) Instant evidenceAt,
        TrackingEvidence evidence,
        @JsonProperty("tools_used") List<String> toolsUsed,
        @JsonProperty("response_mode") Mode responseMode) {

    enum Mode { AI, FALLBACK }

    enum Lateness { NO_PROMISED_DEADLINE }
}
