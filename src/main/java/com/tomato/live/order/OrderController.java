package com.tomato.live.order;

import com.tomato.live.auth.AuthenticatedActor;
import com.tomato.live.web.ApiError;
import com.tomato.live.web.ApiException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = {"/api/orders", "/api/demo/orders"}, produces = "application/json")
@SecurityRequirement(name = "bearerAuth")
@ApiResponse(responseCode = "401", description = "Missing or invalid bearer token",
        content = @Content(schema = @Schema(implementation = ApiError.class)))
@ApiResponse(responseCode = "403", description = "Role or ownership check failed",
        content = @Content(schema = @Schema(implementation = ApiError.class)))
class OrderController {

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    private static final String KEY_FORMAT = "[A-Za-z0-9._~-]{1,128}";
    private static final Pattern VALID_KEY = Pattern.compile(KEY_FORMAT);

    private final OrderService orders;

    OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PostMapping(consumes = "application/json")
    @PreAuthorize("hasRole('CUSTOMER')")
    @Operation(summary = "Place an order",
            parameters = @Parameter(name = IDEMPOTENCY_KEY, in = ParameterIn.HEADER, required = true,
                    description = "Case-sensitive and scoped to the authenticated customer",
                    schema = @Schema(type = "string", pattern = KEY_FORMAT)))
    @ApiResponse(responseCode = "201", description = "Order created in PLACED", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "200", description = "Equivalent retry. Returns the current order.", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "Invalid key, request body, or restaurant",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "409", description = "Key already used with different order details",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    public ResponseEntity<OrderResponse> create(@AuthenticationPrincipal Jwt principal,
                                                @RequestHeader HttpHeaders headers,
                                                @Valid @RequestBody CreateOrderRequest request) {
        List<String> keys = headers.get(IDEMPOTENCY_KEY);
        if (keys == null || keys.size() != 1 || !VALID_KEY.matcher(keys.getFirst()).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY",
                    "Supply one Idempotency-Key of 1 to 128 letters, digits, or characters from ._~-.");
        }
        AuthenticatedActor caller = AuthenticatedActor.from(principal);
        OrderService.Creation result = orders.create(caller, keys.getFirst(), request);
        URI location = URI.create((caller.scope().legacy() ? "/api/orders/" : "/api/demo/orders/") + result.order().id());
        HttpStatus status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).location(location).body(result.order());
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')")
    @Operation(summary = "Read an owned order or read as an admin")
    @ApiResponse(responseCode = "200", description = "Order found", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "Invalid order ID",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "404", description = "Order does not exist",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    public OrderResponse get(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id) {
        return orders.get(AuthenticatedActor.from(principal), id);
    }

    @PostMapping(path = "/{id}/status", consumes = "application/json")
    @PreAuthorize("hasAnyRole('CUSTOMER', 'RESTAURANT', 'RIDER')")
    @Operation(summary = "Update order status",
            description = "Customers may cancel their placed orders. Owning restaurants may accept paid orders "
                    + "and mark orders ready or cancel them according to the lifecycle. Rider transitions require assignment.")
    @ApiResponse(responseCode = "200", description = "Status updated or already reached", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "Invalid ID or status request",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "404", description = "Order does not exist",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "409", description = "Transition conflicts with the current state or requires a verified payment",
            content = @Content(schema = @Schema(implementation = ApiError.class)))
    public OrderResponse updateStatus(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id,
                                      @Valid @RequestBody UpdateOrderStatusRequest request) {
        return orders.updateStatus(AuthenticatedActor.from(principal), id, request.status());
    }
}
