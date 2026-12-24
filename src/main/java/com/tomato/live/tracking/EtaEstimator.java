package com.tomato.live.tracking;

import com.tomato.live.order.OrderStatus;
import com.tomato.live.tracking.TrackingSnapshot.Position;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class EtaEstimator {

    private static final double EARTH_RADIUS_METERS = 6_371_000;
    private final double metersPerSecond;

    EtaEstimator(@Value("${tomato.tracking.eta-speed-kmh}") double speedKmh) {
        if (!Double.isFinite(speedKmh) || speedKmh < 0.1 || speedKmh > 150) {
            throw new IllegalArgumentException("Tracking ETA speed must be between 0.1 and 150 km/h.");
        }
        metersPerSecond = speedKmh / 3.6;
    }

    Long seconds(OrderStatus status, Position rider, Position restaurant, Position delivery) {
        if (status == OrderStatus.DELIVERED) {
            return 0L;
        }
        if (rider == null || delivery == null) {
            return null;
        }
        return switch (status) {
            case READY -> restaurant == null ? null : travelSeconds(
                    distance(rider, restaurant) + distance(restaurant, delivery));
            case PICKED_UP -> travelSeconds(distance(rider, delivery));
            default -> null;
        };
    }

    private long travelSeconds(double meters) {
        return (long) Math.ceil(meters / metersPerSecond);
    }

    private static double distance(Position from, Position to) {
        double fromLatitude = Math.toRadians(from.lat());
        double toLatitude = Math.toRadians(to.lat());
        double deltaLatitude = toLatitude - fromLatitude;
        double deltaLongitude = Math.toRadians(Math.IEEEremainder(to.lng() - from.lng(), 360));
        double latitudeTerm = Math.sin(deltaLatitude / 2);
        double longitudeTerm = Math.sin(deltaLongitude / 2);
        double chord = latitudeTerm * latitudeTerm
                + Math.cos(fromLatitude) * Math.cos(toLatitude) * longitudeTerm * longitudeTerm;
        return 2 * EARTH_RADIUS_METERS * Math.asin(Math.sqrt(Math.clamp(chord, 0.0, 1.0)));
    }
}
