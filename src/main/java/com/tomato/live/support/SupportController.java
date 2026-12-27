package com.tomato.live.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.web.ApiError;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@SecurityRequirement(name = "bearerAuth")
class SupportController {

    private final SupportService support;

    SupportController(SupportService support) {
        this.support = support;
    }

    @PostMapping(path = {"/api/support/ask", "/api/demo/support/ask"}, consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize("hasRole('CUSTOMER')")
    @Operation(summary = "Ask a support question about an order you own",
            description = """
                    Returns a read-only answer, the fulfilment stage, any observed impediment, and order evidence.
                    Lateness is unknown because orders have no promised delivery deadline. ETA is a straight-line estimate.
                    Rider presence is true for fresh data, false for no fresh heartbeat in healthy Redis, and null when
                    unknown or inapplicable. The response mode distinguishes validated AI and deterministic fallback.
                    """)
    @ApiResponse(responseCode = "200", description = "Grounded support answer", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "Malformed request or invalid order ID or question",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "401", description = "Missing or invalid bearer token",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "403", description = "Customer role or ownership check failed",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "404", description = "Order does not exist",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    public SupportResponse ask(@AuthenticationPrincipal Jwt principal, @Valid @RequestBody Ask request) {
        return support.ask(AuthenticatedActor.from(principal), request.orderId(), request.question().strip());
    }

    record Ask(@NotNull @JsonProperty("order_id") UUID orderId,
               @NotBlank @Size(max = 500) @Schema(example = "Where is my order?") String question) {
    }
}
