package com.tomato.live.tracking;

import com.tomato.live.order.OrderStatus;
import com.tomato.live.rider.RiderLocations;
import com.tomato.live.rider.RiderLocations.Location;
import com.tomato.live.rider.RiderLocations.TrackingLocation;
import com.tomato.live.tracking.TrackingSnapshot.Position;
import com.tomato.live.web.ApiException;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class TrackingSnapshots {

    // One statement observes the committed lifecycle and assignment in the same PostgreSQL snapshot.
    private static final String SELECT = """
            SELECT o.id, o.customer_id, o.status, o.delivery_lat, o.delivery_lng,
                   restaurant.latitude, restaurant.longitude, offer.rider_id
            FROM tomato.orders o
            JOIN tomato.actors restaurant ON restaurant.id = o.restaurant_id
            LEFT JOIN tomato.dispatch_offers offer ON offer.order_id = o.id
                AND offer.status IN ('ACCEPTED', 'COMPLETED')
            WHERE o.id IN (:ids)
            """;

    private final JdbcClient jdbc;
    private final RiderLocations locations;
    private final EtaEstimator eta;

    TrackingSnapshots(JdbcClient jdbc, RiderLocations locations, EtaEstimator eta) {
        this.jdbc = jdbc;
        this.locations = locations;
        this.eta = eta;
    }

    TrackingSnapshot initial(UUID orderId, UUID customerId) {
        Order order = load(List.of(orderId)).stream().findFirst().orElseThrow(() ->
                new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "The requested resource was not found."));
        if (!order.customerId().equals(customerId)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You do not have permission to perform this action.");
        }
        return assemble(List.of(order)).get(orderId);
    }

    Map<UUID, TrackingSnapshot> current(Collection<UUID> orderIds) {
        return assemble(load(orderIds));
    }

    private List<Order> load(Collection<UUID> orderIds) {
        return jdbc.sql(SELECT).param("ids", orderIds).query((row, index) -> new Order(
                row.getObject("id", UUID.class), row.getObject("customer_id", UUID.class),
                OrderStatus.valueOf(row.getString("status")), row.getObject("rider_id", UUID.class),
                new Position(row.getDouble("latitude"), row.getDouble("longitude")),
                new Position(row.getDouble("delivery_lat"), row.getDouble("delivery_lng")))).list();
    }

    private Map<UUID, TrackingSnapshot> assemble(List<Order> orders) {
        Set<UUID> riderIds = new HashSet<>();
        for (Order order : orders) {
            if (order.showsLiveRider()) {
                riderIds.add(order.riderId());
            }
        }
        Map<UUID, TrackingLocation> riderTracking;
        boolean redisAvailable = true;
        try {
            riderTracking = locations.trackingLocations(riderIds);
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

    private record Order(UUID id, UUID customerId, OrderStatus status, UUID riderId, Position restaurant,
                         Position delivery) {

        boolean showsLiveRider() {
            return riderId != null && (status == OrderStatus.READY || status == OrderStatus.PICKED_UP);
        }
    }
}
