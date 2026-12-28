package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real HTTP integration test verifying optional Spring AI 1.1.x bridge auto-configuration:
 * 1. Explicit opt-in: bridge-enabled=false (default) does NOT expose Spring AI tools.
 * 2. bridge-enabled=true exposes Spring AI @Tool beans with exact schema parity, @PreAuthorize,
 *    @Transactional commit/rollback, and DefaultMcpToolErrorMapper sanitization.
 */
public class McpModernSpringAiBridgeRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final Map<String, Object> META = Map.of(
        "io.modelcontextprotocol/protocolVersion", PROTOCOL_VERSION,
        "io.modelcontextprotocol/clientCapabilities", Map.of()
    );
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SHARED_SECRET = "0123456789abcdef0123456789abcdef";

    @Service
    public static class DemoOrderService {
        private final JdbcTemplate jdbcTemplate;

        DemoOrderService(JdbcTemplate jdbcTemplate) {
            this.jdbcTemplate = jdbcTemplate;
        }

        @Tool(name = "create_order", description = "Create an order inside a DB transaction")
        @PreAuthorize("hasRole('ORDER_WRITE')")
        @Transactional
        public String createOrder(
                @ToolParam(description = "Order identifier") String orderId,
                @ToolParam(description = "Trigger business failure after insert") boolean failBiz,
                @ToolParam(description = "Trigger internal failure after insert") boolean failInternal) {
            jdbcTemplate.update("INSERT INTO starter_orders(order_id) VALUES (?)", orderId);
            if (failBiz) {
                throw new McpPublicBusinessException("ORDER_QUOTA_EXCEEDED");
            }
            if (failInternal) {
                throw new IllegalStateException("SENSITIVE_DB_CREDENTIAL_XYZ");
            }
            return "created:" + orderId;
        }
    }

    @Configuration
    @EnableAutoConfiguration
    @EnableMethodSecurity
    static class SpringAiHostApp {

        @Bean
        DemoOrderService demoOrderService(JdbcTemplate jdbcTemplate) {
            return new DemoOrderService(jdbcTemplate);
        }

        @Bean
        CommandLineRunner initTable(JdbcTemplate jdbcTemplate) {
            return args -> jdbcTemplate.execute(
                "CREATE TABLE IF NOT EXISTS starter_orders (order_id VARCHAR(64) PRIMARY KEY)");
        }

        @Bean
        ToolCallbackProvider orderProvider(DemoOrderService service) {
            return MethodToolCallbackProvider.builder().toolObjects(service).build();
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
                User.withUsername("alice").password("{noop}secret").roles("USER", "ORDER_WRITE").build(),
                User.withUsername("bob").password("{noop}secret").roles("USER").build()
            );
        }
    }

    private String basicAuth(String user, String pass) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    private JsonNode postMcp(int port, String user, String method, String primitiveName, Map<String, Object> body)
            throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
            .header("Authorization", basicAuth(user, "secret"))
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .header("MCP-Protocol-Version", PROTOCOL_VERSION)
            .header("Mcp-Method", method);
        if (primitiveName != null) {
            req.header("Mcp-Name", primitiveName);
        }
        HttpResponse<String> res = HTTP.send(
            req.POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body))).build(),
            HttpResponse.BodyHandlers.ofString());
        assertThat(res.statusCode()).as("body=%s", res.body()).isEqualTo(200);
        return MAPPER.readTree(res.body());
    }

    @Test
    void springAiToolsAreNotExposedUnlessBridgeIsExplicitlyEnabled() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(SpringAiHostApp.class)
            .run(
                "--server.port=0",
                "--spring.datasource.url=jdbc:h2:mem:starter_optout;DB_CLOSE_DELAY=-1",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_SECRET
            )) {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            JsonNode list = postMcp(port, "alice", "tools/list", null, Map.of(
                "jsonrpc", "2.0", "id", 1, "method", "tools/list", "params", Map.of("_meta", META)));
            assertThat(list.has("error")).as("envelope=%s", list).isFalse();
            assertThat(list.path("id").isIntegralNumber()).isTrue();
            assertThat(list.path("id").asInt()).isEqualTo(1);
            JsonNode tools = list.path("result").path("tools");
            assertThat(tools.isArray()).as("result.tools must be a real JSON array: %s", list).isTrue();
            assertThat(tools.size()).isZero();
        }
    }

    @Test
    void springAiBridgePreservesSchemaSecurityTransactionsAndErrorSanitizationOverRealHttp() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(SpringAiHostApp.class)
            .run(
                "--server.port=0",
                "--spring.datasource.url=jdbc:h2:mem:starter_optin;DB_CLOSE_DELAY=-1",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_SECRET,
                "--mcp.modern.server.spring-ai.bridge-enabled=true"
            )) {
            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();
            JdbcTemplate jdbc = ctx.getBean(JdbcTemplate.class);
            ToolCallbackProvider provider = ctx.getBean(ToolCallbackProvider.class);

            // 1. Exact JSON Schema parity
            ToolCallback baseline = provider.getToolCallbacks()[0];
            JsonNode expectedSchema = MAPPER.readTree(baseline.getToolDefinition().inputSchema());

            JsonNode list = postMcp(port, "alice", "tools/list", null, Map.of(
                "jsonrpc", "2.0", "id", 10, "method", "tools/list", "params", Map.of("_meta", META)));
            assertThat(list.has("error")).isFalse();
            assertThat(list.path("id").isIntegralNumber()).isTrue();
            assertThat(list.path("id").asInt()).isEqualTo(10);
            JsonNode tools = list.path("result").path("tools");
            assertThat(tools.isArray()).isTrue();
            assertThat(tools).hasSize(1);
            assertThat(tools.get(0).path("name").asText()).isEqualTo("create_order");
            assertThat(tools.get(0).path("inputSchema")).isEqualTo(expectedSchema);

            // 2. Authorized commit
            JsonNode ok = postMcp(port, "alice", "tools/call", "create_order", Map.of(
                "jsonrpc", "2.0", "id", 11, "method", "tools/call",
                "params", Map.of("_meta", META, "name", "create_order", "arguments", Map.of(
                    "orderId", "ORD-1", "failBiz", false, "failInternal", false))));
            assertThat(ok.path("result").path("isError").asBoolean()).as("ok=%s", ok).isFalse();
            assertThat(ok.path("result").path("content").get(0).path("text").asText()).isEqualTo("\"created:ORD-1\"");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM starter_orders WHERE order_id = 'ORD-1'", Integer.class))
                .isEqualTo(1);

            // 3. @PreAuthorize denial for bob -> ACCESS_DENIED
            JsonNode denied = postMcp(port, "bob", "tools/call", "create_order", Map.of(
                "jsonrpc", "2.0", "id", 12, "method", "tools/call",
                "params", Map.of("_meta", META, "name", "create_order", "arguments", Map.of(
                    "orderId", "ORD-2", "failBiz", false, "failInternal", false))));
            assertThat(denied.path("result").path("isError").asBoolean()).isTrue();
            assertThat(denied.path("result").path("content").get(0).path("text").asText())
                .isEqualTo(DefaultMcpToolErrorMapper.PUBLIC_ACCESS_DENIED);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM starter_orders WHERE order_id = 'ORD-2'", Integer.class))
                .isZero();

            // 4. Allowlisted business error -> BUSINESS_ERROR + @Transactional rollback
            JsonNode bizErr = postMcp(port, "alice", "tools/call", "create_order", Map.of(
                "jsonrpc", "2.0", "id", 13, "method", "tools/call",
                "params", Map.of("_meta", META, "name", "create_order", "arguments", Map.of(
                    "orderId", "ORD-3", "failBiz", true, "failInternal", false))));
            assertThat(bizErr.path("result").path("isError").asBoolean()).isTrue();
            assertThat(bizErr.path("result").path("content").get(0).path("text").asText())
                .isEqualTo("BUSINESS_ERROR: ORDER_QUOTA_EXCEEDED");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM starter_orders WHERE order_id = 'ORD-3'", Integer.class))
                .isZero();

            // 5. Internal error -> sanitized TOOL_ERROR + @Transactional rollback + zero secret leakage
            JsonNode intErr = postMcp(port, "alice", "tools/call", "create_order", Map.of(
                "jsonrpc", "2.0", "id", 14, "method", "tools/call",
                "params", Map.of("_meta", META, "name", "create_order", "arguments", Map.of(
                    "orderId", "ORD-4", "failBiz", false, "failInternal", true))));
            assertThat(intErr.path("result").path("isError").asBoolean()).isTrue();
            String rawEnvelope = intErr.toString();
            assertThat(intErr.path("result").path("content").get(0).path("text").asText())
                .isEqualTo(DefaultMcpToolErrorMapper.PUBLIC_INTERNAL_TOOL_ERROR);
            assertThat(rawEnvelope).doesNotContain("SENSITIVE_DB_CREDENTIAL_XYZ");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM starter_orders WHERE order_id = 'ORD-4'", Integer.class))
                .isZero();
        }
    }
}
