package com.tomato.live.rider;

import com.tomato.live.web.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableScheduling
class RiderLocationMaintenance {

    private static final Logger log = LoggerFactory.getLogger(RiderLocationMaintenance.class);
    private final RiderLocations locations;

    RiderLocationMaintenance(RiderLocations locations) {
        this.locations = locations;
    }

    @Scheduled(fixedDelayString = "${tomato.rider.cleanup-interval:5s}",
            initialDelayString = "${tomato.rider.cleanup-interval:5s}")
    void purgeExpired() {
        try {
            locations.purgeExpired();
        } catch (ApiException ex) {
            log.warn("Rider location cleanup deferred because Redis could not complete the request.");
        }
    }
}
