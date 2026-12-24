package com.tomato.live.dispatch;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
record DispatchSettings(int radiusMeters, int offerSeconds, int retryMillis,
                        int pollMillis, int batchSize, long heartbeatSeconds) {

    DispatchSettings(@Value("${tomato.dispatch.radius-meters}") int radiusMeters,
                     @Value("${tomato.dispatch.offer-seconds}") int offerSeconds,
                     @Value("${tomato.dispatch.retry-millis}") int retryMillis,
                     @Value("${tomato.dispatch.poll-millis}") int pollMillis,
                     @Value("${tomato.dispatch.batch-size}") int batchSize,
                     @Value("${tomato.rider.heartbeat-timeout-seconds}") long heartbeatSeconds) {
        if (radiusMeters < 1 || radiusMeters > 100_000
                || offerSeconds < 1 || offerSeconds > 3600
                || retryMillis < 100 || retryMillis > 60_000
                || pollMillis < 50 || pollMillis > 10_000
                || batchSize < 1 || batchSize > 128) {
            throw new IllegalArgumentException("Dispatch configuration is outside its supported ranges.");
        }
        this.radiusMeters = radiusMeters;
        this.offerSeconds = offerSeconds;
        this.retryMillis = retryMillis;
        this.pollMillis = pollMillis;
        this.batchSize = batchSize;
        this.heartbeatSeconds = heartbeatSeconds;
    }
}
