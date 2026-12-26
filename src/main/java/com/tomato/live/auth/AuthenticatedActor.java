package com.tomato.live.auth;

import com.tomato.live.actor.ActorRole;
import com.tomato.live.demo.DemoJwtTokens;
import com.tomato.live.demo.ExecutionScope;
import java.util.UUID;
import org.springframework.security.oauth2.jwt.Jwt;

public record AuthenticatedActor(UUID id, ActorRole role, ExecutionScope scope) {

    public AuthenticatedActor(UUID id, ActorRole role) {
        this(id, role, ExecutionScope.LEGACY);
    }

    public static AuthenticatedActor from(Jwt principal) {
        ExecutionScope scope = DemoJwtTokens.ISSUER.equals(principal.getClaimAsString("iss"))
                ? DemoJwtTokens.scope(principal) : ExecutionScope.LEGACY;
        return new AuthenticatedActor(UUID.fromString(principal.getSubject()),
                ActorRole.valueOf(principal.getClaimAsString("role")), scope);
    }
}
