package com.example.poc;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Full Spring Boot context startup test proving fail-fast rejection when two
 * {@link ToolCallbackProvider} beans register a colliding MCP tool name (DOT-005).
 */
class HostBDuplicateProviderStartupTest {

    @Configuration(proxyBeanMethods = false)
    static class CollidingToolProviderConfig {
        @Bean
        ToolCallbackProvider collidingOrderToolProvider() {
            ToolDefinition colliding = DefaultToolDefinition.builder()
                .name("createOrder")
                .description("Synthetic colliding tool from a second provider bean")
                .inputSchema("{\"type\":\"object\",\"properties\":{}}")
                .build();
            ToolCallback callback = new ToolCallback() {
                @Override
                public ToolDefinition getToolDefinition() {
                    return colliding;
                }

                @Override
                public String call(String toolInput) {
                    return "should-never-run";
                }
            };
            return () -> new ToolCallback[]{callback};
        }
    }

    @Test
    void testFullSpringBootContextFailsFastOnCollidingToolCallbackProviderBeans() {
        assertThatThrownBy(() -> {
            ConfigurableApplicationContext ctx = new SpringApplicationBuilder(
                HostBApplication.class, CollidingToolProviderConfig.class)
                .run("--server.port=0");
            ctx.close();
        })
            .satisfies(ex -> {
                IllegalStateException duplicateEx = findCause(ex, IllegalStateException.class);
                assertThat(duplicateEx).isNotNull();
                assertThat(duplicateEx.getMessage())
                    .contains("Duplicate MCP tool name")
                    .contains("createOrder");
            });
    }

    private static <T extends Throwable> T findCause(Throwable t, Class<T> type) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth++ < 32) {
            if (type.isInstance(cur)) {
                return type.cast(cur);
            }
            cur = cur.getCause();
        }
        return null;
    }
}
