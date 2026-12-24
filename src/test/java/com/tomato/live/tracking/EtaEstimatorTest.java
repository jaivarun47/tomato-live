package com.tomato.live.tracking;

import com.tomato.live.tracking.TrackingSnapshot.Position;
import org.junit.jupiter.api.Test;

import static com.tomato.live.order.OrderStatus.CANCELLED;
import static com.tomato.live.order.OrderStatus.DELIVERED;
import static com.tomato.live.order.OrderStatus.PICKED_UP;
import static com.tomato.live.order.OrderStatus.PLACED;
import static com.tomato.live.order.OrderStatus.READY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class EtaEstimatorTest {

    private static final Position ORIGIN = new Position(0, 0);
    private final EtaEstimator estimator = new EtaEstimator(20);

    @Test
    void estimatesBothLegsBeforePickupAndOnlyTheDirectLegAfterPickup() {
        Position restaurant = new Position(0, 0.02);
        Position destination = new Position(0, 0.01);
        assertThat(estimator.seconds(READY, ORIGIN, restaurant, destination)).isEqualTo(601);
        assertThat(estimator.seconds(PICKED_UP, ORIGIN, restaurant, destination)).isEqualTo(201);
        assertThat(new EtaEstimator(40).seconds(PICKED_UP, ORIGIN, restaurant, destination)).isEqualTo(101);
    }

    @Test
    void handlesCoincidentPointsAntimeridianAndAntipodes() {
        assertThat(estimator.seconds(READY, ORIGIN, ORIGIN, ORIGIN)).isZero();
        assertThat(estimator.seconds(PICKED_UP, new Position(0, 180), null, new Position(0, -180))).isZero();
        assertThat(estimator.seconds(PICKED_UP, new Position(0, 179.995), null, new Position(0, -179.995)))
                .isEqualTo(201);
        assertThat(estimator.seconds(PICKED_UP, ORIGIN, null, new Position(0, 180))).isEqualTo(3_602_716);
    }

    @Test
    void handlesMissingInputsAndTerminalStatus() {
        assertThat(estimator.seconds(PLACED, ORIGIN, ORIGIN, ORIGIN)).isNull();
        assertThat(estimator.seconds(READY, null, ORIGIN, ORIGIN)).isNull();
        assertThat(estimator.seconds(READY, ORIGIN, null, ORIGIN)).isNull();
        assertThat(estimator.seconds(PICKED_UP, ORIGIN, ORIGIN, null)).isNull();
        assertThat(estimator.seconds(CANCELLED, ORIGIN, ORIGIN, ORIGIN)).isNull();
        assertThat(estimator.seconds(DELIVERED, null, null, null)).isZero();
    }

    @Test
    void rejectsInvalidSpeed() {
        for (double speed : new double[]{-1, 0, 0.01, 151, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new EtaEstimator(speed));
        }
    }
}
