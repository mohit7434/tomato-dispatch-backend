package com.tomato.auth;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;

import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final String PROBLEM_JSON = "application/problem+json";

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   @Value("${tomato.eval.enabled:false}") boolean evalEnabled)
            throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> {
                auth.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()

                    // Public
                    .requestMatchers("/docs", "/docs/**", "/v3/api-docs/**", "/swagger-ui/**").permitAll()
                    .requestMatchers("/api/auth/**").permitAll()
                    .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/webhooks/payments").permitAll()
                    .requestMatchers("/actuator/**").hasRole("ADMIN");

                // Eval hook: unauthenticated only while EVAL_ENABLED=true; otherwise falls to denyAll below.
                if (evalEnabled) {
                    auth.requestMatchers("/api/eval/**").permitAll();
                }

                auth
                    // Admin
                    .requestMatchers("/api/admin/**").hasRole("ADMIN")

                    // Orders
                    .requestMatchers(HttpMethod.POST, "/api/orders").hasRole("CUSTOMER")
                    .requestMatchers(HttpMethod.GET, "/api/orders/*").hasAnyRole("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN")
                    .requestMatchers(HttpMethod.POST, "/api/orders/*/accept", "/api/orders/*/reject", "/api/orders/*/ready")
                        .hasRole("RESTAURANT")
                    .requestMatchers(HttpMethod.POST, "/api/orders/*/pickup", "/api/orders/*/deliver")
                        .hasRole("RIDER")
                    .requestMatchers(HttpMethod.POST, "/api/orders/*/cancel", "/api/orders/*/track-token")
                        .hasAnyRole("CUSTOMER", "ADMIN")
                    .requestMatchers(HttpMethod.GET, "/api/orders/*/track").authenticated()

                    // Riders
                    .requestMatchers(HttpMethod.PUT, "/api/riders/*/location").hasRole("RIDER")
                    .requestMatchers(HttpMethod.POST, "/api/riders/offers/*/accept", "/api/riders/offers/*/decline")
                        .hasRole("RIDER")

                    // Support (service scopes data to the caller)
                    .requestMatchers(HttpMethod.POST, "/api/support/ask").authenticated()

                    .anyRequest().denyAll();
            })
            .oauth2ResourceServer(oauth -> oauth
                .jwt(jwt -> jwt.jwtAuthenticationConverter(roleConverter()))
                .authenticationEntryPoint((request, response, e) ->
                        writeProblem(response, 401, "UNAUTHORIZED", "Authentication required"))
                .accessDeniedHandler((request, response, e) ->
                        writeProblem(response, 403, "FORBIDDEN", "Access denied")))
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint((request, response, e) ->
                        writeProblem(response, 401, "UNAUTHORIZED", "Authentication required"))
                .accessDeniedHandler((request, response, e) ->
                        writeProblem(response, 403, "FORBIDDEN", "Access denied")));
        return http.build();
    }

    @Bean
    public JwtDecoder jwtDecoder(JwtProperties props) {
        SecretKeySpec key = new SecretKeySpec(props.secret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        // Zero clock skew, matching JwtService.verify.
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<Jwt>(
                new JwtTimestampValidator(Duration.ZERO),
                SecurityConfig::validateAccessToken));
        return decoder;
    }

    static OAuth2TokenValidatorResult validateAccessToken(Jwt token) {
        if (!"ACCESS".equals(token.getClaimAsString("type"))) {
            return invalid("Not an access token");
        }
        if (token.getExpiresAt() == null) {
            return invalid("Missing expiry");
        }
        try {
            UUID.fromString(token.getSubject());
        } catch (IllegalArgumentException | NullPointerException e) {
            return invalid("Invalid subject");
        }
        try {
            Role.valueOf(token.getClaimAsString("role"));
        } catch (IllegalArgumentException | NullPointerException e) {
            return invalid("Invalid role");
        }
        return OAuth2TokenValidatorResult.success();
    }

    private static OAuth2TokenValidatorResult invalid(String description) {
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", description, null));
    }

    private JwtAuthenticationConverter roleConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt ->
                List.<GrantedAuthority>of(new SimpleGrantedAuthority("ROLE_" + jwt.getClaimAsString("role"))));
        return converter;
    }

    private static void writeProblem(HttpServletResponse response, int status, String code, String detail)
            throws IOException {
        response.setStatus(status);
        response.setContentType(PROBLEM_JSON);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"" + detail
                + "\",\"status\":" + status + ",\"detail\":\"" + detail
                + "\",\"code\":\"" + code + "\",\"errors\":[]}");
    }
}
