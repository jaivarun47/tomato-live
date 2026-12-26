package com.tomato.live.rider;

import com.tomato.live.actor.ActorRole;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.demo.DemoScopes;
import com.tomato.live.web.ApiError;
import com.tomato.live.web.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@SecurityRequirement(name = "bearerAuth")
class RiderLocationController {

    private final DemoScopes scopes;
    private final RiderLocations locations;

    RiderLocationController(DemoScopes scopes, RiderLocations locations) {
        this.scopes = scopes;
        this.locations = locations;
    }

    @PostMapping(path = {"/api/riders/{id}/location", "/api/demo/riders/{id}/location"}, consumes = "application/json")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasRole('RIDER')")
    @Operation(summary = "Update the authenticated rider's location and heartbeat")
    @ApiResponse(responseCode = "204", description = "Location and heartbeat recorded")
    @ApiResponse(responseCode = "400", description = "Invalid ID, JSON, or coordinates",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "401", description = "Missing or invalid bearer token",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "403", description = "The caller cannot update this rider",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "404", description = "The authenticated rider no longer exists",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "503", description = "Redis could not complete the location update",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    public void update(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id,
                       @Valid @RequestBody UpdateRiderLocationRequest request) {
        AuthenticatedActor actor = AuthenticatedActor.from(principal);
        if (!actor.id().equals(id)) {
            throw new AccessDeniedException("Riders may update only their own location.");
        }
        if (!scopes.hasActor(actor.scope(), id, ActorRole.RIDER)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "The rider was not found.");
        }
        locations.update(actor.scope(), id, request.lat().doubleValue(), request.lng().doubleValue());
    }
}
