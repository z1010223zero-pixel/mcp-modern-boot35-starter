package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.mcpmodern.boot35.McpModernStarterMultiNodeAndShutdownRealHttpTest.MrtrInvocationAudit;
import io.github.mcpmodern.boot35.McpModernStarterMultiNodeAndShutdownRealHttpTest.StarterMrtrNodeApp;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;

import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;

import static io.github.mcpmodern.boot35.McpModernStarterMultiNodeAndShutdownRealHttpTest.assertInvalidRequestStateRejection;
import static io.github.mcpmodern.boot35.McpModernStarterMultiNodeAndShutdownRealHttpTest.postMcp;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class McpModernMrtrBoundaryRealHttpTest {
    private static final String OLD = "a".repeat(32);
    private static final String NEW = "b".repeat(32);
    private static final String USER = "north/alice";
    private static final String TOOL = "mrtr_confirm";
    private static final long ISSUED = 1_800_000_000_000L;
    private static final long TTL_MS = 60_000;
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();
    private ServletWebServerApplicationContext issuer;
    private ServletWebServerApplicationContext verifier;
    private RequestStateCodec codec;
    private MrtrInvocationAudit audit;
    private String token;
    private int id;

    @Configuration
    static class BoundaryApp extends StarterMrtrNodeApp {
        // The host supplies tenant-qualified authentication names to the Starter.
        @Bean
        @Override
        UserDetailsService userDetailsService() {
            var users = new InMemoryUserDetailsManager();
            for (String name : new String[]{USER, "south/alice", "north/bob"}) {
                users.createUser(User.withUsername(name).password("{noop}secret").roles("USER").build());
            }
            return users;
        }

        @Bean
        Clock nodeClock() {
            return mock(Clock.class);
        }

        @Bean
        RequestStateCodec nodeCodec(McpModernServerProperties properties, Clock clock) {
            return McpModernServerAutoConfiguration.requestStateCodec(properties, clock);
        }

        @Bean
        McpSyncTool otherTool(McpJsonMapper mapper, MrtrInvocationAudit audit) {
            return McpSyncTool.of(McpSchema.Tool.builder("other", mapper, """
                {"type":"object","properties":{"orderId":{"type":"string"}}}
                """).description("Alternate replay target").build(), (ctx, request) -> {
                    audit.resumeInvocations.incrementAndGet();
                    throw new IllegalStateException("Replay reached the alternate tool");
                });
        }
    }

    @BeforeAll
    void start() {
        issuer = node("A", OLD);
        verifier = node("B", NEW,
            "--mcp.modern.server.state.verification-hmac-secrets[0]=" + OLD,
            "--mcp.modern.server.state.verification-hmac-secrets[1]=" + OLD,
            "--mcp.modern.server.state.verification-hmac-secrets[2]= " + OLD + " ");
        codec = verifier.getBean(RequestStateCodec.class);
        audit = verifier.getBean(MrtrInvocationAudit.class);
    }

    private static ServletWebServerApplicationContext node(String name, String key, String... args) {
        return (ServletWebServerApplicationContext) new SpringApplicationBuilder(BoundaryApp.class)
            .properties("server.port=0", "test.node-id=" + name, "mcp.modern.server.state.ttl=" + TTL_MS + "ms",
                "mcp.modern.server.state.hmac-secret=" + key).run(args);
    }

    @AfterAll
    void stop() {
        if (verifier != null) verifier.close();
        if (issuer != null) issuer.close();
    }

    @BeforeEach
    void issue() throws Exception {
        when(issuer.getBean(Clock.class).millis()).thenReturn(ISSUED);
        at(ISSUED);
        audit.resumeInvocations.set(0);
        audit.resumedRecords.clear();
        var response = call(issuer, USER, TOOL, null);
        assertThat(response.statusCode()).isEqualTo(200);
        var result = json.readTree(response.body()).path("result");
        assertThat(result.path("inputRequests").has("confirm")).isTrue();
        token = result.path("requestState").textValue();
        assertThat(token).isNotBlank();
        assertThat(codec.open(context(USER, TOOL), token)).isEqualTo("order=42;origin=A");
    }

    private void at(long millis) {
        when(verifier.getBean(Clock.class).millis()).thenReturn(millis);
    }

    private static McpRequestContext context(String user, String tool) {
        var ctx = mock(McpRequestContext.class);
        when(ctx.method()).thenReturn("tools/call");
        when(ctx.primitiveName()).thenReturn(tool);
        when(ctx.transportContext()).thenReturn(McpTransportContext.create(
            Map.of(McpModernSecurityContextSupport.PRINCIPAL_KEY, user)));
        return ctx;
    }

    private HttpResponse<String> call(ServletWebServerApplicationContext node, String user, String tool,
            String state) throws Exception {
        var request = json.createObjectNode().put("jsonrpc", "2.0").put("id", ++id).put("method", "tools/call");
        var params = request.putObject("params").put("name", tool);
        params.putObject("arguments").put("orderId", "42");
        params.putObject("_meta").put("io.modelcontextprotocol/protocolVersion", "2026-07-28")
            .putObject("io.modelcontextprotocol/clientCapabilities").putObject("elicitation").putObject("form");
        if (state != null) {
            params.put("requestState", state).putObject("inputResponses").putObject("confirm")
                .put("action", "accept").putObject("content").put("approved", true);
        }
        return postMcp(http, node.getWebServer().getPort(), user + ":secret", "tools/call", tool, request.toString());
    }

    private void reject(String user, String tool, String state) throws Exception {
        int before = audit.resumeInvocations.get();
        assertThat(codec.open(context(user, tool), state)).isNull();
        var response = call(verifier, user, tool, state);
        assertInvalidRequestStateRejection(json, response.statusCode(),
            response.headers().firstValue("Content-Type").orElse(""), response.body(), id);
        assertThat(audit.round1Invocations.get()).isZero();
        assertThat(audit.resumeInvocations.get()).isEqualTo(before);
        assertThat(audit.resumedRecords).hasSize(before);
        assertThat(issuer.getBean(MrtrInvocationAudit.class).resumeInvocations.get()).isZero();
    }

    private void accept() throws Exception {
        int before = audit.resumeInvocations.get();
        assertThat(codec.open(context(USER, TOOL), token)).isEqualTo("order=42;origin=A");
        var response = call(verifier, USER, TOOL, token);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(json.readTree(response.body()).at("/result/content/0/text").textValue())
            .contains("resumedBy=B,principal=" + USER + ",state=order=42;origin=A");
        assertThat(audit.resumeInvocations.get()).isEqualTo(before + 1);
    }

    @Test
    void acceptsThroughExpiryAndRejectsOneMillisecondLater() throws Exception {
        at(ISSUED + TTL_MS - 1);
        accept();
        at(ISSUED + TTL_MS);
        accept();
        at(ISSUED + TTL_MS + 1);
        reject(USER, TOOL, token);
    }

    @Test
    void rejectsAuthenticTokenFromOneMillisecondInTheFuture() throws Exception {
        at(ISSUED - 1);
        reject(USER, TOOL, token);
        at(ISSUED);
        accept();
    }

    @Test
    void rejectsMalformedPayloadsBeforeDispatch() throws Exception {
        int dot = token.indexOf('.');
        String payload = token.substring(0, dot);
        String signature = token.substring(dot);
        byte[] flipped = Base64.getUrlDecoder().decode(payload);
        flipped[flipped.length / 2] ^= 1;
        reject(USER, TOOL, payload.substring(0, dot - 4) + signature);
        reject(USER, TOOL, Base64.getUrlEncoder().withoutPadding().encodeToString(flipped) + signature);
        reject(USER, TOOL, "A".repeat(256 * 1024) + signature);
        reject(USER, TOOL, "!" + payload.substring(1) + signature);
        accept();
    }

    @Test
    void rejectsTenantPrincipalAndRegisteredToolSwapsIndependently() throws Exception {
        reject("south/alice", TOOL, token);
        reject("north/bob", TOOL, token);
        reject(USER, "other", token);
        accept();
    }

    @Test
    void duplicateKeysRemainUsableAndPaddingIsPartOfTheSecret() throws Exception {
        assertThat(((RotatingRequestStateCodec) codec).getAdditionalVerificationKeyCount()).isEqualTo(3);
        var properties = new McpModernServerProperties();
        properties.getState().setHmacSecret(" " + OLD + " ");
        properties.getState().setTtl(java.time.Duration.ofMillis(TTL_MS));
        var padded = McpModernServerAutoConfiguration.requestStateCodec(properties, verifier.getBean(Clock.class));
        var ctx = context(USER, TOOL);
        assertThat(padded.open(ctx, token)).isNull();
        token = padded.seal(ctx, "order=42;origin=A");
        accept();
    }
}
