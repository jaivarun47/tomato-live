package com.tomato.live.demo;

import com.tomato.live.actor.ActorRepository;
import com.tomato.live.actor.ActorRole;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Repository;

@Repository
public class DemoScopes {
    private final JdbcClient jdbc;
    private final ActorRepository actors;

    DemoScopes(JdbcClient jdbc, ActorRepository actors) {
        this.jdbc = jdbc;
        this.actors = actors;
    }

    public boolean hasActor(ExecutionScope scope, UUID id, ActorRole role) {
        if (scope.legacy()) {
            return actors.existsByIdAndRole(id, role);
        }
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM tomato_demo.actors
                WHERE scope_id = :scope AND id = :id AND role = :role)
                """).param("scope", scope.id()).param("id", id).param("role", role.name())
                .query(Boolean.class).single();
    }

    public boolean active(ExecutionScope scope) {
        if (scope.legacy()) {
            return true;
        }
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM tomato_demo.execution_scopes e
                JOIN tomato_demo.demo_sessions s ON s.id = e.session_id
                WHERE e.id = :scope AND s.expires_at > clock_timestamp())
                """).param("scope", scope.id()).query(Boolean.class).single();
    }

    public void requireActive(ExecutionScope scope) {
        if (!active(scope)) {
            throw new AccessDeniedException("The demo session has expired.");
        }
    }
}
