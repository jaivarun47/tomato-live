package com.tomato.live.support;

import com.tomato.live.order.OrderStatus;
import com.tomato.live.support.SupportRepository.DispatchState;
import com.tomato.live.support.SupportRepository.Facts;
import com.tomato.live.tracking.TrackingProjection.Order;
import com.tomato.live.tracking.TrackingSnapshot;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class SupportPolicyTest {

    @Test
    void terminalStateTakesPrecedenceOverHistoricalOfferAndPresence() {
        UUID orderId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        Instant now = Instant.now();
        Facts facts = new Facts(new Order(orderId, OrderStatus.DELIVERED, riderId, null, null),
                true, DispatchState.COMPLETED, now.minusSeconds(9_000), now, now);
        TrackingSnapshot snapshot = new TrackingSnapshot(orderId, OrderStatus.DELIVERED, riderId, null, null, null, 0L);
        DelayClassification result = DelayClassification.from(facts, snapshot);
        assertThat(result.stage()).isEqualTo(DelayClassification.Stage.DELIVERED);
        assertThat(result.reason()).isNull();
        assertThat(SupportAnswers.from("Why was it late?", facts, snapshot, result).fallback())
                .contains("delivered", "no promised delivery time");
    }

    @Test
    void missingCredentialsPreventAnyModelRequest() {
        try (var fixture = new MockSupportProvider()) {
            SupportModel model = new SupportModel(new ObjectMapper(), true, fixture.baseUrl(),
                    "", "mock", 15, 3, 1);
            try {
                assertThat(model.answer("Where?", null, null, model.deadline(System.nanoTime())).outcome())
                        .isEqualTo(SupportModel.Outcome.NOT_CONFIGURED);
                assertThat(fixture.requests).isEmpty();
            } finally {
                model.close();
            }
        }
    }
}
