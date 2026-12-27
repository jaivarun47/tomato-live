package com.tomato.live.dispatch;

import com.tomato.live.dispatch.DispatchTransactions.Plan;
import com.tomato.live.dispatch.DispatchTransactions.Reservation;
import com.tomato.live.demo.DemoScopes;
import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.rider.RiderLocations;
import com.tomato.live.rider.RiderLocations.NearbyRider;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
class DispatchWorker {

    static final String QUEUE_KEY = "tomato:dispatch:ready";
    private static final RedisScript<List> SCOPED_SIGNALS = RedisScript.of("""
            if redis.call('GET', KEYS[2]) ~= 'open' then return {} end
            redis.call('ZADD', KEYS[1], unpack(ARGV, 2))
            redis.call('EXPIRE', KEYS[1], 300)
            local popped = redis.call('ZPOPMIN', KEYS[1], ARGV[1])
            local ids = {}
            for index = 1, #popped, 2 do table.insert(ids, popped[index]) end
            return ids
            """, List.class);
    private static final double MAX_GEO_LATITUDE = 85.05112878;
    private static final double REDIS_EARTH_RADIUS_METERS = 6_372_797.560856;
    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final DispatchRepository dispatch;
    private final DispatchTransactions transactions;
    private final RiderLocations locations;
    private final StringRedisTemplate redis;
    private final DispatchSettings settings;
    private final MeterRegistry meters;
    private final boolean enabled;
    private final boolean demoEnabled;
    private final boolean simulatorEnabled;
    private final DemoScopes scopes;
    private final TransactionTemplate publication;

    private long retryQueueAfterNanos = System.nanoTime();

    DispatchWorker(DispatchRepository dispatch, DispatchTransactions transactions, RiderLocations locations,
                   StringRedisTemplate redis, DispatchSettings settings, MeterRegistry meters,
                   DemoScopes scopes, PlatformTransactionManager transactionManager,
                   @Value("${tomato.dispatch.worker-enabled:true}") boolean enabled,
                   @Value("${tomato.demo.enabled:false}") boolean demoEnabled,
                   @Value("${tomato.demo.simulator-enabled:false}") boolean simulatorEnabled) {
        this.dispatch = dispatch;
        this.transactions = transactions;
        this.locations = locations;
        this.redis = redis;
        this.settings = settings;
        this.meters = meters;
        this.enabled = enabled;
        this.demoEnabled = demoEnabled;
        this.simulatorEnabled = simulatorEnabled;
        this.scopes = scopes;
        this.publication = new TransactionTemplate(transactionManager);
        this.publication.setTimeout(5);
    }

