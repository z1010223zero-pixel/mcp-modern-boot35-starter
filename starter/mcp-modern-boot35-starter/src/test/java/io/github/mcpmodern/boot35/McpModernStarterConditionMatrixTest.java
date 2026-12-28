package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the auto-configuration condition matrix (DOT-008):
 * 1. Global disabled (mcp.modern.server.enabled=false) + bridge-enabled=true -> clean Servlet boot,
 *    zero MCP server/bridge beans, and real HTTP POST /mcp returns 404.
 * 2. Non-Servlet application (WebApplicationType.NONE) + bridge-enabled=true -> clean boot,
 *    zero MCP server/bridge beans.
 * 3. Default opt-out (enabled=true, bridge-enabled omitted) -> server active, bridge inactive.
 */
public class McpModernStarterConditionMatrixTest {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final String SHARED_SECRET = "0123456789abcdef0123456789abcdef";

    public static class SampleSpringAiTool {
        @Tool(name = "ping_tool", description = "Simple ping tool")
        public String ping() {
            return "pong";
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class ServletHostWithSpringAiTool {
        @Bean
        SampleSpringAiTool sampleSpringAiTool() {
            return new SampleSpringAiTool();
        }

        @Bean
        ToolCallbackProvider sampleProvider(SampleSpringAiTool tool) {
            return MethodToolCallbackProvider.builder().toolObjects(tool).build();
        }

        @Bean
        SecurityFilterChain permitAllSecurity(HttpSecurity http) throws Exception {
            return http
                .csrf(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .build();
        }
    }

    @Configuration
    @EnableAutoConfiguration
    static class NonServletHostWithSpringAiTool {
        @Bean
        SampleSpringAiTool sampleSpringAiTool() {
            return new SampleSpringAiTool();
        }

        @Bean
        ToolCallbackProvider sampleProvider(SampleSpringAiTool tool) {
            return MethodToolCallbackProvider.builder().toolObjects(tool).build();
        }
    }

    @Test
    void globalDisabledWithBridgeEnabledStartsCleanlyAndExposesNoEndpointOrTools() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ServletHostWithSpringAiTool.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.enabled=false",
                "--mcp.modern.server.spring-ai.bridge-enabled=true"
            )) {
            assertThat(ctx.isActive()).isTrue();
            assertThat(ctx.getBeansOfType(McpServer.class)).isEmpty();
            assertThat(ctx.getBeansOfType(HttpServletMcpTransport.class)).isEmpty();
            assertThat(ctx.getBeansOfType(McpModernToolSource.class)).isEmpty();
            assertThat(ctx.containsBean("mcpModernServletRegistration")).isFalse();

            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            HttpResponse<String> res = HTTP.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
            assertThat(res.statusCode()).isEqualTo(404);
        }
    }

    @Test
    void nonServletApplicationWithBridgeEnabledStartsCleanlyWithNoMcpBeans() {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(NonServletHostWithSpringAiTool.class)
            .web(WebApplicationType.NONE)
            .run(
                "--mcp.modern.server.spring-ai.bridge-enabled=true"
            )) {
            assertThat(ctx.isActive()).isTrue();
            assertThat(ctx.getBeansOfType(McpServer.class)).isEmpty();
            assertThat(ctx.getBeansOfType(HttpServletMcpTransport.class)).isEmpty();
            assertThat(ctx.getBeansOfType(McpModernToolSource.class)).isEmpty();
        }
    }

    @Test
    void defaultOptOutActivatesServerWithoutBridge() {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ServletHostWithSpringAiTool.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_SECRET
            )) {
            assertThat(ctx.isActive()).isTrue();
            assertThat(ctx.getBeansOfType(McpServer.class)).hasSize(1);
            assertThat(ctx.getBeansOfType(HttpServletMcpTransport.class)).hasSize(1);
            assertThat(ctx.getBeansOfType(McpModernToolSource.class)).isEmpty();
        }
    }
}
