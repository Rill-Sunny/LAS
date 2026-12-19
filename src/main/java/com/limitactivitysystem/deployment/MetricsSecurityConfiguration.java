package com.limitactivitysystem.deployment;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

/** Prometheus uses its own internal port and credential, never a user's JWT. */
@Configuration(proxyBeanMethods = false)
@Profile("docker")
public class MetricsSecurityConfiguration {
    @Bean
    @Order(0)
    SecurityFilterChain metricsSecurity(HttpSecurity http,
            @Value("${management.server.port}") int managementPort,
            @Value("${METRICS_PASSWORD}") String password) throws Exception {

        return http.securityMatcher(request -> request.getRequestURI().equals("/actuator/prometheus")
                        || request.getRequestURI().startsWith("/actuator/health/")
                        || request.getRequestURI().equals("/actuator/metrics")
                        || request.getRequestURI().startsWith("/actuator/metrics/"))
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authenticationManager(machineAccount(password))
                .authorizeHttpRequests(a -> a.anyRequest().access((authentication, context) ->
                        new org.springframework.security.authorization.AuthorizationDecision(
                                context.getRequest().getLocalPort() == managementPort
                                && authentication.get().getAuthorities().stream()
                                .anyMatch(role -> role.getAuthority().equals("ROLE_METRICS")))))
                .httpBasic(b -> b.authenticationEntryPoint((request, response, failure) ->
                        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED)))
                .build();
    }
    // Only the deployment's provisioned scraper secret is compared here. The user password
    // encoder and the JWT authentication chain are deliberately outside this manager.
    static AuthenticationManager machineAccount(String secret) {
        if (secret == null || secret.isBlank()) throw new IllegalArgumentException("Missing metrics secret");
        byte[] expected = secret.getBytes(StandardCharsets.UTF_8);
        var roles = AuthorityUtils.createAuthorityList("ROLE_METRICS");
        return authentication -> {
            if (authentication instanceof UsernamePasswordAuthenticationToken token
                    && "prometheus".equals(token.getPrincipal()) && token.getCredentials() instanceof String value) {
                byte[] presented = value.getBytes(StandardCharsets.UTF_8);
                try {
                    if (MessageDigest.isEqual(expected, presented)) {
                        return UsernamePasswordAuthenticationToken.authenticated("prometheus", null, roles);
                    }
                } finally {
                    Arrays.fill(presented, (byte) 0);
                }
            }
            throw new BadCredentialsException("Invalid monitoring credentials");
        };
    }
}
