package com.limitactivitysystem.deployment;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MetricsSecurityConfigurationTest {
    @Test void onlyTheConfiguredMachineAccountCanReadMetrics() {
        var manager = MetricsSecurityConfiguration.machineAccount("test-monitor-secret");
        var result = manager.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(
                "prometheus", "test-monitor-secret"));
        assertThat(result.isAuthenticated()).isTrue();
        assertThat(result.getCredentials()).isNull();
        assertThat(result.getAuthorities()).extracting(a -> a.getAuthority()).containsExactly("ROLE_METRICS");
        for (String secret : new String[]{"", "test-monitor-secre", "test-monitor-secret ", "TEST-monitor-secret"}) {
            assertThatThrownBy(() -> manager.authenticate(
                    UsernamePasswordAuthenticationToken.unauthenticated("prometheus", secret)))
                    .isInstanceOf(BadCredentialsException.class);
        }
        assertThatThrownBy(() -> manager.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated("admin", "test-monitor-secret")))
                .isInstanceOf(BadCredentialsException.class);
        assertThatThrownBy(() -> MetricsSecurityConfiguration.machineAccount("  "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
