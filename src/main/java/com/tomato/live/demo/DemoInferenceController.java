package com.tomato.live.demo;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/demo/admin/inference")
@PreAuthorize("hasRole('DEMO_ADMIN')")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
class DemoInferenceController {
    private final JdbcClient jdbc;
    private final boolean globalAiEnabled;

    DemoInferenceController(JdbcClient jdbc, @Value("${tomato.support.ai.enabled:false}") boolean globalAiEnabled) {
        this.jdbc = jdbc;
        this.globalAiEnabled = globalAiEnabled;
    }

    @GetMapping
    Preference read(@AuthenticationPrincipal Jwt principal) {
        boolean requested = jdbc.sql("""
                SELECT ai_requested FROM tomato_demo.demo_sessions WHERE id = :id AND expires_at > clock_timestamp()
                """).param("id", UUID.fromString(principal.getSubject())).query(Boolean.class).optional()
                .orElseThrow(() -> new AccessDeniedException("The demo session has expired."));
        return new Preference(requested, globalAiEnabled);
    }

    @PostMapping
    Preference update(@AuthenticationPrincipal Jwt principal, @Valid @RequestBody Update update) {
        boolean requested = jdbc.sql("""
                UPDATE tomato_demo.demo_sessions SET ai_requested = :requested
                    WHERE id = :id AND expires_at > clock_timestamp() RETURNING ai_requested
                """).param("id", UUID.fromString(principal.getSubject())).param("requested", update.requested())
                .query(Boolean.class).optional().orElseThrow(() -> new AccessDeniedException("The demo session has expired."));
        return new Preference(requested, globalAiEnabled);
    }

    record Update(@NotNull Boolean requested) {}
    record Preference(boolean requested, boolean globalAiEnabled) {}
}
