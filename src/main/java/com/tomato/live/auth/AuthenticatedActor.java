package com.tomato.live.auth;

import com.tomato.live.actor.ActorRole;
import java.util.UUID;
import org.springframework.security.oauth2.jwt.Jwt;

public record AuthenticatedActor(UUID id, ActorRole role) {

    public static AuthenticatedActor from(Jwt principal) {
        return new AuthenticatedActor(UUID.fromString(principal.getSubject()),
                ActorRole.valueOf(principal.getClaimAsString("role")));
    }
}
