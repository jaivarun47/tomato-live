package com.tomato.live.demo;

import com.tomato.live.actor.ActorRole;
import com.tomato.live.web.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class DemoSessions {
    private final JdbcClient jdbc;
    private final DemoScopes scopes;
    private final boolean admissionEnabled;
    private final byte[] invitation;
    private final int lifetimeSeconds;
    private final int maxActive;
    private final int maxRetained;

    DemoSessions(JdbcClient jdbc, DemoScopes scopes,
                 @Value("${tomato.demo.admission-enabled:false}") boolean admissionEnabled,
                 @Value("${tomato.demo.admission-code:}") String invitation,
                 @Value("${tomato.demo.session-seconds:3600}") int lifetimeSeconds,
                 @Value("${tomato.demo.max-active-sessions:12}") int maxActive,
                 @Value("${tomato.demo.max-retained-sessions:128}") int maxRetained) {
        if (lifetimeSeconds < 30 || lifetimeSeconds > 7200 || maxActive < 1 || maxActive > 32
                || maxRetained < maxActive || maxRetained > 512
                || (admissionEnabled && (invitation.length() < 32 || invitation.length() > 256))) {
            throw new IllegalStateException("Invalid demo admission configuration.");
        }
        this.jdbc = jdbc;
        this.scopes = scopes;
        this.admissionEnabled = admissionEnabled;
        this.invitation = invitation.getBytes(StandardCharsets.UTF_8);
        this.lifetimeSeconds = lifetimeSeconds;
        this.maxActive = maxActive;
        this.maxRetained = maxRetained;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Session admit(String code) {
        if (!admissionEnabled) {
            throw new ApiException(HttpStatus.NOT_FOUND, "DEMO_ADMISSION_DISABLED", "Demo admission is unavailable.");
        }
        if (code == null || code.length() > 256
                || !MessageDigest.isEqual(invitation, code.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.FORBIDDEN, "DEMO_INVITATION_REQUIRED", "A valid demo invitation is required.");
        }
        jdbc.sql("SELECT singleton FROM tomato_demo.admission FOR UPDATE").query(Boolean.class).single();
        boolean full = jdbc.sql("""
                SELECT count(*) >= :retained
                    OR count(*) FILTER (WHERE expires_at > clock_timestamp()) >= :active
                FROM tomato_demo.demo_sessions
                """).param("retained", maxRetained).param("active", maxActive).query(Boolean.class).single();
        if (full) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "DEMO_SESSION_LIMIT", "Demo session capacity is exhausted.");
        }
        UUID session = UUID.randomUUID();
        UUID scope = UUID.randomUUID();
        Instant expiry = jdbc.sql("""
                INSERT INTO tomato_demo.demo_sessions(id, expires_at)
                VALUES (:session, clock_timestamp() + :seconds * interval '1 second')
                RETURNING expires_at
                """).param("session", session).param("seconds", lifetimeSeconds)
                .query(OffsetDateTime.class).single().toInstant();
        jdbc.sql("INSERT INTO tomato_demo.execution_scopes (id, session_id) VALUES (:scope, :session)")
                .param("scope", scope).param("session", session).update();
        return new Session(session, ExecutionScope.demo(scope), expiry);
    }

    boolean allows(UUID session, ExecutionScope scope, UUID subject, String role) {
        if ("SIM_TRACKER".equals(role)) {
            return jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM tomato_demo.simulation_runs
                        WHERE id = :scope AND session_id = :session)
                    """).param("scope", scope.id()).param("session", session).query(Boolean.class).single()
                    && scopes.active(scope) && scopes.hasActor(scope, subject, ActorRole.CUSTOMER);
        }
        if (find(session, scope, false) == null) {
            return false;
        }
        return switch (role) {
            case "DEMO_ADMIN" -> subject.equals(session);
            case "CUSTOMER", "RESTAURANT", "RIDER" -> scopes.hasActor(scope, subject, ActorRole.valueOf(role));
            default -> false;
        };
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<Member> provision(UUID session, ExecutionScope scope, int customers, int restaurants, int riders,
                                  int capacity, double lat, double lng) {
        Instant expiry = find(session, scope, true);
        if (expiry == null) {
            throw new ApiException(HttpStatus.FORBIDDEN, "DEMO_SESSION_INACTIVE", "The demo session has expired.");
        }
        if (jdbc.sql("SELECT EXISTS (SELECT 1 FROM tomato_demo.actors WHERE scope_id = :scope)")
                .param("scope", scope.id()).query(Boolean.class).single()) {
            throw new ApiException(HttpStatus.CONFLICT, "DEMO_ACTORS_PROVISIONED", "This demo session already has actors.");
        }
        List<Member> members = new ArrayList<>();
        create(members, scope, expiry, ActorRole.CUSTOMER, customers, null, null, null);
        create(members, scope, expiry, ActorRole.RESTAURANT, restaurants, null, lat, lng);
        create(members, scope, expiry, ActorRole.RIDER, riders, capacity, lat, lng);
        return List.copyOf(members);
    }

    private Instant find(UUID session, ExecutionScope scope, boolean lock) {
        String sql = """
                SELECT s.expires_at FROM tomato_demo.demo_sessions s
                JOIN tomato_demo.execution_scopes e ON e.session_id = s.id
                WHERE s.id = :session AND e.id = :scope AND e.simulation_run_id IS NULL
                  AND s.expires_at > clock_timestamp()
                """;
        return jdbc.sql(lock ? sql + " FOR UPDATE OF s" : sql).param("session", session).param("scope", scope.id())
                .query(OffsetDateTime.class).optional().map(OffsetDateTime::toInstant).orElse(null);
    }

    private void create(List<Member> members, ExecutionScope scope, Instant expiry, ActorRole role, int count,
                        Integer capacity, Double lat, Double lng) {
        for (int index = 0; index < count; index++) {
            UUID id = scopes.addActor(scope, role, capacity, lat, lng);
            members.add(new Member(id, role, capacity, expiry));
        }
    }

    record Session(UUID id, ExecutionScope scope, Instant expiry) {}
    record Member(UUID id, ActorRole role, Integer capacity, Instant expiry) {}
}
