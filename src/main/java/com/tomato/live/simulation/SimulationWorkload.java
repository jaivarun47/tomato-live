package com.tomato.live.simulation;

import com.tomato.live.actor.ActorRole;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.demo.DemoScopes;
import com.tomato.live.dispatch.DispatchTransactions;
import com.tomato.live.order.CreateOrderRequest;
import com.tomato.live.order.OrderService;
import com.tomato.live.order.OrderStatus;
import com.tomato.live.payment.DemoPayments;
import com.tomato.live.rider.RiderLocations;
import com.tomato.live.support.SupportService;
import com.tomato.live.web.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class SimulationWorkload {
    private static final Logger log = LoggerFactory.getLogger(SimulationWorkload.class);
    private static final Position CENTER = new Position(28.4744, 77.504);
    private static final BigDecimal ORDER_TOTAL = new BigDecimal("42.50");
    private static final long PING_MILLIS = 5_000;
    private static final long POLL_MILLIS = 1_500;
    private static final long REPORT_MILLIS = 2_000;

    private final SimulationRuns runs;
    private final SimulationAudit audit;
    private final DemoScopes scopes;
    private final OrderService orders;
    private final DemoPayments payments;
    private final RiderLocations locations;
    private final DispatchTransactions dispatch;
    private final SimulationTracking tracking;
    private final SupportService support;
    private final StringRedisTemplate redis;

    SimulationWorkload(SimulationRuns runs, SimulationAudit audit, DemoScopes scopes, OrderService orders,
                       DemoPayments payments, RiderLocations locations, DispatchTransactions dispatch,
                       SimulationTracking tracking, SupportService support, StringRedisTemplate redis) {
        this.runs = runs;
        this.audit = audit;
        this.scopes = scopes;
        this.orders = orders;
        this.payments = payments;
        this.locations = locations;
        this.dispatch = dispatch;
        this.tracking = tracking;
        this.support = support;
        this.redis = redis;
    }

    void execute(SimulationRuns.Lease lease) {
        var workload = new Work(lease);
        try {
            workload.execute();
        } catch (SimulationRuns.Fenced ex) {
            // The coordinator owns cancellation or lease recovery now.
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            runs.finish(lease, "INTERRUPTED", "WORKER_INTERRUPTED", workload.lastCheckpoint);
        } catch (RuntimeException ex) {
            workload.metrics.failed();
            log.warn("Simulation run {} failed ({})", lease.id(), ex.getClass().getSimpleName());
            runs.finish(lease, "FAILED", "WORKLOAD_FAILED", workload.snapshot(false));
        } finally {
            workload.observations.forEach(SimulationTracking.Observation::close);
            workload.supportTasks.stream().filter(Thread::isAlive).forEach(Thread::interrupt);
        }
    }

    private final class Work {
        private final SimulationRuns.Lease lease;
        private final SimulationProfile.Configuration profile;
        private final SimulationMetrics metrics = new SimulationMetrics();
        private final SplittableRandom random = new SplittableRandom(910);
        private final List<UUID> customers = new ArrayList<>();
        private final List<Restaurant> restaurants = new ArrayList<>();
        private final List<Rider> riders = new ArrayList<>();
        private final Map<UUID, Trip> trips = new HashMap<>();
        private final List<SimulationTracking.Observation> observations = new ArrayList<>();
        private final List<Thread> supportTasks = new ArrayList<>();
        private final ArrayDeque<Trip> preparing = new ArrayDeque<>();
        private SimulationMetrics.Progress lastCheckpoint;
        private long started = System.nanoTime();
        private int created;
        private int delivered;
        private int nextTrackSample;
        private long allDeliveredSince = -1;
        private long reportDue;

        Work(SimulationRuns.Lease lease) {
            this.lease = lease;
            this.profile = lease.profile().configuration;
        }

        void execute() throws InterruptedException {
            command("provisionActors", () -> {
                if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lease.scope().simulationPermitKey(),
                        "open", Duration.ofMinutes(7)))) {
                    throw new IllegalStateException("Simulation Redis permit is unavailable.");
                }
                for (int i = 0; i < profile.customers(); i++) {
                    customers.add(scopes.addActor(lease.scope(), ActorRole.CUSTOMER, null, null, null));
                }
                for (int i = 0; i < profile.restaurants(); i++) {
                    Position kitchen = scatter(CENTER, 60);
                    restaurants.add(new Restaurant(scopes.addActor(lease.scope(), ActorRole.RESTAURANT,
                            null, kitchen.lat(), kitchen.lng()), kitchen));
                }
                for (int i = 0; i < profile.riders(); i++) {
                    Position position = scatter(CENTER, 120);
                    UUID id = scopes.addActor(lease.scope(), ActorRole.RIDER, profile.riderCapacity(), position.lat(), position.lng());
                    riders.add(new Rider(id, position, i));
                }
                return null;
            });
            for (Rider rider : riders) {
                ping(rider, 0);
            }
            started = System.nanoTime();
            while (true) {
                long now = elapsed();
                if (now >= reportDue) {
                    lastCheckpoint = snapshot(true);
                    if (!runs.heartbeat(lease, lastCheckpoint)) {
                        throw new SimulationRuns.Fenced();
                    }
                    reportDue = now + REPORT_MILLIS;
                }
                if (delivered == profile.orders()) {
                    if (allDeliveredSince < 0) {
                        allDeliveredSince = now;
                    }
                    boolean pendingObservations = observations.stream().anyMatch(SimulationTracking.Observation::running);
                    boolean pendingSupport = supportTasks.stream().anyMatch(Thread::isAlive);
                    if ((!pendingObservations && !pendingSupport) || now >= allDeliveredSince + 32_000) {
                        runs.finish(lease, "COMPLETED", null, snapshot(true));
                        return;
                    }
                } else {
                    for (int i = 0; i < 3 && created < profile.orders() && dueAt(created) <= now; i++) {
                        submit();
                    }
                    prepare(now);
                    for (Rider rider : riders) {
                        tick(rider, elapsed());
                    }
                }
                Thread.sleep(40);
            }
        }

        private long dueAt(int slot) {
            return slot * (1_000L * profile.submissionSeconds()) / (profile.orders() - 1);
        }

        private void submit() {
            int slot = created;
            UUID customer = customers.get(slot % customers.size());
            Restaurant restaurant = restaurants.get(slot % restaurants.size());
            Position drop = scatter(CENTER, 160);
            var body = new CreateOrderRequest(restaurant.id(), ORDER_TOTAL, decimal(drop.lat()), decimal(drop.lng()));
            var caller = actor(customer, ActorRole.CUSTOMER);
            String key = "simulation-" + slot;
            var order = command("createOrder", () -> orders.create(caller, key, body)).order();
            long placed = elapsed();
            metrics.submitted(placed);
            var trip = new Trip(order.id(), customer, restaurant, drop, placed, slot);
            trips.put(trip.id, trip);
            if (slot == 0) {
                var replay = command("replayOrder", () -> orders.create(caller, key, body));
                if (replay.created() || !replay.order().id().equals(trip.id)) {
                    throw new IllegalStateException("Order replay differs.");
                }
            }
            if (nextTrackSample < profile.trackingSamples()
                    && slot == nextTrackSample * (profile.orders() - 1) / (profile.trackingSamples() - 1)) {
                observations.add(tracking.open(lease, customer, trip.id, metrics));
                nextTrackSample++;
            }
            pay(trip, "signedPayment");
            if (slot == 0) {
                pay(trip, "replayPayment");
            }
            advance(trip, restaurant.id(), ActorRole.RESTAURANT, OrderStatus.ACCEPTED);
            trip.preparedAt = elapsed() + random.nextLong(2_000, 6_001);
            preparing.add(trip);
            created++;
        }

        private void pay(Trip trip, String operation) {
            command(operation, () -> {
                payments.simulate(lease.scope(), trip.id);
                return null;
            });
        }

        private void prepare(long now) {
            for (var iter = preparing.iterator(); iter.hasNext();) {
                Trip trip = iter.next();
                if (now >= trip.preparedAt) {
                    advance(trip, trip.restaurant.id(), ActorRole.RESTAURANT, OrderStatus.READY);
                    trip.readyAt = elapsed();
                    iter.remove();
                }
            }
        }

        private void tick(Rider rider, long now) {
            if (now >= rider.nextPing) {
                ping(rider, now);
                rider.nextPing += PING_MILLIS;
            }
            if (now >= rider.nextPoll) {
                poll(rider);
                rider.nextPoll += POLL_MILLIS;
            }
            if (rider.trip == null) {
                Trip trip = rider.queue.pollFirst();
                if (trip != null) {
                    rider.trip = trip;
                    rider.leg = Leg.travel(rider.position(now), trip.restaurant.position(), now, 3_000);
                } else if (now >= rider.leg.end()) {
                    rider.leg = Leg.travel(rider.position(now), scatter(rider.home, 35), now, 4_000);
                }
                return;
            }
            if (now >= rider.leg.end()) {
                reached(rider, now);
            }
        }

        private void poll(Rider rider) {
            var offers = command("listOffers", () -> dispatch.offers(lease.scope(), rider.id));
            for (var offer : offers) {
                Trip trip = trips.get(offer.orderId());
                if (trip == null || trip.readyAt < 0) {
                    throw new IllegalStateException("Offer is outside the workload.");
                }
                long discovered = elapsed();
                UUID accepted;
                try {
                    accepted = command("acceptOffer", () -> dispatch.acceptForRider(lease.scope(), rider.id, offer.id()));
                } catch (ApiException ex) {
                    if ("OFFER_EXPIRED".equals(ex.code())) {
                        metrics.expiredOffer();
                        continue;
                    }
                    throw ex;
                }
                if (!trip.id.equals(accepted) || trip.assignedAt >= 0) {
                    throw new IllegalStateException("Assignment differs from the observed offer.");
                }
                trip.assignedAt = elapsed();
                metrics.discovery.add(discovered - trip.readyAt);
                metrics.assignments.add(trip.assignedAt - trip.readyAt);
                if (trip.slot == 0) {
                    UUID replay = command("replayOffer", () -> dispatch.acceptForRider(lease.scope(), rider.id, offer.id()));
                    if (!trip.id.equals(replay)) {
                        throw new IllegalStateException("Offer replay differs.");
                    }
                }
                rider.queue.addLast(trip);
            }
        }

        private void reached(Rider rider, long now) {
            Trip trip = rider.trip;
            ping(rider, now);
            if (!trip.pickedUp) {
                advance(trip, rider.id, ActorRole.RIDER, OrderStatus.PICKED_UP);
                trip.pickedUp = true;
                if (supportTasks.size() < profile.supportSamples()) {
                    UUID orderId = trip.id;
                    AuthenticatedActor customer = actor(trip.customer, ActorRole.CUSTOMER);
                    supportTasks.add(Thread.startVirtualThread(() -> {
                        try {
                            metrics.request("supportQuery");
                            metrics.support(support.sample(customer, orderId));
                        } catch (RuntimeException ex) {
                            if (!Thread.currentThread().isInterrupted()) {
                                metrics.failed();
                            }
                        }
                    }));
                }
                rider.leg = Leg.travel(rider.position(now), trip.drop, now + 1_000, 5_000);
                return;
            }
            advance(trip, rider.id, ActorRole.RIDER, OrderStatus.DELIVERED);
            long finished = elapsed();
            delivered++;
            metrics.delivered(finished);
            metrics.completion.add(finished - trip.placedAt);
            metrics.simulatedTrip.add(finished - trip.assignedAt);
            rider.trip = null;
        }

        private void ping(Rider rider, long now) {
            Position position = rider.position(now);
            command("locationPing", () -> {
                locations.updateSimulation(lease.scope(), rider.id, position.lat(), position.lng());
                return null;
            });
        }

        private void advance(Trip trip, UUID id, ActorRole role, OrderStatus target) {
            var order = command("status" + target.name(), () -> orders.updateStatus(actor(id, role), trip.id, target));
            if (order.status() != target) {
                throw new IllegalStateException("Order did not reach the requested status.");
            }
        }

        private AuthenticatedActor actor(UUID id, ActorRole role) {
            return new AuthenticatedActor(id, role, lease.scope());
        }

        private <T> T command(String operation, Supplier<T> action) {
            return runs.command(lease, () -> {
                metrics.request(operation);
                return action.get();
            });
        }

        private long elapsed() {
            return (System.nanoTime() - started) / 1_000_000L;
        }

        private SimulationMetrics.Progress snapshot(boolean append) {
            return metrics.checkpoint(elapsed(), audit.counts(lease.id()), profile.orders(), append);
        }

        private Position scatter(Position position, double radius) {
            double angle = random.nextDouble() * 2 * Math.PI;
            double metres = Math.sqrt(random.nextDouble()) * radius;
            return new Position(position.lat() + metres * Math.sin(angle) / 111_195,
                    position.lng() + metres * Math.cos(angle) / (111_195 * Math.cos(Math.toRadians(position.lat()))));
        }
    }

    private static BigDecimal decimal(double coordinate) {
        return BigDecimal.valueOf(coordinate).setScale(8, RoundingMode.HALF_UP);
    }

    private record Position(double lat, double lng) {}
    private record Restaurant(UUID id, Position position) {}

    private record Leg(Position source, Position destination, long start, long end) {
        static Leg travel(Position source, Position target, long start, long minimum) {
            double north = (target.lat() - source.lat()) * 111_195;
            double east = (target.lng() - source.lng()) * 111_195 * Math.cos(Math.toRadians(source.lat()));
            long millis = Math.round(Math.hypot(north, east) * 3_600 / 20);
            return new Leg(source, target, start, start + Math.max(minimum, millis));
        }

        Position at(long now) {
            if (now >= end) {
                return destination;
            }
            double progress = Math.max(0, now - start) / (double) (end - start);
            return new Position(source.lat() + (destination.lat() - source.lat()) * progress,
                    source.lng() + (destination.lng() - source.lng()) * progress);
        }
    }

    private static final class Rider {
        final UUID id;
        final Position home;
        final ArrayDeque<Trip> queue = new ArrayDeque<>();
        long nextPing;
        long nextPoll;
        Leg leg;
        Trip trip;

        Rider(UUID id, Position home, int slot) {
            this.id = id;
            this.home = home;
            nextPing = 1_000 + (slot * 137L) % PING_MILLIS;
            nextPoll = (slot * 97L) % POLL_MILLIS;
            leg = new Leg(home, home, 0, 0);
        }

        Position position(long now) { return leg.at(now); }
    }

    private static final class Trip {
        final UUID id;
        final UUID customer;
        final Restaurant restaurant;
        final Position drop;
        final long placedAt;
        final int slot;
        long preparedAt;
        long readyAt = -1;
        long assignedAt = -1;
        boolean pickedUp;

        Trip(UUID id, UUID customer, Restaurant restaurant, Position drop, long placedAt, int slot) {
            this.id = id;
            this.customer = customer;
            this.restaurant = restaurant;
            this.drop = drop;
            this.placedAt = placedAt;
            this.slot = slot;
        }
    }
}
