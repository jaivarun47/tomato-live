package com.tomato.live.auth;

import com.tomato.live.actor.Actor;
import com.tomato.live.actor.ActorRepository;
import com.tomato.live.actor.ActorRole;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class  AdminProvisioning {

    private final ActorRepository actors;
    private final JwtTokens tokens;

    AdminProvisioning(ActorRepository actors, JwtTokens tokens) {
        this.actors = actors;
        this.tokens = tokens;
    }

    @Transactional
    public Credentials issue(UUID existingId) {
        Actor admin = existingId == null
                ? actors.save(Actor.admin())
                : actors.findById(existingId)
                        .filter(actor -> actor.getRole() == ActorRole.ADMIN)
                        .orElseThrow(() -> new IllegalArgumentException("No admin found with that actor ID."));
        return new Credentials(admin.getId(), tokens.issue(admin));
    }

    public record Credentials(UUID id, String token) {
    }
}
