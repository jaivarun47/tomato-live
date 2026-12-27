package com.tomato.live.rider;

import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.web.ApiException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class RiderLocations {

    static final String MAX_LATITUDE = "85.05112878";
    static final String GEO_KEY = "tomato:rider:{locations}:geo";
    static final String HEARTBEAT_KEY = "tomato:rider:{locations}:heartbeat";
    private static final String LAST_KNOWN_PREFIX = "tomato:rider:{locations}:last:";

    private static final double LATITUDE_LIMIT = Double.parseDouble(MAX_LATITUDE);
    private static final String INGEST_CLEANUP_LIMIT = "16";
    private static final String MAINTENANCE_CLEANUP_LIMIT = "256";
    private static final List<String> KEYS = List.of(GEO_KEY, HEARTBEAT_KEY);
    private static final RedisScript<Long> WRITE = RedisScript.of(
            new ClassPathResource("redis/rider-location-write.lua"), Long.class);
    private static final RedisScript<List> READ = RedisScript.of(
            new ClassPathResource("redis/rider-location-read.lua"), List.class);
    private static final RedisScript<List> TRACKING_READ = RedisScript.of(
            new ClassPathResource("redis/rider-tracking-read.lua"), List.class);
    private static final RedisScript<List> NEARBY = RedisScript.of(
            new ClassPathResource("redis/rider-location-nearby.lua"), List.class);

    private final StringRedisTemplate redis;
    private final String timeoutMillis;
    private final String retentionMillis;

    RiderLocations(StringRedisTemplate redis, @Value("${tomato.rider.heartbeat-timeout-seconds}") long timeoutSeconds,
                   @Value("${tomato.tracking.last-known-retention-seconds}") long retentionSeconds) {
        if (timeoutSeconds < 1 || timeoutSeconds > 86_400) {
            throw new IllegalArgumentException("Rider heartbeat timeout must be between 1 and 86400 seconds.");
        }
        if (retentionSeconds < timeoutSeconds || retentionSeconds > 604_800) {
            throw new IllegalArgumentException("Last-known location retention must be at least the heartbeat timeout "
                    + "and at most 604800 seconds.");
        }
        this.redis = redis;
        timeoutMillis = Long.toString(timeoutSeconds * 1000);
        retentionMillis = Long.toString(retentionSeconds * 1000);
    }

    void update(UUID riderId, double latitude, double longitude) {
        update(ExecutionScope.LEGACY, riderId, latitude, longitude);
    }

    void update(ExecutionScope scope, UUID riderId, double latitude, double longitude) {
        write(scope, riderId, latitude, longitude, false);
    }

    public void updateSimulation(ExecutionScope scope, UUID riderId, double latitude, double longitude) {
        write(scope, riderId, latitude, longitude, true);
    }

    private void write(ExecutionScope scope, UUID riderId, double latitude, double longitude, boolean fenced) {
        validateCoordinates(latitude, longitude);
        List<String> writeKeys = new ArrayList<>(keys(scope));
        writeKeys.add(retained(scope, riderId));
        if (fenced) {
            writeKeys.add(scope.simulationPermitKey());
        }
        long written = execute(WRITE, writeKeys,
                timeoutMillis, INGEST_CLEANUP_LIMIT, riderId.toString(), Double.toString(longitude),
                Double.toString(latitude), retentionMillis, scope.legacy() ? "" : retentionMillis);
        if (written != 1) {
            throw unavailable();
        }
    }

    /** Returns the latest coordinates only while the rider's heartbeat is fresh. */
    public Optional<Location> latest(UUID riderId) {
        return latest(ExecutionScope.LEGACY, riderId);
    }

    public Optional<Location> latest(ExecutionScope scope, UUID riderId) {
        List<?> result = execute(READ, keys(scope), timeoutMillis, riderId.toString());
        return result.isEmpty() ? Optional.empty() : Optional.of(parseLocation((List<?>) result.getFirst(), 1));
    }

    /** Reads retained points and their live presence together. A missing entry was offline and had no retained point. */
    public Map<UUID, TrackingLocation> trackingLocations(Collection<UUID> riderIds) {
        return trackingLocations(ExecutionScope.LEGACY, riderIds);
    }

    public Map<UUID, TrackingLocation> trackingLocations(ExecutionScope scope, Collection<UUID> riderIds) {
        if (riderIds.isEmpty()) {
            return Map.of();
        }
        List<String> keys = new ArrayList<>(riderIds.size() + KEYS.size());
        keys.addAll(keys(scope));
        List<String> arguments = new ArrayList<>(riderIds.size() + 1);
        arguments.add(timeoutMillis);
        for (UUID id : riderIds) {
            keys.add(retained(scope, id));
            arguments.add(id.toString());
        }
        List<?> result = execute(TRACKING_READ, keys, arguments.toArray(String[]::new));
        Map<UUID, TrackingLocation> locations = new HashMap<>();
        for (Object entry : result) {
            List<?> row = (List<?>) entry;
            locations.put(UUID.fromString((String) row.get(0)),
                    new TrackingLocation(parseLocation(row, 2), ((Long) row.get(1)) == 1));
        }
        return locations;
    }

    private static Location parseLocation(List<?> row, int offset) {
        return new Location(Double.parseDouble((String) row.get(offset)), Double.parseDouble((String) row.get(offset + 1)),
                parseHeartbeat(row.get(offset + 2)));
    }

    public boolean isOnline(UUID riderId) {
        return latest(riderId).isPresent();
    }

    /** Returns online riders in ascending distance order. Assignment capacity is checked by dispatch. */
    public List<NearbyRider> nearby(double latitude, double longitude, double radiusMeters) {
        return nearby(ExecutionScope.LEGACY, latitude, longitude, radiusMeters);
    }

    public List<NearbyRider> nearby(ExecutionScope scope, double latitude, double longitude, double radiusMeters) {
        validateCoordinates(latitude, longitude);
        if (!Double.isFinite(radiusMeters) || radiusMeters <= 0) {
            throw new IllegalArgumentException("Rider search radius must be a positive finite distance in meters.");
        }
        List<?> result = execute(NEARBY, keys(scope), timeoutMillis, Double.toString(longitude),
                Double.toString(latitude), Double.toString(radiusMeters));
        return result.stream().map(entry -> {
            List<?> row = (List<?>) entry;
            return new NearbyRider(UUID.fromString((String) row.get(0)), Double.parseDouble((String) row.get(1)),
                    parseHeartbeat(row.get(2)));
        }).toList();
    }

    long purgeExpired() {
        return execute(WRITE, KEYS, timeoutMillis, MAINTENANCE_CLEANUP_LIMIT);
    }

    private static List<String> keys(ExecutionScope scope) {
        return scope.legacy() ? KEYS : List.of(scope.redisPrefix() + "geo", scope.redisPrefix() + "heartbeat");
    }

    private static String retained(ExecutionScope scope, UUID riderId) {
        return (scope.legacy() ? LAST_KNOWN_PREFIX : scope.redisPrefix() + "last:") + riderId;
    }

    public static List<String> ownedKeys(ExecutionScope scope, Collection<UUID> riders) {
        if (scope.legacy()) {
            throw new IllegalArgumentException("Scoped rider keys are required.");
        }
        List<String> owned = new ArrayList<>(keys(scope));
        riders.forEach(id -> owned.add(retained(scope, id)));
        return owned;
    }

    private <T> T execute(RedisScript<T> script, List<String> keys, String... args) {
        T result;
        try {
            result = redis.execute(script, keys, (Object[]) args);
        } catch (DataAccessException ex) {
            throw unavailable();
        }
        if (result == null) {
            throw unavailable();
        }
        return result;
    }

    private static Instant parseHeartbeat(Object value) {
        return Instant.ofEpochMilli(Long.parseLong((String) value));
    }

    private static void validateCoordinates(double latitude, double longitude) {
        if (!Double.isFinite(latitude) || Math.abs(latitude) > LATITUDE_LIMIT
                || !Double.isFinite(longitude) || Math.abs(longitude) > 180) {
            throw new IllegalArgumentException("Coordinates are outside the Redis GEO bounds.");
        }
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RIDER_LOCATION_UNAVAILABLE",
                "Rider location data is temporarily unavailable.");
    }

    public record Location(double lat, double lng, Instant lastHeartbeat) {
    }

    public record TrackingLocation(Location location, boolean online) {
    }

    public record NearbyRider(UUID riderId, double distanceMeters, Instant lastHeartbeat) {
    }
}
