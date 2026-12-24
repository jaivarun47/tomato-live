package com.tomato.live.tracking;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
record TrackingSettings(int maxConnections, Duration lifetime, Duration poll, Duration keepalive) {

    @Autowired
    TrackingSettings(@Value("${tomato.tracking.max-connections}") int maxConnections,
                     @Value("${tomato.tracking.lifetime-seconds}") long lifetimeSeconds,
                     @Value("${tomato.tracking.poll-millis}") long pollMillis,
                     @Value("${tomato.tracking.keepalive-seconds}") long keepaliveSeconds) {
        this(maxConnections, Duration.ofSeconds(lifetimeSeconds), Duration.ofMillis(pollMillis),
                Duration.ofSeconds(keepaliveSeconds));
        if (maxConnections < 1 || maxConnections > 4096 || lifetimeSeconds < 1 || lifetimeSeconds > 3600
                || pollMillis < 50 || pollMillis > 5000 || keepaliveSeconds < 1 || keepaliveSeconds > 60) {
            throw new IllegalArgumentException("Invalid tracking connection limit, lifetime, polling interval or keepalive.");
        }
    }
}
