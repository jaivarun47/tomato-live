package com.tomato.live.demo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/demo")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class DemoSessionController {
    private final DemoSessions sessions;
    private final DemoJwtTokens tokens;

    DemoSessionController(DemoSessions sessions, DemoJwtTokens tokens) {
        this.sessions = sessions;
        this.tokens = tokens;
    }

    @PostMapping("/sessions")
    @ResponseStatus(HttpStatus.CREATED)
    SessionResponse start(@RequestHeader(name = "X-Demo-Invitation", required = false) String code) {
        var session = sessions.admit(code);
        return new SessionResponse(session.id(), session.expiry(),
                tokens.issue(session.id(), session.scope(), session.id(), "DEMO_ADMIN", session.expiry()));
    }

    @PostMapping("/actors")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('DEMO_ADMIN')")
    ActorResponse provision(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Provision request) {
        UUID session = UUID.fromString(jwt.getSubject());
        ExecutionScope scope = DemoJwtTokens.scope(jwt);
        var members = sessions.provision(session, scope, request.customers(), request.restaurants(), request.riders(),
                request.capacity(), request.near().lat(), request.near().lng());
        return new ActorResponse(credentials(members, "CUSTOMER", session, scope),
                credentials(members, "RESTAURANT", session, scope), credentials(members, "RIDER", session, scope));
    }

    private List<Credentials> credentials(List<DemoSessions.Member> members, String role, UUID session, ExecutionScope scope) {
        return members.stream().filter(m -> m.role().name().equals(role))
                .map(m -> new Credentials(m.id(), tokens.issue(session, scope, m.id(), role, m.expiry()), m.capacity())).toList();
    }

    record SessionResponse(UUID id, @JsonProperty("expires_at") Instant expiry, String token) {}
    record ActorResponse(List<Credentials> customers, List<Credentials> restaurants, List<Credentials> riders) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Credentials(UUID id, String token, Integer capacity) {}
    record Provision(@NotNull @Min(1) @Max(8) Integer customers, @NotNull @Min(1) @Max(8) Integer restaurants,
                     @NotNull @Min(1) @Max(8) Integer riders, @JsonProperty("rider_capacity") @NotNull @Min(1) @Max(4) Integer capacity,
                     @NotNull @Valid Near near) {}
    record Near(@NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") Double lat,
                @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}
}
