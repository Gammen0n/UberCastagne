package com.ubercastagne.security;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.server.ResponseStatusException;

import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;

@Configuration(proxyBeanMethods = false)
public class CastagneSecurity {
    @Bean
    @Order(1)
    SecurityFilterChain internal(HttpSecurity http,
                                 @Value("${castagne.auth.internal-secret:}") String secret) throws Exception {
        JwtDecoder internalDecoder = token -> { throw new BadJwtException("Internal authentication is unconfigured"); };
        if (!secret.isBlank()) {
            var decoder = NimbusJwtDecoder.withSecretKey(
                    new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"))
                    .macAlgorithm(MacAlgorithm.HS256).build();
            decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer("ubercastagne-internal"));
            internalDecoder = decoder;
        }
        JwtDecoder configuredDecoder = internalDecoder;
        return base(http.securityMatcher("/internal/**"))
                .authorizeHttpRequests(routes -> routes.anyRequest().authenticated())
                .oauth2ResourceServer(resource -> resource.jwt(jwt -> jwt.decoder(configuredDecoder))
                        .authenticationEntryPoint((req, res, ex) -> problem(res, 401)))
                .build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain external(HttpSecurity http, RestTemplateBuilder rest,
                                 @Value("${castagne.auth.issuer:}") String issuer,
                                 @Value("${castagne.auth.jwks:}") String jwks,
                                 @Value("${castagne.auth.project:}") String project,
                                 @Value("${castagne.auth.organization:}") String organization) throws Exception {
        var converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            var authorities = new ArrayList<GrantedAuthority>();
            if (jwt.getClaims().get("urn:zitadel:iam:org:project:" + project + ":roles") instanceof Map<?, ?> roles) {
                roles.forEach((role, membership) -> {
                    if (membership instanceof Map<?, ?> organizations
                            && !organization.isBlank() && organizations.containsKey(organization)) {
                        authorities.add(new SimpleGrantedAuthority("ROLE_" + role));
                    }
                });
            }
            return authorities;
        });
        JwtDecoder decoder = userDecoder(rest, issuer, jwks, project);
        return base(http)
                .authorizeHttpRequests(routes -> routes
                        .requestMatchers("/actuator/health/**", "/api/health").permitAll()
                        .requestMatchers(org.springframework.http.HttpMethod.GET, "/api/fighters", "/api/fighters/**",
                                "/api/v1/fighters", "/api/v1/fighters/**", "/api/venues", "/api/venues/**",
                                "/api/v1/venues", "/api/v1/venues/**").permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(resource -> resource.jwt(jwt -> jwt.decoder(decoder)
                        .jwtAuthenticationConverter(converter)).authenticationEntryPoint((req, res, ex) -> problem(res, 401)))
                .build();
    }

    private static JwtDecoder userDecoder(RestTemplateBuilder rest, String issuer, String jwks, String project) {
        if (issuer.isBlank() || project.isBlank()) {
            return token -> { throw new BadJwtException("User authentication is unconfigured"); };
        }
        var http = rest.connectTimeout(Duration.ofSeconds(2)).readTimeout(Duration.ofSeconds(2)).build();
        var builder = jwks.isBlank() ? NimbusJwtDecoder.withIssuerLocation(issuer) : NimbusJwtDecoder.withJwkSetUri(jwks);
        var lazy = new SupplierJwtDecoder(() -> {
            var decoder = builder.restOperations(http).build();
            decoder.setJwtValidator(new org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator<>(
                    JwtValidators.createDefaultWithIssuer(issuer), jwt ->
                            jwt.getExpiresAt() != null && jwt.getSubject() != null && !jwt.getSubject().isBlank()
                                    && jwt.getAudience().contains(project)
                                    ? org.springframework.security.oauth2.core.OAuth2TokenValidatorResult.success()
                                    : org.springframework.security.oauth2.core.OAuth2TokenValidatorResult.failure(
                                            new org.springframework.security.oauth2.core.OAuth2Error("invalid_token"))));
            return decoder;
        });
        return lazy;
    }

    public static void requireService(Jwt jwt, String subject) {
        List<String> roles = jwt.getClaimAsStringList("roles");
        if (!subject.equals(jwt.getSubject()) || jwt.getExpiresAt() == null
                || roles == null || !roles.contains("service")) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "This operation requires the calling service.");
        }
    }

    private static HttpSecurity base(HttpSecurity http) throws Exception {
        return http.csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(errors -> errors.authenticationEntryPoint((req, res, ex) -> problem(res, 401))
                        .accessDeniedHandler((req, res, ex) -> problem(res, 403)));
    }

    private static void problem(HttpServletResponse response, int status) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        if (status == 401) {
            response.setHeader("WWW-Authenticate", "Bearer");
            response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"Unauthorized\",\"status\":401,\"detail\":\"A valid access token is required.\"}");
        } else {
            response.getWriter().write("{\"type\":\"about:blank\",\"title\":\"Forbidden\",\"status\":403,\"detail\":\"The caller does not have permission.\"}");
        }
    }
}
