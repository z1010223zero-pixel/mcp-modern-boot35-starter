package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.modern.server.RequestStateCodec;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.actuate.autoconfigure.health.ConditionalOnEnabledHealthIndicator;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;

/** Registers the MCP health contributor only for an enabled server with Actuator. */
@AutoConfiguration(after = McpModernServerAutoConfiguration.class)
@ConditionalOnClass({HealthIndicator.class, ConditionalOnEnabledHealthIndicator.class})
@ConditionalOnBean(McpModernServerAutoConfiguration.class)
@ConditionalOnEnabledHealthIndicator("mcpModern")
public class McpModernHealthAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(name = "mcpModernHealthIndicator")
    public McpModernHealthIndicator mcpModernHealthIndicator(
            @Qualifier("mcpModernTransportLifecycle") SmartLifecycle lifecycle,
            McpSyncToolRepository repository, RequestStateCodec codec,
            McpModernServerProperties properties, ObjectProvider<McpSyncStreamingGuard> guard) {
        Integer count = repository instanceof McpModernServerAutoConfiguration.CountedToolRepository tools
            ? tools.toolCount() : null;
        return new McpModernHealthIndicator(lifecycle, count, codec, properties.getState(), guard.getIfAvailable());
    }
}
