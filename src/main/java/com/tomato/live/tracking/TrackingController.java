package com.tomato.live.tracking;

import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.demo.DemoJwtTokens;
import com.tomato.live.web.ApiError;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@SecurityRequirement(name = "bearerAuth")
class TrackingController {

    private final TrackingStreams streams;

    TrackingController(TrackingStreams streams) {
        this.streams = streams;
    }

    @GetMapping(path = {"/api/orders/{id}/track", "/api/demo/orders/{id}/track"}, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @PreAuthorize("hasRole('CUSTOMER') or hasRole('SIM_TRACKER')")
    @Operation(summary = "Stream tracking snapshots for the customer's order", description = """
            The first `tracking` event is the current snapshot. Further events carry changed snapshots.
            `rider_id` is null until acceptance. `rider_online` is null without live presence information,
            false for a confirmed offline rider, and true while the rider's location is fresh.
            An offline rider can have a retained `rider_location` with its original UTC
            `rider_location_updated_at`. Both fields are null when unavailable and in terminal snapshots.
            `eta_seconds` requires a fresh rider position and is zero at delivery. Terminal snapshots close the stream.
            Reconnect with a bearer token for a fresh snapshot. Event replay is unavailable.
            """)
    @ApiResponse(responseCode = "200", description = "Server-sent tracking events and keepalive comments",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE, schema = @Schema(type = "string"),
                    examples = @ExampleObject(value = """
                            event: tracking
                            data: {"order_id":"4d341161-0561-42b8-89dd-7e0c8126ebbb","status":"PICKED_UP","rider_id":"361bfa24-0f99-4f66-88b0-1fada6dfa5e6","rider_location":{"lat":28.4744,"lng":77.504},"rider_location_updated_at":"2026-12-24T09:31:00.123Z","rider_online":false,"eta_seconds":null}

                            """)))
    @ApiResponse(responseCode = "400", description = "Invalid order ID", content = @Content(
            mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "401", description = "Missing, invalid, or expired bearer token", content = @Content(
            mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "403", description = "Role or ownership check failed", content = @Content(
            mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "404", description = "Order does not exist", content = @Content(
            mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "503", description = "Tracking is at capacity", content = @Content(
            mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(implementation = ApiError.class)))
    public void track(@PathVariable UUID id, @AuthenticationPrincipal Jwt principal,
                      HttpServletRequest request, HttpServletResponse response) throws IOException {
        if ("SIM_TRACKER".equals(principal.getClaimAsString("role"))) {
            streams.open(request, response, DemoJwtTokens.scope(principal), id,
                    UUID.fromString(principal.getSubject()), principal.getExpiresAt());
            return;
        }
        var actor = AuthenticatedActor.from(principal);
        streams.open(request, response, actor.scope(), id, actor.id(), principal.getExpiresAt());
    }
}
