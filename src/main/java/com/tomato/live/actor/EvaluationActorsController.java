package com.tomato.live.actor;

import com.tomato.live.web.ApiError;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "tomato.eval.enabled", havingValue = "true")
class EvaluationActorsController {

    private final EvaluationActorsService actors;

    EvaluationActorsController(EvaluationActorsService actors) {
        this.actors = actors;
    }

    @PostMapping(path = "/api/eval/actors", consumes = "application/json", produces = "application/json")
    @Operation(summary = "Provision evaluation actors",
            description = "Available when evaluation mode is enabled. Returns bearer tokens for the requested actors.")
    @ApiResponse(responseCode = "200", description = "Actors created")
    @ApiResponse(responseCode = "400", description = "Invalid or malformed request",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    @ApiResponse(responseCode = "415", description = "Unsupported content type",
            content = @Content(mediaType = "application/json", schema = @Schema(implementation = ApiError.class)))
    ResponseEntity<EvaluationActorsResponse> provision(@Valid @RequestBody EvaluationActorsRequest request) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(actors.provision(request));
    }
}
