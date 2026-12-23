package com.tomato.live.auth;

import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.BadJwtException;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtTokensTest {

    @Test
    void refusesTokensWhenNoSigningKeyIsConfigured() {
        JwtTokens tokens = new JwtTokens("", false);
        assertThatThrownBy(() -> tokens.decoder().decode("any-token")).isInstanceOf(BadJwtException.class);
    }

    @Test
    void evaluationModeRequiresAKey() {
        assertThatThrownBy(() -> new JwtTokens("", true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TOMATO_AUTH_JWT_SECRET_BASE64");
    }

    @Test
    void rejectsInvalidBase64AndShortKeys() {
        for (String invalid : new String[] {"invalid!", Base64.getEncoder().encodeToString(new byte[31])}) {
            assertThatThrownBy(() -> new JwtTokens(invalid, false))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("at least 32 bytes");
        }
    }
}
