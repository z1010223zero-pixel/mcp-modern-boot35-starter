package com.example.poc;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

@SpringBootApplication
public class HostAApplication {

    public static void main(String[] args) {
        SpringApplication.run(HostAApplication.class, args);
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/mcp").authenticated()
                .anyRequest().permitAll())
            .httpBasic(Customizer.withDefaults())
            .build();
    }

    @Bean
    UserDetailsService userDetailsService() {
        return new InMemoryUserDetailsManager(
            User.withUsername("alice").password("{noop}secret").roles("USER", "TENANT_A").build()
        );
    }

    @Bean
    McpJsonMapper mcpJsonMapper(ObjectMapper objectMapper) {
        return new JacksonMcpJsonMapper(objectMapper);
    }

    @Bean
    McpSyncToolRepository toolRepository(McpJsonMapper jsonMapper) {
        McpSyncTool whoami = McpSyncTool.of(
            McpSchema.Tool.builder("whoami", jsonMapper, """
                {"type":"object","properties":{"echo":{"type":"string"}}}
                """).description("Return authenticated principal and echo text").build(),
            (ctx, req) -> {
                String user = String.valueOf(ctx.transportContext().get("principal"));
                Object echo = req.arguments() != null ? req.arguments().get("echo") : "";
                return McpSyncResponse.result(McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("user=" + user + ",echo=" + echo).build())
                    .isError(false)
                    .build());
            }
        );

        McpSyncTool streamProgress = McpSyncTool.of(
            McpSchema.Tool.builder("stream_progress", jsonMapper, """
                {"type":"object","properties":{"steps":{"type":"integer"}}}
                """).description("Emit SSE progress notifications then finish").build(),
            (ctx, req) -> McpSyncResponse.streaming(notifier -> {
                int steps = 3;
                if (req.arguments() != null && req.arguments().get("steps") instanceof Number n) {
                    steps = n.intValue();
                }
                for (int i = 1; i <= steps; i++) {
                    notifier.progress((double) i, (double) steps, "step-" + i);
                    try {
                        Thread.sleep(60);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return McpSchema.CallToolResult.builder()
                            .addContent(McpSchema.TextContent.builder("cancelled").build())
                            .isError(true)
                            .build();
                    }
                }
                return McpSchema.CallToolResult.builder()
                    .addContent(McpSchema.TextContent.builder("done-" + steps).build())
                    .isError(false)
                    .build();
            })
        );

        McpSyncTool failBiz = McpSyncTool.of(
            McpSchema.Tool.builder("fail_biz", jsonMapper, """
                {"type":"object","properties":{}}
                """).description("Simulate domain/business error (isError=true)").build(),
            (ctx, req) -> McpSyncResponse.result(McpSchema.CallToolResult.builder()
                .addContent(McpSchema.TextContent.builder("INSUFFICIENT_BALANCE: order rejected").build())
                .isError(true)
                .build())
        );

        Map<String, McpSyncTool> tools = Map.of(
            "whoami", whoami,
            "stream_progress", streamProgress,
            "fail_biz", failBiz
        );

        return new McpSyncToolRepository() {
            @Override
            public ToolsPage list(McpRequestContext ctx, String cursor) {
                return ToolsPage.of(tools.values().stream().map(McpSyncTool::definition).toList());
            }

            @Override
            public McpSyncTool find(McpRequestContext ctx, String name) {
                return tools.get(name);
            }
        };
    }

    @Bean
    McpServer mcpServer(McpJsonMapper jsonMapper, McpSyncToolRepository toolRepository) {
        return McpServer.builder()
            .serverInfo(McpSchema.Implementation.builder("host-a-vanilla", "0.0.1").build())
            .jsonMapper(jsonMapper)
            .feature(ToolsFeature.ofSync(toolRepository))
            .build();
    }

    @Bean
    HttpServletMcpTransport httpServletMcpTransport(McpServer mcpServer, McpJsonMapper jsonMapper) {
        var validator = DefaultServerTransportSecurityValidator.builder()
            .allowedOrigins(List.of("https://trusted.internal"))
            .allowedHosts(List.of("localhost:*", "127.0.0.1:*"))
            .build();

        return HttpServletMcpTransport.builder(mcpServer)
            .endpoint("/mcp")
            .jsonMapper(jsonMapper)
            .httpHeaderValidator(validator)
            .contextExtractor(req -> {
                Authentication auth = SecurityContextHolder.getContext().getAuthentication();
                String principal = (auth != null && auth.isAuthenticated()) ? auth.getName() : "anonymous";
                return McpTransportContext.create(Map.of("principal", principal));
            })
            .build();
    }

    @Bean
    ServletRegistrationBean<HttpServletMcpTransport> mcpServletRegistration(HttpServletMcpTransport transport) {
        ServletRegistrationBean<HttpServletMcpTransport> reg = new ServletRegistrationBean<>(transport, "/mcp");
        reg.setName("mcpModernServlet");
        reg.setAsyncSupported(true);
        reg.setLoadOnStartup(1);
        return reg;
    }

    @Bean
    SmartLifecycle mcpTransportLifecycle(HttpServletMcpTransport transport, McpServer mcpServer) {
        AtomicBoolean running = new AtomicBoolean(false);
        return new SmartLifecycle() {
            @Override
            public void start() {
                running.set(true);
            }

            @Override
            public void stop() {
                if (running.compareAndSet(true, false)) {
                    transport.closeGracefully();
                    mcpServer.closeGracefully();
                }
            }

            @Override
            public boolean isRunning() {
                return running.get();
            }
        };
    }
}
