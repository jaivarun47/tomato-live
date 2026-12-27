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

    public UUID addActor(ExecutionScope scope, ActorRole role, Integer capacity, Double lat, Double lng) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO tomato_demo.actors(id, scope_id, role, capacity, latitude, longitude)
                VALUES (:id, :scope, :role, :capacity, :lat, :lng)
                """).param("id", id).param("scope", scope.id()).param("role", role.name()).param("capacity", capacity)
                .param("lat", lat).param("lng", lng).update();
        return id;
    }

    public boolean active(ExecutionScope scope) {
        if (scope.legacy()) {
            return true;
        }
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM tomato_demo.execution_scopes e
                JOIN tomato_demo.demo_sessions s ON s.id = e.session_id
                LEFT JOIN tomato_demo.simulation_runs r ON r.id = e.simulation_run_id
                WHERE e.id = :scope AND s.expires_at > clock_timestamp()
                  AND (e.simulation_run_id IS NULL OR (r.state = 'RUNNING'
                    AND r.deadline > clock_timestamp() AND r.lease_until > clock_timestamp())))
                """).param("scope", scope.id()).query(Boolean.class).single();
    }

    /** Hold the run fence through a dispatch SQL transaction or Redis publication. */
    public boolean lockDispatch(ExecutionScope scope) {
        if (scope.legacy()) {
            return true;
        }
        var run = jdbc.sql("""
                SELECT simulation_run_id FROM tomato_demo.execution_scopes
                WHERE id = :scope AND simulation_run_id IS NOT NULL
                """).param("scope", scope.id()).query(UUID.class).optional();
        return run.map(id -> jdbc.sql("""
                SELECT r.id FROM tomato_demo.simulation_runs r JOIN tomato_demo.demo_sessions s ON s.id = r.session_id
                WHERE r.id = :id AND r.state = 'RUNNING' AND r.deadline > clock_timestamp()
                  AND r.lease_until > clock_timestamp() AND s.expires_at > clock_timestamp() FOR SHARE OF r
                """).param("id", id).query(UUID.class).optional().isPresent()).orElseGet(() -> active(scope));
    }

    public boolean simulation(ExecutionScope scope) {
        return !scope.legacy() && jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM tomato_demo.execution_scopes
                    WHERE id = :scope AND simulation_run_id IS NOT NULL)
                """).param("scope", scope.id()).query(Boolean.class).single();
    }

    public boolean inferenceAllowed(ExecutionScope scope) {
        if (scope.legacy()) {
            return true;
        }
        return jdbc.sql("""
                SELECT CASE WHEN e.simulation_run_id IS NULL THEN s.ai_requested
                    ELSE r.ai_requested AND r.state = 'RUNNING' AND r.deadline > clock_timestamp()
                        AND r.lease_until > clock_timestamp() END
                FROM tomato_demo.execution_scopes e JOIN tomato_demo.demo_sessions s ON s.id = e.session_id
                LEFT JOIN tomato_demo.simulation_runs r ON r.id = e.simulation_run_id
                WHERE e.id = :scope AND s.expires_at > clock_timestamp()
                """).param("scope", scope.id()).query(Boolean.class).optional().orElse(false);
    }

    public void requireActive(ExecutionScope scope) {
        if (!active(scope)) {
            throw new AccessDeniedException("The demo session has expired.");
        }
    }
}
