package com.tomato.live.auth;

import com.tomato.live.web.ApiError;
import com.tomato.live.demo.DemoJwtTokens;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableMethodSecurity
class SecurityConfiguration {

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http, JwtTokens tokens, ObjectMapper json) {
        return common(http, tokens.decoder(), json)
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers("/api/demo/**").denyAll()
                        .requestMatchers("/docs", "/swagger-ui/**", "/v3/api-docs", "/v3/api-docs/**",
                                "/v3/api-docs.yaml", "/actuator/health", "/actuator/health/liveness",
                                "/actuator/health/readiness").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/eval/actors", "/api/payments/webhook").permitAll()
                        .anyRequest().authenticated())
                .build();
    }

    @Bean
    @Order(1)
    @ConditionalOnProperty(name = "tomato.demo.enabled", havingValue = "true")
    SecurityFilterChain demoSecurity(HttpSecurity http, DemoJwtTokens tokens, ObjectMapper json) {
        return common(http.securityMatcher("/api/demo/**"), tokens.decoder(), json)
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(HttpMethod.POST, "/api/demo/sessions").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/demo/orders/*/track").hasAnyRole("CUSTOMER", "SIM_TRACKER")
                        .anyRequest().access((authentication, context) -> {
                            var principal = authentication.get();
                            return new AuthorizationDecision(principal instanceof JwtAuthenticationToken && principal.isAuthenticated()
                                    && principal.getAuthorities().stream().noneMatch(
                                            authority -> authority.getAuthority().equals("ROLE_SIM_TRACKER")));
                        }))
                .build();
    }

    private static HttpSecurity common(HttpSecurity http, JwtDecoder decoder, ObjectMapper json) {
        AuthenticationEntryPoint unauthorized = (request, response, exception) -> {
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            writeError(response, json, HttpStatus.UNAUTHORIZED, request.getRequestURI());
        };
        AccessDeniedHandler forbidden = (request, response, exception) ->
                writeError(response, json, HttpStatus.FORBIDDEN, request.getRequestURI());

        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt ->
                List.of(new SimpleGrantedAuthority("ROLE_" + jwt.getClaimAsString("role"))));

        return http
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
                .oauth2ResourceServer(resource -> resource.authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler(forbidden)
                        .jwt(jwt -> jwt.decoder(decoder).jwtAuthenticationConverter(converter)));
    }

    private static void writeError(HttpServletResponse response, ObjectMapper json, HttpStatus status, String path)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        json.writeValue(response.getOutputStream(), ApiError.forStatus(status, path));
    }
}
