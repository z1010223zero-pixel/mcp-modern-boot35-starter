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
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

@SpringBootApplication
@EnableMethodSecurity
public class HostBApplication {

    private static final String SECURITY_CONTEXT_KEY = "spring.security.context";

    static final String PUBLIC_ACCESS_DENIED = "ACCESS_DENIED";
    static final String PUBLIC_INTERNAL_TOOL_ERROR = "TOOL_ERROR: internal execution failure";
    static final String PUBLIC_BUSINESS_ERROR_PREFIX = "BUSINESS_ERROR: ";

    /**
     * Explicitly allowlisted business exception whose message is safe to expose to MCP callers.
     * Any exception not in the allowlist (and not an AccessDeniedException) is sanitized to
     * {@link #PUBLIC_INTERNAL_TOOL_ERROR} so internal details never leak over the wire.
     */
    public static class PublicBusinessException extends RuntimeException {
        public PublicBusinessException(String publicMessage) {
            super(publicMessage);
        }
    }

    public static void main(String[] args) {
        SpringApplication.run(HostBApplication.class, args);
    }

    @Bean
    CommandLineRunner initSchema(JdbcTemplate jdbcTemplate) {
        return args -> jdbcTemplate.execute(
            "CREATE TABLE IF NOT EXISTS demo_orders (order_id VARCHAR(64) PRIMARY KEY)");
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
            User.withUsername("alice").password("{noop}secret").roles("USER", "ORDER_READ", "ORDER_WRITE").build(),
            User.withUsername("bob").password("{noop}secret").roles("USER").build()
        );
    }

    /**
     * Standard Spring AI 1.1.x ToolCallbackProvider wrapping the Spring-managed AOP proxy bean.
     */
    @Bean
    ToolCallbackProvider orderToolCallbackProvider(OrderToolService orderToolService) {
        return MethodToolCallbackProvider.builder()
            .toolObjects(orderToolService)
            .build();
    }

    @Bean
    McpJsonMapper mcpJsonMapper(ObjectMapper objectMapper) {
        return new JacksonMcpJsonMapper(objectMapper);
    }

    /**
     * Minimal Path B1 bridge: adapts Spring AI 1.1.x ToolCallbacks to MCP 2026-07-28 McpSyncTool,
     * preserving inputSchema, AOP proxies (@Transactional / @PreAuthorize), and SecurityContext propagation.
     * Fails fast at startup on duplicate tool names across providers (DOT-005) and maps exceptions
     * through a stable, sanitized public error contract (Issue #1).
     */
    @Bean
    McpSyncToolRepository bridgedToolRepository(
            List<ToolCallbackProvider> providers,
            McpJsonMapper jsonMapper,
            ObjectMapper objectMapper) {
        return buildBridgedToolRepository(providers, jsonMapper, objectMapper);
    }

    static McpSyncToolRepository buildBridgedToolRepository(
            List<ToolCallbackProvider> providers,
            McpJsonMapper jsonMapper,
            ObjectMapper objectMapper) {
        return buildBridgedToolRepository(providers, jsonMapper, objectMapper, Set.of(PublicBusinessException.class));
    }

    static McpSyncToolRepository buildBridgedToolRepository(
            List<ToolCallbackProvider> providers,
            McpJsonMapper jsonMapper,
            ObjectMapper objectMapper,
            Set<Class<? extends Throwable>> publicBusinessExceptionTypes) {
        Map<String, McpSyncTool> tools = new LinkedHashMap<>();
        for (ToolCallbackProvider provider : providers) {
            for (ToolCallback callback : provider.getToolCallbacks()) {
                var def = callback.getToolDefinition();
                if (tools.containsKey(def.name())) {
                    throw new IllegalStateException(
                        "Duplicate MCP tool name detected across ToolCallbackProviders: '" + def.name() + "'");
                }
                McpSchema.Tool mcpDef = McpSchema.Tool.builder(def.name(), jsonMapper, def.inputSchema())
                    .description(def.description())
                    .build();

                McpSyncTool bridged = McpSyncTool.of(mcpDef, (ctx, req) -> {
                    SecurityContext previous = SecurityContextHolder.getContext();
                    Object captured = ctx.transportContext().get(SECURITY_CONTEXT_KEY);
                    try {
                        if (captured instanceof SecurityContext sc) {
                            SecurityContextHolder.setContext(sc);
                        } else {
                            SecurityContextHolder.clearContext();
                        }
                        String argsJson = objectMapper.writeValueAsString(
                            req.arguments() != null ? req.arguments() : Map.of());
                        String result = callback.call(argsJson);
                        return McpSyncResponse.result(McpSchema.CallToolResult.builder()
                            .addContent(McpSchema.TextContent.builder(result != null ? result : "").build())
                            .isError(false)
                            .build());
                    } catch (Exception ex) {
                        String publicMessage = mapPublicErrorMessage(ex, publicBusinessExceptionTypes);
                        return McpSyncResponse.result(McpSchema.CallToolResult.builder()
                            .addContent(McpSchema.TextContent.builder(publicMessage).build())
                            .isError(true)
                            .build());
                    } finally {
                        SecurityContextHolder.setContext(previous);
                    }
                });
                tools.put(def.name(), bridged);
            }
        }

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

    /**
     * Walks the full cause chain (cycle-safe) to map tool execution failures to a stable public contract:
     * 1. Any AccessDeniedException in the chain -> {@link #PUBLIC_ACCESS_DENIED}
     * 2. Any explicitly allowlisted business exception in the chain -> "BUSINESS_ERROR: <message>"
     * 3. Everything else -> sanitized {@link #PUBLIC_INTERNAL_TOOL_ERROR} (no internal detail leakage)
     */
    static String mapPublicErrorMessage(Throwable ex, Set<Class<? extends Throwable>> publicBusinessExceptionTypes) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable businessMatch = null;
        Throwable current = ex;
        while (current != null && visited.add(current)) {
            if (current instanceof AccessDeniedException) {
                return PUBLIC_ACCESS_DENIED;
            }
            if (businessMatch == null && isAllowlistedBusinessException(current, publicBusinessExceptionTypes)) {
                businessMatch = current;
            }
            current = current.getCause();
        }
        if (businessMatch != null) {
            String msg = businessMatch.getMessage();
            return PUBLIC_BUSINESS_ERROR_PREFIX + (msg != null && !msg.isBlank() ? msg : "business rule rejected");
        }
        return PUBLIC_INTERNAL_TOOL_ERROR;
    }

    private static boolean isAllowlistedBusinessException(
            Throwable candidate,
            Set<Class<? extends Throwable>> allowlist) {
        if (allowlist == null || allowlist.isEmpty()) {
            return false;
        }
        for (Class<? extends Throwable> allowed : allowlist) {
            if (allowed.isInstance(candidate)) {
                return true;
            }
        }
        return false;
    }

    @Bean
    McpServer mcpServer(McpJsonMapper jsonMapper, McpSyncToolRepository toolRepository) {
        return McpServer.builder()
            .serverInfo(McpSchema.Implementation.builder("host-b-spring-ai-11", "0.0.1").build())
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
            .contextExtractor(req -> McpTransportContext.create(
                Map.of(SECURITY_CONTEXT_KEY, SecurityContextHolder.getContext())))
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
