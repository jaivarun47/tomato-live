package com.tomato.live.tracking;

import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.rider.RiderLocations;
import com.tomato.live.rider.RiderLocations.Location;
import com.tomato.live.rider.RiderLocations.TrackingLocation;
import com.tomato.live.tracking.TrackingSnapshot.Position;
import com.tomato.live.web.ApiException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** Projects live data onto already-authorized, committed order facts. */
@Service
public class TrackingProjection {

    private final RiderLocations locations;
    private final EtaEstimator eta;

    TrackingProjection(RiderLocations locations, EtaEstimator eta) {
        this.locations = locations;
        this.eta = eta;
    }

    public TrackingSnapshot read(ExecutionScope scope, Order order) {
        return read(scope, List.of(order)).get(order.id());
    }

    Map<UUID, TrackingSnapshot> read(ExecutionScope scope, Collection<Order> orders) {
        Set<UUID> riderIds = orders.stream().filter(Order::showsLiveRider).map(Order::riderId)
                .collect(Collectors.toSet());
        Map<UUID, TrackingLocation> riderTracking;
        boolean redisAvailable = true;
        try {
            riderTracking = locations.trackingLocations(scope, riderIds);
        } catch (ApiException ex) {
            if (!ex.code().equals("RIDER_LOCATION_UNAVAILABLE")) {
                throw ex;
            }
            redisAvailable = false;
            riderTracking = Map.of();
        }

        Map<UUID, TrackingSnapshot> result = new HashMap<>();
        for (Order order : orders) {
            TrackingLocation tracking = order.showsLiveRider() ? riderTracking.get(order.riderId()) : null;
            Location location = tracking == null ? null : tracking.location();
            Position position = location == null ? null : new Position(location.lat(), location.lng());
            Boolean online = redisAvailable && order.showsLiveRider() ? tracking != null && tracking.online() : null;
            Position livePosition = Boolean.TRUE.equals(online) ? position : null;
            result.put(order.id(), new TrackingSnapshot(order.id(), order.status(), order.riderId(), position,
                    location == null ? null : location.lastHeartbeat(), online,
                    eta.seconds(order.status(), livePosition, order.restaurant(), order.delivery())));
        }
        return result;
    }

    public record Order(UUID id, OrderStatus status, UUID riderId, Position restaurant, Position delivery) {

        private boolean showsLiveRider() {
            return riderId != null && (status == OrderStatus.READY || status == OrderStatus.PICKED_UP);
        }
    }
}
