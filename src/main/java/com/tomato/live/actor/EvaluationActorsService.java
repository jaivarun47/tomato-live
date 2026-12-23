package com.tomato.live.actor;

import com.tomato.live.auth.JwtTokens;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.IntStream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(name = "tomato.eval.enabled", havingValue = "true")
class EvaluationActorsService {

    private static final double MAX_OFFSET_DEGREES = 0.00025;

    private final ActorRepository actors;
    private final JwtTokens tokens;

    EvaluationActorsService(ActorRepository actors, JwtTokens tokens) {
        this.actors = actors;
        this.tokens = tokens;
    }

    @Transactional
    public EvaluationActorsResponse provision(EvaluationActorsRequest request) {
        double latitude = request.near().lat().doubleValue();
        double longitude = request.near().lng().doubleValue();

        List<Actor> riders = actors.saveAll(IntStream.range(0, request.riders())
                .mapToObj(index -> Actor.rider(request.riderCapacity(),
                        nearby(latitude, 90), nearby(longitude, 180)))
                .toList());
        List<Actor> restaurants = actors.saveAll(IntStream.range(0, request.restaurants())
                .mapToObj(index -> Actor.restaurant(nearby(latitude, 90), nearby(longitude, 180)))
                .toList());
        List<Actor> customers = actors.saveAll(IntStream.range(0, request.customers())
                .mapToObj(index -> Actor.customer())
                .toList());

        return new EvaluationActorsResponse(
                riders.stream()
                        .map(rider -> new EvaluationActorsResponse.RiderCredentials(
                                rider.getId(), tokens.issue(rider), rider.getCapacity()))
                        .toList(),
                restaurants.stream().map(this::credentials).toList(),
                customers.stream().map(this::credentials).toList());
    }

    private EvaluationActorsResponse.ActorCredentials credentials(Actor actor) {
        return new EvaluationActorsResponse.ActorCredentials(actor.getId(), tokens.issue(actor));
    }

    private static double nearby(double coordinate, double limit) {
        double offset = ThreadLocalRandom.current().nextDouble(-MAX_OFFSET_DEGREES, MAX_OFFSET_DEGREES);
        return Math.clamp(coordinate + offset, -limit, limit);
    }
}
