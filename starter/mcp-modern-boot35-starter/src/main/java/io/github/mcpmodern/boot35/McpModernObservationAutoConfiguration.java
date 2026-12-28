package io.github.mcpmodern.boot35;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;

import java.util.EnumSet;

/**
 * Optional Micrometer {@link Observation} auto-configuration for MCP 2026-07-28 server requests
 * and tool executions.
 *
 * <p>Activated only when:</p>
 * <ul>
 *   <li>The application is a Servlet web application with {@link McpModernServerAutoConfiguration} active,</li>
 *   <li>Micrometer {@link ObservationRegistry} is on the classpath AND registered as a bean (e.g., via
 *       Spring Boot Actuator or an application-provided {@link ObservationRegistry}), and</li>
 *   <li>{@code mcp.modern.server.observation.enabled} is {@code true} (default).</li>
 * </ul>
 */
@AutoConfiguration(
    after = McpModernServerAutoConfiguration.class,
    afterName = "org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration"
)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({
    ObservationRegistry.class,
    Observation.class,
    McpServer.class,
    HttpServletMcpTransport.class,
    JacksonMcpJsonMapper.class
})
@ConditionalOnBean({McpModernServerAutoConfiguration.class, ObservationRegistry.class})
@ConditionalOnProperty(
    prefix = "mcp.modern.server.observation",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true
)
public class McpModernObservationAutoConfiguration {

    @Bean(name = "mcpModernObservationFilterRegistration")
    @ConditionalOnMissingBean(name = "mcpModernObservationFilterRegistration")
    public FilterRegistrationBean<McpModernObservationFilter> mcpModernObservationFilterRegistration(
            McpModernServerProperties properties,
            ObservationRegistry observationRegistry) {
        FilterRegistrationBean<McpModernObservationFilter> registration =
            new FilterRegistrationBean<>(new McpModernObservationFilter(observationRegistry));
        registration.setName("mcpModernObservationFilter");
        registration.addUrlPatterns(properties.getEndpoint());
        registration.setAsyncSupported(true);
        registration.setDispatcherTypes(EnumSet.of(DispatcherType.REQUEST));
        return registration;
    }

    @Bean(name = "mcpModernObservationToolCustomizer")
    @ConditionalOnMissingBean(name = "mcpModernObservationToolCustomizer")
    public McpModernToolCustomizer mcpModernObservationToolCustomizer(
            ObservationRegistry observationRegistry) {
        return new McpModernToolObservationCustomizer(observationRegistry);
    }
}
