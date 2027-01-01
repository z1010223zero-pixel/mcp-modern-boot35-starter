package com.example.consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.mcpmodern.boot35.DefaultMcpToolErrorMapper;
import io.github.mcpmodern.boot35.McpModernServerProperties;
import io.github.mcpmodern.boot35.McpModernToolSource;
import io.micrometer.observation.ObservationRegistry;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import io.github.mcpmodern.boot35.McpPublicBusinessException;
import io.github.mcpmodern.boot35.McpSyncStreamingGuard;
import io.github.mcpmodern.boot35.McpToolErrorMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Standalone external consumer verification for the packaged mcp-modern-boot35-starter JAR.
 *
 * <p>Proves that when optional dependencies (Spring Security and Spring AI) are completely absent
 * from the consumer's classpath, the packaged starter JAR auto-configures cleanly, serves real HTTP
 * MCP 2026-07-28 requests via embedded Tomcat, sanitizes errors via DefaultMcpToolErrorMapper,
 * enforces bounded McpSyncStreamingGuard deadlines, and cleanly disables when enabled=false.</p>
 */
public class ConsumerMinimalClasspathRealHttpTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final Map<String, Object> META = Map.of(
        "io.modelcontextprotocol/protocolVersion", PROTOCOL_VERSION,
        "io.modelcontextprotocol/clientCapabilities", Map.of()
    );
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SHARED_SECRET = "0123456789abcdef0123456789abcdef";

    @Configuration
    @EnableAutoConfiguration
    static class DisabledMinimalConsumerApp {
    }

    @Configuration
    @EnableAutoConfiguration
    static class MinimalConsumerApp {

        @Bean
        McpSyncTool greetTool(McpJsonMapper jsonMapper) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("greet", jsonMapper, """
                    {"type":"object","properties":{"name":{"type":"string"}}}
                    """).description("Greet caller without Spring Security on classpath").build(),
                (ctx, req) -> {
                    String principal = String.valueOf(ctx.transportContext().get("principal"));
                    Object name = req.arguments() != null ? req.arguments().get("name") : "world";
                    return McpSyncResponse.result(McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("hi:" + name + ";principal=" + principal).build())
                        .isError(false)
                        .build());
                }
            );
        }

        @Bean
        McpSyncTool guardedErrorTool(
                McpJsonMapper jsonMapper,
                McpSyncStreamingGuard guard) {
            return McpSyncTool.of(
                McpSchema.Tool.builder("guarded_error", jsonMapper, """
                    {"type":"object","properties":{"mode":{"type":"string"}}}
                    """).description("Exercise McpSyncStreamingGuard and DefaultMcpToolErrorMapper without optional deps").build(),
                (ctx, req) -> guard.execute(ctx.transportContext(), () -> {
                    String mode = req.arguments() != null ? String.valueOf(req.arguments().get("mode")) : "ok";
                    if ("biz".equals(mode)) {
                        throw new McpPublicBusinessException("CONSUMER_RULE_VIOLATED");
                    }
                    if ("internal".equals(mode)) {
                        throw new IllegalStateException("INTERNAL_CONSUMER_SECRET_ABC");
                    }
                    if ("timeout".equals(mode)) {
                        Thread.sleep(3_000L);
                    }
                    return McpSchema.CallToolResult.builder()
                        .addContent(McpSchema.TextContent.builder("ok").build())
                        .isError(false)
                        .build();
                })
            );
        }
    }

    private JsonNode postMcp(int port, String method, String primitiveName, Map<String, Object> body)
            throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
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

    private String postMcpRaw(int port, String method, String primitiveName, Map<String, Object> body)
            throws Exception {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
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
        return res.body();
    }

    @Test
    void optionalIntegrationsAreAbsentFromConsumerClasspath() {
        assertThatThrownBy(() -> Class.forName("org.springframework.boot.actuate.health.HealthIndicator"))
            .isInstanceOf(ClassNotFoundException.class);
        assertThatThrownBy(() -> Class.forName("org.springframework.boot.actuate.autoconfigure.health.HealthEndpointAutoConfiguration"))
            .isInstanceOf(ClassNotFoundException.class);
        assertThatThrownBy(() -> Class.forName("org.springframework.security.core.context.SecurityContextHolder"))
            .isInstanceOf(ClassNotFoundException.class);
        assertThatThrownBy(() -> Class.forName("org.springframework.ai.tool.ToolCallbackProvider"))
            .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    void packagedStarterWorksEndToEndWithoutOptionalDependenciesOverRealHttp() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(MinimalConsumerApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.server-name=minimal-consumer",
                "--mcp.modern.server.server-version=0.1.0",
                "--mcp.modern.server.state.hmac-secret=" + SHARED_SECRET,
                "--mcp.modern.server.spring-ai.bridge-enabled=true",
                "--mcp.modern.server.streaming.default-timeout=150ms",
                "--mcp.modern.server.streaming.max-concurrency=2"
            )) {
            assertThat(ctx.getBeansOfType(McpServer.class)).hasSize(1);
            assertThat(ctx.getBeansOfType(HttpServletMcpTransport.class)).hasSize(1);
            assertThat(ctx.getBeansOfType(McpToolErrorMapper.class)).hasSize(1);
            // Even with bridge-enabled=true, Spring AI bridge stays inactive when Spring AI is absent
            assertThat(ctx.getBeansOfType(McpModernToolSource.class)).isEmpty();
            // Without Actuator or a user-provided ObservationRegistry bean, optional observation stays dormant
            assertThat(ctx.getBeansOfType(ObservationRegistry.class)).isEmpty();
            assertThat(ctx.containsBean("mcpModernObservationFilterRegistration")).isFalse();
            assertThat(ctx.containsBean("mcpModernObservationToolCustomizer")).isFalse();

            int port = ((ServletWebServerApplicationContext) ctx).getWebServer().getPort();

            // 1. server/discover
            JsonNode discover = postMcp(port, "server/discover", null, Map.of(
                "jsonrpc", "2.0", "id", 1, "method", "server/discover", "params", Map.of("_meta", META)));
            assertThat(discover.has("error")).isFalse();
            assertThat(discover.path("result").path("_meta").path("io.modelcontextprotocol/serverInfo").path("name").asText())
                .isEqualTo("minimal-consumer");

            // 2. tools/list
            JsonNode list = postMcp(port, "tools/list", null, Map.of(
                "jsonrpc", "2.0", "id", 2, "method", "tools/list", "params", Map.of("_meta", META)));
            assertThat(list.has("error")).isFalse();
            assertThat(list.path("result").path("tools").isArray()).isTrue();
            assertThat(list.path("result").path("tools")).hasSize(2);

            // 3. tools/call greet -> anonymous principal without Spring Security
            JsonNode greet = postMcp(port, "tools/call", "greet", Map.of(
                "jsonrpc", "2.0", "id", 3, "method", "tools/call",
                "params", Map.of("_meta", META, "name", "greet", "arguments", Map.of("name", "consumer"))));
            assertThat(greet.path("result").path("isError").asBoolean()).isFalse();
            assertThat(greet.path("result").path("content").get(0).path("text").asText())
                .isEqualTo("hi:consumer;principal=anonymous");

            // 4. Guarded business & internal error sanitization + timeout without Spring Security
            String bizBody = postMcpRaw(port, "tools/call", "guarded_error", Map.of(
                "jsonrpc", "2.0", "id", 4, "method", "tools/call",
                "params", Map.of("_meta", META, "name", "guarded_error", "arguments", Map.of("mode", "biz"))));
            assertThat(bizBody).contains("BUSINESS_ERROR: CONSUMER_RULE_VIOLATED");

            String internalBody = postMcpRaw(port, "tools/call", "guarded_error", Map.of(
                "jsonrpc", "2.0", "id", 5, "method", "tools/call",
                "params", Map.of("_meta", META, "name", "guarded_error", "arguments", Map.of("mode", "internal"))));
            assertThat(internalBody).contains(DefaultMcpToolErrorMapper.PUBLIC_INTERNAL_TOOL_ERROR);
            assertThat(internalBody).doesNotContain("INTERNAL_CONSUMER_SECRET_ABC");

            String timeoutBody = postMcpRaw(port, "tools/call", "guarded_error", Map.of(
                "jsonrpc", "2.0", "id", 6, "method", "tools/call",
                "params", Map.of("_meta", META, "name", "guarded_error", "arguments", Map.of("mode", "timeout"))));
            assertThat(timeoutBody).contains(McpSyncStreamingGuard.STREAM_TIMEOUT_ERROR);
        }
    }

    @Test
    void disabledServerInMinimalConsumerExposesNoEndpoint() throws Exception {
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(DisabledMinimalConsumerApp.class)
            .run(
                "--server.port=0",
                "--mcp.modern.server.enabled=false",
                "--mcp.modern.server.spring-ai.bridge-enabled=true"
            )) {
            assertThat(ctx.getBeansOfType(McpServer.class)).isEmpty();
            assertThat(ctx.getBeansOfType(HttpServletMcpTransport.class)).isEmpty();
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

    private static JsonNode loadStandardMetadataFromInstalledStarterJar() throws Exception {
        URI codeSourceUri = McpModernServerProperties.class.getProtectionDomain().getCodeSource().getLocation().toURI();
        File artifactFile = new File(codeSourceUri);
        assertThat(artifactFile)
            .as("Installed starter JAR resolved from McpModernServerProperties CodeSource")
            .isFile();
        assertThat(artifactFile.getName())
            .as("Starter CodeSource must be the packaged JAR artifact")
            .startsWith("mcp-modern-boot35-starter-")
            .endsWith(".jar");

        try (JarFile jar = new JarFile(artifactFile)) {
            JarEntry standardEntry = jar.getJarEntry("META-INF/spring-configuration-metadata.json");
            assertThat(standardEntry)
                .as("Standard META-INF/spring-configuration-metadata.json inside %s", artifactFile.getName())
                .isNotNull();
            JarEntry additionalEntry = jar.getJarEntry("META-INF/additional-spring-configuration-metadata.json");
            assertThat(additionalEntry)
                .as("Build-time additional-spring-configuration-metadata.json must not remain orphaned inside %s", artifactFile.getName())
                .isNull();
            try (InputStream in = jar.getInputStream(standardEntry)) {
                return MAPPER.readTree(in);
            }
        }
    }

    private static JsonNode requireDefaultNode(Map<String, JsonNode> byName, String propertyName) {
        JsonNode prop = byName.get(propertyName);
        assertThat(prop).as("property %s", propertyName).isNotNull();
        assertThat(prop.has("defaultValue")).as("defaultValue present for %s", propertyName).isTrue();
        JsonNode val = prop.get("defaultValue");
        assertThat(val).as("defaultValue non-null for %s", propertyName).isNotNull();
        assertThat(val.isNull()).as("defaultValue not JSON null for %s", propertyName).isFalse();
        return val;
    }

    private static void assertBooleanDefault(Map<String, JsonNode> byName, String propertyName, boolean expected) {
        JsonNode val = requireDefaultNode(byName, propertyName);
        assertThat(val.isBoolean())
            .as("defaultValue for %s must be a JSON boolean, got %s", propertyName, val.getNodeType())
            .isTrue();
        assertThat(val.booleanValue()).as("defaultValue for %s", propertyName).isEqualTo(expected);
    }

    private static void assertStringDefault(Map<String, JsonNode> byName, String propertyName, String expected) {
        JsonNode val = requireDefaultNode(byName, propertyName);
        assertThat(val.isTextual())
            .as("defaultValue for %s must be a JSON string, got %s", propertyName, val.getNodeType())
            .isTrue();
        assertThat(val.textValue()).as("defaultValue for %s", propertyName).isEqualTo(expected);
    }

    private static void assertIntDefault(Map<String, JsonNode> byName, String propertyName, int expected) {
        JsonNode val = requireDefaultNode(byName, propertyName);
        assertThat(val.isIntegralNumber())
            .as("defaultValue for %s must be a JSON integral number, got %s", propertyName, val.getNodeType())
            .isTrue();
        assertThat(val.canConvertToInt())
            .as("defaultValue for %s must fit in 32-bit int range, got %s", propertyName, val)
            .isTrue();
        assertThat(val.intValue()).as("defaultValue for %s", propertyName).isEqualTo(expected);
    }

    private static void assertDurationDefault(Map<String, JsonNode> byName, String propertyName, Duration expected) {
        JsonNode val = requireDefaultNode(byName, propertyName);
        assertThat(val.isTextual())
            .as("defaultValue for %s must be a JSON duration string, got %s", propertyName, val.getNodeType())
            .isTrue();
        assertThat(DurationStyle.detectAndParse(val.textValue()))
            .as("parsed Duration defaultValue for %s", propertyName)
            .isEqualTo(expected);
    }

    private static void assertStringListDefault(Map<String, JsonNode> byName, String propertyName, List<String> expected) {
        JsonNode val = requireDefaultNode(byName, propertyName);
        assertThat(val.isArray())
            .as("defaultValue for %s must be a JSON array, got %s", propertyName, val.getNodeType())
            .isTrue();
        List<String> actual = new ArrayList<>();
        for (JsonNode elem : val) {
            assertThat(elem.isTextual())
                .as("element of %s must be a JSON string, got %s", propertyName, elem.getNodeType())
                .isTrue();
            actual.add(elem.textValue());
        }
        assertThat(actual).as("defaultValue for %s", propertyName).isEqualTo(expected);
    }

    private static void verifyStandardMetadata(JsonNode root, McpModernServerProperties defaults) throws Exception {
        // 1. Validate all 5 groups (no duplicates, valid classes, non-blank descriptions)
        JsonNode groups = root.path("groups");
        assertThat(groups.isArray()).isTrue();
        Map<String, JsonNode> groupsByName = new LinkedHashMap<>();
        for (JsonNode group : groups) {
            JsonNode gNameNode = group.get("name");
            assertThat(gNameNode != null && gNameNode.isTextual()).isTrue();
            String gName = gNameNode.textValue();
            assertThat(groupsByName.put(gName, group))
                .as("Duplicate group name: %s", gName)
                .isNull();
            assertThat(group.get("description") != null && group.get("description").isTextual()
                && !group.get("description").textValue().isBlank()).isTrue();
            assertThat(group.get("type") != null && group.get("type").isTextual()).isTrue();
            assertThat(Class.forName(group.get("type").textValue())).isNotNull();
        }
        assertThat(groupsByName.keySet()).containsExactlyInAnyOrder(
            "mcp.modern.server",
            "mcp.modern.server.state",
            "mcp.modern.server.spring-ai",
            "mcp.modern.server.streaming",
            "mcp.modern.server.observation"
        );

        // 2. Validate all 16 properties (no duplicates, valid sourceType classes, exact types)
        JsonNode props = root.path("properties");
        assertThat(props.isArray()).isTrue();
        Map<String, JsonNode> byName = new LinkedHashMap<>();
        for (JsonNode prop : props) {
            JsonNode nameNode = prop.get("name");
            assertThat(nameNode != null && nameNode.isTextual()).isTrue();
            String name = nameNode.textValue();
            assertThat(name).startsWith("mcp.modern.server.");
            assertThat(byName.put(name, prop))
                .as("Duplicate property name: %s", name)
                .isNull();
            assertThat(prop.get("description") != null && prop.get("description").isTextual()
                && !prop.get("description").textValue().isBlank()).isTrue();
            assertThat(prop.get("type") != null && prop.get("type").isTextual()
                && !prop.get("type").textValue().isBlank()).isTrue();
            assertThat(prop.get("sourceType") != null && prop.get("sourceType").isTextual()).isTrue();
            assertThat(Class.forName(prop.get("sourceType").textValue())).isNotNull();
        }

        Map<String, String> expectedTypes = new LinkedHashMap<>();
        expectedTypes.put("mcp.modern.server.enabled", "java.lang.Boolean");
        expectedTypes.put("mcp.modern.server.endpoint", "java.lang.String");
        expectedTypes.put("mcp.modern.server.server-name", "java.lang.String");
        expectedTypes.put("mcp.modern.server.server-version", "java.lang.String");
        expectedTypes.put("mcp.modern.server.allowed-origins", "java.util.List<java.lang.String>");
        expectedTypes.put("mcp.modern.server.allowed-hosts", "java.util.List<java.lang.String>");
        expectedTypes.put("mcp.modern.server.state.hmac-secret", "java.lang.String");
        expectedTypes.put("mcp.modern.server.state.verification-hmac-secrets", "java.util.List<java.lang.String>");
        expectedTypes.put("mcp.modern.server.state.allow-ephemeral-key", "java.lang.Boolean");
        expectedTypes.put("mcp.modern.server.state.ttl", "java.time.Duration");
        expectedTypes.put("mcp.modern.server.spring-ai.bridge-enabled", "java.lang.Boolean");
        expectedTypes.put("mcp.modern.server.streaming.default-timeout", "java.time.Duration");
        expectedTypes.put("mcp.modern.server.streaming.max-concurrency", "java.lang.Integer");
        expectedTypes.put("mcp.modern.server.streaming.max-queue-capacity", "java.lang.Integer");
        expectedTypes.put("mcp.modern.server.streaming.shutdown-grace-period", "java.time.Duration");
        expectedTypes.put("mcp.modern.server.observation.enabled", "java.lang.Boolean");

        assertThat(byName.keySet()).containsExactlyInAnyOrderElementsOf(expectedTypes.keySet());
        for (Map.Entry<String, String> entry : expectedTypes.entrySet()) {
            assertThat(byName.get(entry.getKey()).get("type").textValue())
                .as("type for %s", entry.getKey())
                .isEqualTo(entry.getValue());
        }

        // 3. Strictly verify ALL 16 default values without Jackson type coercion
        assertBooleanDefault(byName, "mcp.modern.server.enabled", defaults.isEnabled());
        assertStringDefault(byName, "mcp.modern.server.endpoint", defaults.getEndpoint());
        assertStringDefault(byName, "mcp.modern.server.server-name", defaults.getServerName());
        assertStringDefault(byName, "mcp.modern.server.server-version", defaults.getServerVersion());
        assertStringListDefault(byName, "mcp.modern.server.allowed-origins", defaults.getAllowedOrigins());
        assertStringListDefault(byName, "mcp.modern.server.allowed-hosts", defaults.getAllowedHosts());

        assertThat(byName.get("mcp.modern.server.state.hmac-secret").has("defaultValue")).isFalse();
        assertThat(defaults.getState().getHmacSecret()).isNull();
        assertStringListDefault(byName, "mcp.modern.server.state.verification-hmac-secrets", defaults.getState().getVerificationHmacSecrets());

        assertBooleanDefault(byName, "mcp.modern.server.state.allow-ephemeral-key", defaults.getState().isAllowEphemeralKey());
        assertDurationDefault(byName, "mcp.modern.server.state.ttl", defaults.getState().getTtl());
        assertBooleanDefault(byName, "mcp.modern.server.spring-ai.bridge-enabled", defaults.getSpringAi().isBridgeEnabled());
        assertDurationDefault(byName, "mcp.modern.server.streaming.default-timeout", defaults.getStreaming().getDefaultTimeout());
        assertIntDefault(byName, "mcp.modern.server.streaming.max-concurrency", defaults.getStreaming().getMaxConcurrency());
        assertIntDefault(byName, "mcp.modern.server.streaming.max-queue-capacity", defaults.getStreaming().getMaxQueueCapacity());
        assertDurationDefault(byName, "mcp.modern.server.streaming.shutdown-grace-period", defaults.getStreaming().getShutdownGracePeriod());
        assertBooleanDefault(byName, "mcp.modern.server.observation.enabled", defaults.getObservation().isEnabled());
    }

    @Test
    void packagedStarterJarShipsStandardSpringConfigurationMetadataMatchingAllProperties() throws Exception {
        JsonNode root = loadStandardMetadataFromInstalledStarterJar();
        verifyStandardMetadata(root, new McpModernServerProperties());
    }

    @Test
    void metadataVerifierRejectsMissingZeroDefaultStringifiedBooleanAndDuplicateProperty() throws Exception {
        JsonNode baseline = loadStandardMetadataFromInstalledStarterJar();
        McpModernServerProperties defaults = new McpModernServerProperties();

        // Negative control 1: removing zero defaultValue from max-queue-capacity must fail (no 0 coercion)
        JsonNode missingZero = baseline.deepCopy();
        for (JsonNode prop : missingZero.path("properties")) {
            if ("mcp.modern.server.streaming.max-queue-capacity".equals(prop.path("name").asText())) {
                ((ObjectNode) prop).remove("defaultValue");
            }
        }
        assertThatThrownBy(() -> verifyStandardMetadata(missingZero, defaults))
            .isInstanceOf(AssertionError.class);

        // Negative control 2: stringified boolean "false" for allow-ephemeral-key must fail (no string->bool coercion)
        JsonNode stringifiedBool = baseline.deepCopy();
        for (JsonNode prop : stringifiedBool.path("properties")) {
            if ("mcp.modern.server.state.allow-ephemeral-key".equals(prop.path("name").asText())) {
                ((ObjectNode) prop).put("defaultValue", "false");
            }
        }
        assertThatThrownBy(() -> verifyStandardMetadata(stringifiedBool, defaults))
            .isInstanceOf(AssertionError.class);

        // Negative control 3: duplicate property entry must fail
        JsonNode duplicateProp = baseline.deepCopy();
        ArrayNode propsArray = (ArrayNode) duplicateProp.path("properties");
        propsArray.add(propsArray.get(0).deepCopy());
        assertThatThrownBy(() -> verifyStandardMetadata(duplicateProp, defaults))
            .isInstanceOf(AssertionError.class);

        // Negative control 4: out-of-range 64-bit integer (1L << 32 wraps to 0 on intValue()) must fail
        JsonNode overflowInt = baseline.deepCopy();
        for (JsonNode prop : overflowInt.path("properties")) {
            if ("mcp.modern.server.streaming.max-queue-capacity".equals(prop.path("name").asText())) {
                ((ObjectNode) prop).put("defaultValue", 1L << 32);
            }
        }
        assertThatThrownBy(() -> verifyStandardMetadata(overflowInt, defaults))
            .isInstanceOf(AssertionError.class);
    }
}
