package com.tomato.live.simulation;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/demo/simulations")
@PreAuthorize("hasRole('DEMO_ADMIN')")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"tomato.demo.enabled", "tomato.demo.simulator-enabled"}, havingValue = "true")
class SimulationController {
    private final SimulationRuns runs;
    private final boolean globalAiEnabled;

    SimulationController(SimulationRuns runs, @Value("${tomato.support.ai.enabled:false}") boolean globalAiEnabled) {
        this.runs = runs;
        this.globalAiEnabled = globalAiEnabled;
    }

    @GetMapping
    Workspace list(@AuthenticationPrincipal Jwt principal) {
        var reports = runs.summaries(UUID.fromString(principal.getSubject()));
        var profiles = Arrays.stream(SimulationProfile.values()).map(profile -> profile.configuration).toList();
        return new Workspace(profiles, reports, runs.slotOccupied(), globalAiEnabled);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    SimulationRuns.Run start(@AuthenticationPrincipal Jwt principal, @Valid @RequestBody Start body) {
        return runs.start(UUID.fromString(principal.getSubject()), body.requestId(), body.profile(),
                Boolean.TRUE.equals(body.aiRequested()));
    }

    @GetMapping("/{id}")
    SimulationRuns.Run inspect(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id) {
        return runs.owned(UUID.fromString(principal.getSubject()), id);
    }

    @PostMapping("/{id}/cancel")
    SimulationRuns.Run cancel(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id) {
        return runs.cancel(UUID.fromString(principal.getSubject()), id);
    }

    record Start(@NotNull UUID requestId, @NotNull SimulationProfile profile, Boolean aiRequested) {}
    record Workspace(List<SimulationProfile.Configuration> profiles, List<SimulationRuns.Summary> reports,
                     boolean slotOccupied, boolean globalAiEnabled) {}
}
