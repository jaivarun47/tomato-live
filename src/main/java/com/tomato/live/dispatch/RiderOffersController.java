package com.tomato.live.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.tomato.live.actor.ActorRole;
import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.demo.DemoScopes;
import com.tomato.live.demo.ExecutionScope;
import com.tomato.live.web.ApiError;
import com.tomato.live.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = {"/api/riders/{id}/offers", "/api/demo/riders/{id}/offers"}, produces = "application/json")
@SecurityRequirement(name = "bearerAuth")
@PreAuthorize("hasRole('RIDER')")
@ApiResponse(responseCode = "401", description = "Missing or invalid bearer token",
        content = @Content(schema = @Schema(implementation = ApiError.class)))
@ApiResponse(responseCode = "403", description = "Role or ownership check failed",
        content = @Content(schema = @Schema(implementation = ApiError.class)))
class RiderOffersController {

    private final DemoScopes scopes;
    private final DispatchRepository dispatch;
    private final DispatchTransactions transactions;
    private final MeterRegistry meters;

    RiderOffersController(DemoScopes scopes, DispatchRepository dispatch,
                          DispatchTransactions transactions, MeterRegistry meters) {
        this.scopes = scopes;
        this.dispatch = dispatch;
        this.transactions = transactions;
        this.meters = meters;
    }

    @GetMapping
    @Operation(summary = "List the authenticated rider's actionable dispatch offers")
    @ApiResponse(responseCode = "200", description = "Current offers, possibly empty", useReturnTypeSchema = true)
    public OfferList list(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id) {
        ExecutionScope scope = authorize(principal, id);
        return new OfferList(dispatch.actionable(scope, id).stream()
                .map(offer -> new OfferEntry(offer.id(), offer.orderId())).toList());
    }

    @PostMapping("/{offerId}/accept")
    @Operation(summary = "Accept an offer and assign its order to the authenticated rider")
    @ApiResponse(responseCode = "200", description = "Assignment created or previously accepted", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "Rider or offer not found",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "409", description = "Offer expired or assignment conflicts with current state",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    public Assignment accept(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id,
                             @PathVariable UUID offerId) {
        ExecutionScope scope = authorize(principal, id);
        var accepted = transactions.accept(scope, id, offerId);
        if (accepted.created()) {
            meters.counter("tomato.dispatch.offers.accepted").increment();
        }
        return new Assignment(accepted.offer().id(), accepted.offer().orderId(), id);
    }

    private ExecutionScope authorize(Jwt principal, UUID rider) {
        AuthenticatedActor actor = AuthenticatedActor.from(principal);
        if (!actor.id().equals(rider)) {
            throw new AccessDeniedException("Riders may access only their own offers.");
        }
        if (!scopes.hasActor(actor.scope(), rider, ActorRole.RIDER)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "RIDER_NOT_FOUND", "The rider was not found.");
        }
        return actor.scope();
    }

    record OfferList(List<OfferEntry> offers) {
    }

    record OfferEntry(@JsonProperty("offer_id") UUID offerId, @JsonProperty("order_id") UUID orderId) {
    }

    record Assignment(@JsonProperty("offer_id") UUID offerId, @JsonProperty("order_id") UUID orderId,
                      @JsonProperty("rider_id") UUID riderId) {
    }
}
