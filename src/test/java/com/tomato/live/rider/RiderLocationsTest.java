package com.tomato.live.rider;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class RiderLocationsTest {

    @Test
    void validatesTheConfiguredHeartbeatTimeout() {
        for (long invalid : new long[] {-1, 0, 86_401}) {
            assertThatIllegalArgumentException().isThrownBy(() -> new RiderLocations(null, invalid));
        }
    }

    @Test
    void rejectsInvalidSearchInputsBeforeAccessingRedis() {
        RiderLocations locations = new RiderLocations(null, 60);
        assertThatIllegalArgumentException().isThrownBy(() -> locations.nearby(Double.NaN, 0, 10));
        assertThatIllegalArgumentException().isThrownBy(() -> locations.nearby(90, 0, 10));
        assertThatIllegalArgumentException().isThrownBy(() -> locations.nearby(0, 181, 10));
        assertThatIllegalArgumentException().isThrownBy(() -> locations.nearby(0, 0, Double.POSITIVE_INFINITY));
        assertThatIllegalArgumentException().isThrownBy(() -> locations.nearby(0, 0, 0));
    }
}
