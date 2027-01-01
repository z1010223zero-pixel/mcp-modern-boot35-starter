package com.example.orders;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Host-owned stateless HTTP security protecting both existing REST endpoints
 * ({@code /api/**}) and the Modern MCP endpoint ({@code /mcp}).
 * <p>Synthetic in-memory users are gated behind {@code demo.security.allow-in-memory-users=true}
 * and enforced as loopback-only by {@link OrderDemoStartupGuard}.
 */
@Configuration
public class OrderSecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
            .csrf(csrf -> csrf.disable())
            .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/api/**", "/mcp", "/actuator/health").authenticated()
                .anyRequest().denyAll())
            .httpBasic(Customizer.withDefaults())
            .build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "demo.security", name = "allow-in-memory-users", havingValue = "true")
    UserDetailsService userDetailsService() {
        UserDetails analyst = User.withUsername("analyst")
            .password("{noop}analyst-demo-pass")
            .roles("ORDER_READ")
            .build();
        UserDetails operator = User.withUsername("operator")
            .password("{noop}operator-demo-pass")
            .roles("ORDER_READ", "ORDER_WRITE")
            .build();
        return new InMemoryUserDetailsManager(analyst, operator);
    }
}
