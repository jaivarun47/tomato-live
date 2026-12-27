package com.tomato.live.demo;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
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
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
public class DemoJwtTokens {
    public static final String ISSUER = "tomato-live-demo";
    private static final String AUDIENCE = "tomato-live-demo-api";
    private final JwtEncoder encoder;
    private final JwtDecoder decoder;
    private final DemoSessions sessions;

    DemoJwtTokens(DemoSessions sessions, @Value("${tomato.demo.jwt-secret-base64:}") String encoded) {
        this.sessions = sessions;
        byte[] key;
        try {
            key = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException ex) {
            throw invalidConfiguration();
        }
        if (key.length < 32) {
            throw invalidConfiguration();
        }
        var secret = new SecretKeySpec(key, "HmacSHA256");
        encoder = NimbusJwtEncoder.withSecretKey(secret).algorithm(MacAlgorithm.HS256).build();
        var verifier = NimbusJwtDecoder.withSecretKey(secret).macAlgorithm(MacAlgorithm.HS256).build();
        verifier.setJwtValidator(new DelegatingOAuth2TokenValidator<>(new JwtTimestampValidator(Duration.ZERO),
                new JwtIssuerValidator(ISSUER), this::validate));
        decoder = verifier;
    }

    public JwtDecoder decoder() {
        return decoder;
    }

    public static ExecutionScope scope(Jwt token) {
        return ExecutionScope.demo(UUID.fromString(token.getClaimAsString("demo_scope")));
    }

    public String issueTracking(UUID session, ExecutionScope scope, UUID customer, Instant expires) {
        return issue(session, scope, customer, "SIM_TRACKER", expires);
    }

    String issue(UUID session, ExecutionScope scope, UUID subject, String role, Instant expires) {
        var claims = JwtClaimsSet.builder().issuer(ISSUER).audience(List.of(AUDIENCE)).subject(subject.toString())
                .issuedAt(Instant.now()).expiresAt(expires).claim("role", role)
                .claim("demo_session", session.toString()).claim("demo_scope", scope.id().toString()).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
    }

    private OAuth2TokenValidatorResult validate(Jwt token) {
        try {
            if (List.of(AUDIENCE).equals(token.getAudience()) && token.getExpiresAt() != null
                    && token.getIssuedAt() != null && token.getExpiresAt().isAfter(token.getIssuedAt())
                    && sessions.allows(UUID.fromString(token.getClaimAsString("demo_session")), scope(token),
                    UUID.fromString(token.getSubject()), token.getClaimAsString("role"))) {
                return OAuth2TokenValidatorResult.success();
            }
        } catch (IllegalArgumentException | NullPointerException ex) {
            // Malformed claims are rejected the same way as expired membership.
        }
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "Invalid demo session.", null));
    }

    private static IllegalStateException invalidConfiguration() {
        return new IllegalStateException("Configure a separate Base64 demo JWT key of at least 32 bytes.");
    }
}
