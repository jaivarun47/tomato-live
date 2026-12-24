package com.tomato.live.actor;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ActorRepository extends JpaRepository<Actor, UUID> {
    boolean existsByIdAndRole(UUID id, ActorRole role);
}