    @Scheduled(fixedDelayString = "${tomato.dispatch.poll-millis}")
    void poll() {
        if (enabled && System.nanoTime() - retryQueueAfterNanos >= 0) {
            try {
                cycle();
                if (demoEnabled) {
                    publishDemo(settings.batchSize(), false);
                    if (simulatorEnabled) {
                        publishDemo(Math.min(16, settings.batchSize()), true);
                    }
                }
            } catch (RuntimeException ex) {
                retryQueueAfterNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.retryMillis());
                count("failures");
                log.warn("Dispatch queue cycle deferred ({})", ex.getClass().getSimpleName());
            }
        }
    }

    private void publishDemo(int limit, boolean simulation) {
        var grouped = dispatch.dueDemo(limit, simulation).stream()
                .collect(Collectors.groupingBy(DispatchRepository.ScopedDueJob::scope,
                        Collectors.mapping(DispatchRepository.ScopedDueJob::job, Collectors.toList())));
        grouped.forEach(this::publish);
    }

    void cycle() {
        publish(ExecutionScope.LEGACY, dispatch.due(settings.batchSize()));
    }

    private void publish(ExecutionScope scope, List<DispatchRepository.DueJob> due) {
        if (due.isEmpty()) {
            return;
        }
        var signals = scope.legacy() ? signals(scope, due) : publication.execute(status ->
                scopes.lockDispatch(scope) ? signals(scope, due) : List.<UUID>of());
        if (signals == null || signals.isEmpty()) {
            return;
        }

        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = signals.stream()
                    .map(orderId -> CompletableFuture.runAsync(() -> process(scope, orderId), workers))
                    .toArray(CompletableFuture<?>[]::new);
            CompletableFuture.allOf(tasks).join();
        }
    }

    private List<UUID> signals(ExecutionScope scope, List<DispatchRepository.DueJob> due) {
        // A popped or lost signal remains recoverable while the SQL job is due.
        String queue = scope.legacy() ? QUEUE_KEY : scope.redisPrefix() + "ready";
        if (scopes.simulation(scope)) {
            var args = new java.util.ArrayList<String>();
            args.add(Integer.toString(due.size()));
            due.forEach(job -> {
                args.add(Long.toString(job.dueAt().toInstant().toEpochMilli()));
                args.add(job.orderId().toString());
            });
            List<?> ids = redis.execute(SCOPED_SIGNALS, List.of(queue, scope.simulationPermitKey()), args.toArray());
            return ids == null ? List.of() : ids.stream().map(String.class::cast).map(UUID::fromString).toList();
        }
        redis.opsForZSet().add(queue, due.stream().map(job -> new DefaultTypedTuple<>(job.orderId().toString(),
                (double) job.dueAt().toInstant().toEpochMilli())).collect(Collectors.toSet()));
        if (!scope.legacy()) {
            redis.expire(queue, java.time.Duration.ofMinutes(5));
        }
        var popped = redis.opsForZSet().popMin(queue, scope.legacy() ? settings.batchSize() : due.size());
        return popped == null ? List.of() : popped.stream().map(TypedTuple::getValue).map(UUID::fromString).toList();
    }

    void process(UUID orderId) {
        process(ExecutionScope.LEGACY, orderId);
    }

    private void process(ExecutionScope scope, UUID orderId) {
        Plan plan = null;
        try {
            plan = transactions.prepare(scope, orderId).orElse(null);
            if (plan == null) {
                return;
            }
            count("attempts");
            if (plan.expired() > 0) {
                meters.counter("tomato.dispatch.offers.expired").increment(plan.expired());
            }
            if (offerToNearest(plan)) {
                return;
            }
            if (transactions.retry(plan, !plan.excluded().isEmpty())) {
                count("awaiting.rider");
                count("retries");
            }
        } catch (RuntimeException ex) {
            count("failures");
            log.warn("Dispatch attempt deferred for order {} ({})", orderId, ex.getClass().getSimpleName());
            if (plan != null && transactions.retry(plan, false)) {
                count("retries");
            }
        }
    }

    private boolean offerToNearest(Plan plan) {
        if (Math.abs(plan.lat()) > MAX_GEO_LATITUDE) {
            return false;
        }
        List<UUID> candidates = locations.nearby(plan.scope(), plan.lat(), plan.lng(), settings.radiusMeters()).stream()
                .map(NearbyRider::riderId).filter(id -> !plan.excluded().contains(id)).toList();
        var withCapacity = dispatch.withAvailableCapacity(plan.scope(), candidates);
        for (UUID rider : candidates) {
            if (!withCapacity.contains(rider)) {
                continue;
            }

            // Network calls finish before reserve starts its SQL transaction.
            var currentLocation = locations.latest(plan.scope(), rider);
            if (currentLocation.isEmpty() || !withinRadius(plan, currentLocation.get())) {
                continue;
            }
            OffsetDateTime heartbeatDeadline = currentLocation.get().lastHeartbeat()
                    .plusSeconds(settings.heartbeatSeconds()).atOffset(ZoneOffset.UTC);
            Reservation result = transactions.reserve(plan, rider, heartbeatDeadline);
            if (result == Reservation.CREATED) {
                count("offers.created");
            }
            if (result != Reservation.UNAVAILABLE) {
                return true;
            }
        }
        return false;
    }

    private boolean withinRadius(Plan plan, RiderLocations.Location location) {
        double pickup = Math.toRadians(plan.lat());
        double rider = Math.toRadians(location.lat());
        double deltaLat = Math.sin((rider - pickup) / 2);
        double deltaLng = Math.sin(Math.toRadians(location.lng() - plan.lng()) / 2);
        double halfChord = deltaLat * deltaLat + Math.cos(pickup) * Math.cos(rider) * deltaLng * deltaLng;
        double meters = 2 * REDIS_EARTH_RADIUS_METERS * Math.asin(Math.min(1, Math.sqrt(halfChord)));
        return meters <= settings.radiusMeters();
    }

    private void count(String metric) {
        meters.counter("tomato.dispatch." + metric).increment();
    }
}
