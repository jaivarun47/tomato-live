package com.tomato.live.actor;

import java.util.List;
import java.util.UUID;

record EvaluationActorsResponse(
        List<RiderCredentials> riders,
        List<ActorCredentials> restaurants,
        List<ActorCredentials> customers) {

    record RiderCredentials(UUID id, String token, int capacity) {
    }

    record ActorCredentials(UUID id, String token) {
    }
}
