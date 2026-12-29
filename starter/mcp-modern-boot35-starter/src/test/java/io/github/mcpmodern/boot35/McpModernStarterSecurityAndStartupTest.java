package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies fail-fast startup guards enforced by the M1 Starter:
 * 1. Missing shared HMAC secret without explicit dev-only allow-ephemeral-key=true
 * 2. Too-short HMAC secret (< 32 UTF-8 bytes)
 * 3. Explicit dev-only allow-ephemeral-key=true boots cleanly
 * 4. Duplicate MCP tool names across beans fail fast at startup
 */
class McpModernStarterSecurityAndStartupTest {

    @Configuration
    @EnableAutoConfiguration
    static class MinimalApp {
    }

    @Configuration
    @EnableAutoConfiguration
    static class DuplicateToolsApp {
        @Bean
        McpSyncTool firstTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("dup_tool", jsonMapper, "{\"type\":\"object\",\"properties\":{}}").build(),
                (ctx, req) -> McpSyncResponse.result(McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("one").build()).isError(false).build())
            );
        }

        @Bean
        McpSyncTool secondTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("dup_tool", jsonMapper, "{\"type\":\"object\",\"properties\":{}}").build(),
                (ctx, req) -> McpSyncResponse.result(McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("two").build()).isError(false).build())
            );
        }
    }

    @Test
    void failsFastWhenHmacSecretIsMissingAndEphemeralKeyNotAllowed() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(MinimalApp.class)
            .run("--server.port=0"))
            .hasRootCauseInstanceOf(IllegalStateException.class)
            .hasRootCauseMessage(
                "mcp.modern.server.state.hmac-secret must be configured (at least 32 UTF-8 bytes) "
                    + "for stateless requestState signing, or explicitly set "
                    + "mcp.modern.server.state.allow-ephemeral-key=true for local development only.");
    }

    @Test
    void failsFastWhenHmacSecretIsShorterThan32Bytes() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(MinimalApp.class)
            .run("--server.port=0", "--mcp.modern.server.state.hmac-secret=too-short"))
            .hasRootCauseInstanceOf(IllegalStateException.class)
            .rootCause()
            .hasMessageContaining("at least 32 UTF-8 bytes");
    }

    @Test
    void startsCleanlyWhenDevOnlyEphemeralKeyIsExplicitlyEnabled() {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(MinimalApp.class)
            .run("--server.port=0", "--mcp.modern.server.state.allow-ephemeral-key=true")) {
            assertThat(ctx.isActive()).isTrue();
        }
    }

    @Test
    void failsFastOnDuplicateToolNamesAcrossBeans() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(DuplicateToolsApp.class)
            .run("--server.port=0", "--mcp.modern.server.state.hmac-secret=0123456789abcdef0123456789abcdef"))
            .hasRootCauseInstanceOf(IllegalStateException.class)
            .hasRootCauseMessage("Duplicate MCP tool name detected: 'dup_tool'");
    }

    @Test
    void failsFastWhenVerificationHmacSecretIsShorterThan32Bytes() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(MinimalApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=0123456789abcdef0123456789abcdef",
                "--mcp.modern.server.state.verification-hmac-secrets[0]=too-short"))
            .hasRootCauseInstanceOf(IllegalStateException.class)
            .rootCause()
            .hasMessageContaining("verification-hmac-secrets[0]")
            .hasMessageContaining("at least 32 UTF-8 bytes");
    }

    @Test
    void failsFastWhenVerificationHmacSecretIsBlank() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(MinimalApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=0123456789abcdef0123456789abcdef",
                "--mcp.modern.server.state.verification-hmac-secrets[0]=   "))
            .hasRootCauseInstanceOf(IllegalStateException.class)
            .rootCause()
            .hasMessageContaining("verification-hmac-secrets[0] must not be blank");
    }

    @Test
    void failsFastWhenVerificationHmacSecretsConfiguredWithEphemeralPrimaryKey() {
        assertThatThrownBy(() -> new SpringApplicationBuilder(MinimalApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.allow-ephemeral-key=true",
                "--mcp.modern.server.state.verification-hmac-secrets[0]=0123456789abcdef0123456789abcdef"))
            .hasRootCauseInstanceOf(IllegalStateException.class)
            .rootCause()
            .hasMessageContaining("requires an explicit mcp.modern.server.state.hmac-secret");
    }
}
