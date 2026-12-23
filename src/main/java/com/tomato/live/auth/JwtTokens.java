package com.tomato.live.auth;

import com.tomato.live.actor.Actor;
import com.tomato.live.actor.ActorRole;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;

@Component
public class JwtTokens {

    private static final String ISSUER = "tomato-live";
    private static final String AUDIENCE = "tomato-live-api";
    private static final MacAlgorithm ALGORITHM = MacAlgorithm.HS256;
    private static final Duration LIFETIME = Duration.ofHours(2);
    private static final String KEY_CONFIGURATION = "Set TOMATO_AUTH_JWT_SECRET_BASE64 to a Base64 key of at least 32 bytes.";

    private final JwtEncoder encoder;
    private final JwtDecoder decoder;

    JwtTokens(@Value("${tomato.auth.jwt-secret-base64:}") String encodedKey,
              @Value("${tomato.eval.enabled:false}") boolean evaluationEnabled) {
        if (encodedKey.isBlank()) {
            if (evaluationEnabled) {
                throw new IllegalStateException(KEY_CONFIGURATION);
            }
            encoder = null;
            decoder = token -> {
                throw new BadJwtException("JWT authentication is unavailable.");
            };
            return;
        }

        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(encodedKey);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(KEY_CONFIGURATION);
        }
        if (keyBytes.length < 32) {
            throw new IllegalStateException(KEY_CONFIGURATION);
        }

        SecretKey key = new SecretKeySpec(keyBytes, "HmacSHA256");
        encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(ALGORITHM).build();
        NimbusJwtDecoder verifier = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(ALGORITHM).build();
        verifier.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                new JwtTimestampValidator(Duration.ZERO),
                new JwtIssuerValidator(ISSUER),
                JwtTokens::validateClaims));
        decoder = verifier;
    }

    public String issue(Actor actor) {
        if (encoder == null) {
            throw new IllegalStateException(KEY_CONFIGURATION);
        }
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(ISSUER)
                .audience(List.of(AUDIENCE))
                .subject(actor.getId().toString())
                .issuedAt(now)
                .expiresAt(now.plus(LIFETIME))
                .claim("role", actor.getRole().name())
                .build();

        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(ALGORITHM).build(), claims))
                .getTokenValue();
    }

    JwtDecoder decoder() {
        return decoder;
    }

    private static OAuth2TokenValidatorResult validateClaims(Jwt token) {
        Instant issuedAt = token.getIssuedAt();
        Instant expiresAt = token.getExpiresAt();
        if (issuedAt == null || expiresAt == null || !expiresAt.isAfter(issuedAt)
                || token.getAudience() == null || !token.getAudience().contains(AUDIENCE)) {
            return invalidClaims();
        }

        try {
            UUID.fromString(token.getSubject());
            ActorRole.valueOf(token.getClaimAsString("role"));
            return OAuth2TokenValidatorResult.success();
        } catch (IllegalArgumentException | NullPointerException ex) {
            return invalidClaims();
        }
    }

    private static OAuth2TokenValidatorResult invalidClaims() {
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Invalid token claims.", null));
    }
}
