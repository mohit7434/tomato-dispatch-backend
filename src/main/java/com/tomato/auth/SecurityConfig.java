package com.tomato.auth;

import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.BearerTokenErrors;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.web.servlet.HandlerExceptionResolver;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    /** Request attribute set by the tracking chain: where the token came from (HEADER or QUERY). */
    public static final String TOKEN_SOURCE = "tomato.token.source";

    /**
     * Its own chain for GET /api/orders/{id}/track only, checked before the main chain.
     * Accepts an ACCESS token in the Authorization header (scripts, graders) or a short-lived
     * STREAM token in ?token= (browser EventSource, which can't send headers). The controller then
     * checks the pairing (ACCESS only from the header, STREAM only from the query) and that the
     * STREAM token's order_id matches the path. No other endpoint accepts a token in the URL.
     */
    @Bean
    @Order(1)
    public SecurityFilterChain trackingFilterChain(HttpSecurity http, JwtProperties props,
                                                   @Qualifier("handlerExceptionResolver")
                                                   HandlerExceptionResolver resolver) throws Exception {
        http
            .securityMatcher("/api/orders/*/track")
            .csrf(csrf -> csrf.disable())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                // SSE completes on an ASYNC dispatch; errors go through ERROR. Neither may hit a 403.
                .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                .requestMatchers(HttpMethod.GET, "/api/orders/*/track").hasAnyRole("CUSTOMER", "ADMIN")
                .anyRequest().denyAll())
            .oauth2ResourceServer(oauth -> oauth
                .bearerTokenResolver(trackingTokenResolver())
                .jwt(jwt -> jwt.decoder(decoder(props, SecurityConfig::validateTrackingToken))
                        .jwtAuthenticationConverter(roleConverter()))
                .authenticationEntryPoint(entryPoint(resolver))
                .accessDeniedHandler(deniedHandler(resolver)))
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(entryPoint(resolver))
                .accessDeniedHandler(deniedHandler(resolver)));
        return http.build();
    }

    /** Header wins the "which source" question; sending both is rejected as ambiguous. */
    private static BearerTokenResolver trackingTokenResolver() {
        return request -> {
            String header = request.getHeader("Authorization");
            String query = request.getParameter("token");
            boolean hasHeader = header != null && !header.isBlank();
            boolean hasQuery = query != null && !query.isBlank();
            if (hasHeader && hasQuery) {
                throw new OAuth2AuthenticationException(
                        BearerTokenErrors.invalidRequest("Send the token in the Authorization header or ?token=, not both"));
            }
            if (hasHeader) {
                if (!header.regionMatches(true, 0, "Bearer ", 0, 7)) {
                    throw new OAuth2AuthenticationException(BearerTokenErrors.invalidToken("Expected a Bearer token"));
                }
                request.setAttribute(TOKEN_SOURCE, "HEADER");
                return header.substring(7).trim();
            }
            if (hasQuery) {
                request.setAttribute(TOKEN_SOURCE, "QUERY");
                return query.trim();
            }
            return null;
        };
    }

    /**
     * Everything else. Security errors are handed to Spring MVC's exception resolver, so
     * GlobalExceptionHandler renders them exactly like every other error.
     */
    @Bean
    @Order(2)
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   @Value("${tomato.eval.enabled:false}") boolean evalEnabled,
                                                   JwtDecoder jwtDecoder,
                                                   @Qualifier("handlerExceptionResolver")
                                                   HandlerExceptionResolver resolver)
            throws Exception {
        AuthenticationEntryPoint entryPoint = entryPoint(resolver);
        AccessDeniedHandler deniedHandler = deniedHandler(resolver);

        http
            .csrf(csrf -> csrf.disable())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> {
                auth.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()

                    // Public
                    .requestMatchers("/docs", "/docs/**", "/v3/api-docs/**", "/swagger-ui/**").permitAll()
                    .requestMatchers("/api/auth/**").permitAll()
                    .requestMatchers(HttpMethod.GET,"/", "/actuator/health").permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/payments/webhook").permitAll()
                    .requestMatchers("/actuator/**").hasRole("ADMIN");

                // Eval hook: unauthenticated only while EVAL_ENABLED=true; otherwise falls to denyAll below.
                if (evalEnabled) {
                    auth.requestMatchers("/api/eval/**").permitAll();
                    // Mock gateway simulator: customer (own payment) or admin; service enforces the split.
                    auth.requestMatchers(HttpMethod.POST, "/api/payments/*/simulate").hasAnyRole("CUSTOMER", "ADMIN");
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
                    // Any role may call /status; the service maps the target status to a role-checked action.
                    .requestMatchers(HttpMethod.POST, "/api/orders/*/status")
                        .hasAnyRole("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN")

                    // Riders. /me rules come first so "me" is never treated as a rider id.
                    // For /{id} routes the service also checks that {id} is the caller.
                    .requestMatchers(HttpMethod.GET, "/api/riders/me", "/api/riders/me/orders").hasRole("RIDER")
                    .requestMatchers(HttpMethod.POST, "/api/riders/me/offline").hasRole("RIDER")
                    .requestMatchers(HttpMethod.POST, "/api/riders/*/location").hasRole("RIDER")
                    .requestMatchers(HttpMethod.POST, "/api/riders/*/offers/*/accept",
                            "/api/riders/*/offers/*/decline").hasRole("RIDER")
                    // Reading offers: the rider themself, or an admin.
                    .requestMatchers(HttpMethod.GET, "/api/riders/*/offers").hasAnyRole("RIDER", "ADMIN")

                    // Restaurant self-service. These /me rules must come before the browsing rule,
                    // because /api/restaurants/*/menu would also match /api/restaurants/me/menu.
                    .requestMatchers(HttpMethod.GET, "/api/restaurants/me", "/api/restaurants/me/menu",
                            "/api/restaurants/me/orders").hasRole("RESTAURANT")
                    .requestMatchers(HttpMethod.PUT, "/api/restaurants/me/open", "/api/restaurants/me/menu/*")
                        .hasRole("RESTAURANT")
                    .requestMatchers(HttpMethod.POST, "/api/restaurants/me/menu").hasRole("RESTAURANT")
                    .requestMatchers(HttpMethod.DELETE, "/api/restaurants/me/menu/*").hasRole("RESTAURANT")
                    // Browsing: any logged-in role
                    .requestMatchers(HttpMethod.GET, "/api/restaurants", "/api/restaurants/*/menu")
                        .hasAnyRole("CUSTOMER", "RESTAURANT", "RIDER", "ADMIN")

                    // Customer self-service (id comes from the JWT, never the URL)
                    .requestMatchers(HttpMethod.GET, "/api/customers/me", "/api/customers/me/orders").hasRole("CUSTOMER")
                    .requestMatchers(HttpMethod.PUT, "/api/customers/me").hasRole("CUSTOMER")

                    // Payments
                    .requestMatchers(HttpMethod.POST, "/api/payments/*/initiate").hasRole("CUSTOMER")
                    .requestMatchers(HttpMethod.POST, "/api/payments/*/refund").hasRole("ADMIN")
                    .requestMatchers(HttpMethod.GET, "/api/payments/*", "/api/payments/*/status",
                            "/api/payments/order/*").hasAnyRole("CUSTOMER", "RESTAURANT", "ADMIN")

                    // Support: customers about their own orders, admins about any (service checks ownership)
                    .requestMatchers(HttpMethod.POST, "/api/support/ask").hasAnyRole("CUSTOMER", "ADMIN")

                    .anyRequest().denyAll();
            })
            .oauth2ResourceServer(oauth -> oauth
                .jwt(jwt -> jwt.decoder(jwtDecoder).jwtAuthenticationConverter(roleConverter()))
                .authenticationEntryPoint(entryPoint)
                .accessDeniedHandler(deniedHandler))
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(entryPoint)
                .accessDeniedHandler(deniedHandler));
        return http.build();
    }

    /** The main decoder: ACCESS tokens only, so a STREAM token is rejected on every other endpoint. */
    @Bean
    public JwtDecoder jwtDecoder(JwtProperties props) {
        return decoder(props, SecurityConfig::validateAccessToken);
    }

    /** HS256 with our secret, zero clock skew (matching JwtService.verify), plus our claim checks. */
    private static JwtDecoder decoder(JwtProperties props, OAuth2TokenValidator<Jwt> claims) {
        SecretKeySpec key = new SecretKeySpec(props.secret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(key)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<Jwt>(
                new JwtTimestampValidator(Duration.ZERO), claims));
        return decoder;
    }

    static OAuth2TokenValidatorResult validateAccessToken(Jwt token) {
        if (!"ACCESS".equals(token.getClaimAsString("type"))) {
            return invalid("Not an access token");
        }
        return validateCommon(token);
    }

    /** /track accepts ACCESS or STREAM; a STREAM token must name its order. */
    static OAuth2TokenValidatorResult validateTrackingToken(Jwt token) {
        String type = token.getClaimAsString("type");
        if ("STREAM".equals(type)) {
            try {
                UUID.fromString(token.getClaimAsString("order_id"));
            } catch (IllegalArgumentException | NullPointerException e) {
                return invalid("Stream token has no valid order_id");
            }
        } else if (!"ACCESS".equals(type)) {
            return invalid("Not an access or stream token");
        }
        return validateCommon(token);
    }

    private static OAuth2TokenValidatorResult validateCommon(Jwt token) {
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

    private static AuthenticationEntryPoint entryPoint(HandlerExceptionResolver resolver) {
        return (request, response, e) -> {
            // RFC 6750: tell the client which scheme to use.
            response.setHeader("WWW-Authenticate", "Bearer");
            resolver.resolveException(request, response, null, e);
        };
    }

    private static AccessDeniedHandler deniedHandler(HandlerExceptionResolver resolver) {
        return (request, response, e) -> resolver.resolveException(request, response, null, e);
    }

    private JwtAuthenticationConverter roleConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt ->
                List.<GrantedAuthority>of(new SimpleGrantedAuthority("ROLE_" + jwt.getClaimAsString("role"))));
        return converter;
    }
}
