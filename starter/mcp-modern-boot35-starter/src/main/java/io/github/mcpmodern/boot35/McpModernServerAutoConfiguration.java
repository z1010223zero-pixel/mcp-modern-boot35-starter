package io.github.mcpmodern.boot35;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HeaderAccessor;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Spring Boot 3.5.x auto-configuration for stateless MCP 2026-07-28 ("Modern") server support.
 *
 * <p>Mounts {@link HttpServletMcpTransport} via {@link ServletRegistrationBean} with {@code asyncSupported=true},
 * enforces fail-fast shared HMAC secret configuration for stateless {@code requestState}, wires
 * {@link DefaultServerTransportSecurityValidator}, and registers only explicit {@link McpSyncTool} beans
 * and opted-in {@link McpModernToolSource} contributors with fail-fast duplicate-name checks.</p>
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass({McpServer.class, HttpServletMcpTransport.class, JacksonMcpJsonMapper.class})
@ConditionalOnProperty(prefix = "mcp.modern.server", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(McpModernServerProperties.class)
public class McpModernServerAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(McpModernServerAutoConfiguration.class);
    private static final int MIN_HMAC_KEY_BYTES = 32;

    @Bean
    @ConditionalOnMissingBean
    public McpJsonMapper mcpModernJsonMapper(ObjectProvider<ObjectMapper> objectMapperProvider) {
        ObjectMapper mapper = objectMapperProvider.getIfAvailable(ObjectMapper::new);
        // Reject a second root value before dispatch without changing the host's REST mapper.
        return new JacksonMcpJsonMapper(mapper.copy().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS));
    }

    @Bean
    @ConditionalOnMissingBean
    public McpToolErrorMapper mcpModernToolErrorMapper() {
        return new DefaultMcpToolErrorMapper();
    }

    @Bean
    @ConditionalOnMissingBean
    public McpSyncStreamingGuard mcpModernSyncStreamingGuard(
            McpModernServerProperties properties,
            McpToolErrorMapper errorMapper) {
        McpModernServerProperties.Streaming streaming = properties.getStreaming();
        return new McpSyncStreamingGuard(
            streaming.getDefaultTimeout(),
            streaming.getMaxConcurrency(),
            streaming.getMaxQueueCapacity(),
            streaming.getShutdownGracePeriod(),
            errorMapper);
    }

    @Bean
    @ConditionalOnMissingBean
    public RequestStateCodec mcpModernRequestStateCodec(McpModernServerProperties properties) {
        return requestStateCodec(properties, Clock.systemUTC());
    }

    static RequestStateCodec requestStateCodec(McpModernServerProperties properties, Clock clock) {
        McpModernServerProperties.State stateProps = properties.getState();
        String secret = stateProps.getHmacSecret();
        List<String> verificationSecrets = stateProps.getVerificationHmacSecrets();
        boolean hasExplicitPrimary = secret != null && !secret.isBlank();
        byte[] keyBytes;
        if (hasExplicitPrimary) {
            keyBytes = secret.getBytes(StandardCharsets.UTF_8);
            if (keyBytes.length < MIN_HMAC_KEY_BYTES) {
                throw new IllegalStateException(
                    "mcp.modern.server.state.hmac-secret must be at least " + MIN_HMAC_KEY_BYTES
                        + " UTF-8 bytes (found " + keyBytes.length + ")");
            }
        } else if (stateProps.isAllowEphemeralKey()) {
            if (!verificationSecrets.isEmpty()) {
                throw new IllegalStateException(
                    "mcp.modern.server.state.verification-hmac-secrets requires an explicit "
                        + "mcp.modern.server.state.hmac-secret (cannot be combined with an ephemeral key)");
            }
            keyBytes = new byte[MIN_HMAC_KEY_BYTES];
            new SecureRandom().nextBytes(keyBytes);
            log.warn("mcp.modern.server.state.allow-ephemeral-key=true: generated an ephemeral HMAC key; "
                + "multi-instance stateless continuation will NOT work across nodes.");
        } else {
            throw new IllegalStateException(
                "mcp.modern.server.state.hmac-secret must be configured (at least 32 UTF-8 bytes) "
                    + "for stateless requestState signing, or explicitly set "
                    + "mcp.modern.server.state.allow-ephemeral-key=true for local development only.");
        }

        RequestStateCodec primaryCodec = buildHmacCodec(keyBytes, stateProps.getTtl(), clock);
        if (verificationSecrets.isEmpty()) {
            return primaryCodec;
        }

        List<RequestStateCodec> additionalCodecs = new ArrayList<>(verificationSecrets.size());
        for (int i = 0; i < verificationSecrets.size(); i++) {
            String verifySecret = verificationSecrets.get(i);
            if (verifySecret == null || verifySecret.isBlank()) {
                throw new IllegalStateException(
                    "mcp.modern.server.state.verification-hmac-secrets[" + i + "] must not be blank");
            }
            byte[] verifyBytes = verifySecret.getBytes(StandardCharsets.UTF_8);
            if (verifyBytes.length < MIN_HMAC_KEY_BYTES) {
                throw new IllegalStateException(
                    "mcp.modern.server.state.verification-hmac-secrets[" + i + "] must be at least "
                        + MIN_HMAC_KEY_BYTES + " UTF-8 bytes (found " + verifyBytes.length + ")");
            }
            additionalCodecs.add(buildHmacCodec(verifyBytes, stateProps.getTtl(), clock));
        }
        return new RotatingRequestStateCodec(primaryCodec, additionalCodecs);
    }

    private static RequestStateCodec buildHmacCodec(byte[] keyBytes, Duration ttl, Clock clock) {
        var delegate = HmacRequestStateCodec.builder()
            .key(keyBytes)
            .clock(clock)
            .ttl(ttl)
            .principalExtractor(ctx -> {
                Object principal = ctx.get(McpModernSecurityContextSupport.PRINCIPAL_KEY);
                return principal != null ? String.valueOf(principal) : null;
            })
            .build();
        return new TimeBoundHmacCodec(delegate, ttl.toMillis(), clock);
    }

    // SDK 2.2.1 signs exp but has no issuedAt. With a shared TTL, issuedAt = exp - ttl.
    record TimeBoundHmacCodec(HmacRequestStateCodec delegate, long ttlMillis, Clock clock)
            implements RequestStateCodec {
        private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

        @Override
        public String seal(McpRequestContext context, String state) {
            return delegate.seal(context, state);
        }

        @Override
        public String open(McpRequestContext context, String token) {
            // The SDK emits unpadded Base64URL but its decoder also accepts padding.
            if (token == null || token.indexOf('=') >= 0) {
                return null;
            }
            String state = delegate.open(context, token);
            if (state == null) {
                return null;
            }
            // Inspect only authenticated payloads. The SDK already enforces inclusive expiry.
            try {
                int separator = token.indexOf('.');
                // Decoders ignore unused low bits in the final Base64URL character.
                String signature = token.substring(separator + 1);
                byte[] bytes = Base64.getUrlDecoder().decode(signature);
                if (!Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(signature)) {
                    return null;
                }
                byte[] payload = Base64.getUrlDecoder().decode(token.substring(0, separator));
                var expiry = JSON.readTree(payload).path("exp");
                return expiry.isIntegralNumber() && expiry.canConvertToLong()
                    && expiry.longValue() <= Math.addExact(clock.millis(), ttlMillis) ? state : null;
            } catch (IOException | IllegalArgumentException | ArithmeticException invalid) {
                return null;
            }
        }
    }

    @Bean
    @ConditionalOnMissingBean
    public McpSyncToolRepository mcpModernSyncToolRepository(
            List<McpSyncTool> explicitTools,
            List<McpModernToolSource> toolSources,
            ObjectProvider<McpModernToolCustomizer> toolCustomizers) {
        List<McpModernToolCustomizer> customizers = toolCustomizers.orderedStream().toList();
        Map<String, McpSyncTool> tools = new LinkedHashMap<>();

        for (McpSyncTool tool : explicitTools) {
            registerUniqueTool(tools, applyCustomizers(tool, customizers));
        }
        for (McpModernToolSource source : toolSources) {
            for (McpSyncTool tool : source.getTools()) {
                registerUniqueTool(tools, applyCustomizers(tool, customizers));
            }
        }

        Map<String, McpSyncTool> immutableTools = Collections.unmodifiableMap(new LinkedHashMap<>(tools));
        return new CountedToolRepository() {
            @Override
            public int toolCount() {
                return immutableTools.size();
            }

            @Override
            public ToolsPage list(McpRequestContext ctx, String cursor) {
                return ToolsPage.of(immutableTools.values().stream().map(McpSyncTool::definition).toList());
            }

            @Override
            public McpSyncTool find(McpRequestContext ctx, String name) {
                return immutableTools.get(name);
            }
        };
    }

    // Health probes must not issue context-free list requests to application repositories.
    interface CountedToolRepository extends McpSyncToolRepository {
        int toolCount();
    }

    private static McpSyncTool applyCustomizers(McpSyncTool tool, List<McpModernToolCustomizer> customizers) {
        String originalName = tool.definition().name();
        McpSyncTool current = tool;
        for (McpModernToolCustomizer customizer : customizers) {
            current = Objects.requireNonNull(
                customizer.customize(current),
                "McpModernToolCustomizer returned null for tool '" + originalName + "'");
            if (!originalName.equals(current.definition().name())) {
                throw new IllegalStateException(
                    "McpModernToolCustomizer must not rename tool '" + originalName
                        + "' to '" + current.definition().name() + "'");
            }
        }
        return current;
    }

    private static void registerUniqueTool(Map<String, McpSyncTool> tools, McpSyncTool tool) {
        String name = tool.definition().name();
        if (tools.containsKey(name)) {
            throw new IllegalStateException("Duplicate MCP tool name detected: '" + name + "'");
        }
        tools.put(name, tool);
    }

    @Bean
    @ConditionalOnMissingBean
    public McpServer mcpModernServer(
            McpModernServerProperties properties,
            McpJsonMapper jsonMapper,
            RequestStateCodec requestStateCodec,
            McpSyncToolRepository toolRepository) {
        return McpServer.builder()
            .serverInfo(McpSchema.Implementation.builder(
                properties.getServerName(), properties.getServerVersion()).build())
            .jsonMapper(jsonMapper)
            .requestStateCodec(requestStateCodec)
            .feature(ToolsFeature.ofSync(toolRepository))
            .build();
    }

    @Bean
    @ConditionalOnMissingBean
    public HttpServletMcpTransport mcpModernHttpServletTransport(
            McpModernServerProperties properties,
            McpServer mcpServer,
            McpJsonMapper jsonMapper) {
        DefaultServerTransportSecurityValidator.Builder validatorBuilder =
            DefaultServerTransportSecurityValidator.builder();
        if (!properties.getAllowedOrigins().isEmpty()) {
            validatorBuilder.allowedOrigins(allowlist(properties.getAllowedOrigins(), "allowed-origins"));
        }
        if (!properties.getAllowedHosts().isEmpty()) {
            validatorBuilder.allowedHosts(allowlist(properties.getAllowedHosts(), "allowed-hosts"));
        }

        var security = validatorBuilder.build();
        return HttpServletMcpTransport.builder(mcpServer)
            .endpoint(properties.getEndpoint())
            .jsonMapper(jsonMapper)
            .httpHeaderValidator(headers -> {
                security.validate(new AuthorityHeaders(headers));
                validateMediaHeaders(headers);
            })
            .contextExtractor(req -> McpModernSecurityContextSupport.extractTransportContext())
            .build();
    }

    private static List<String> allowlist(List<String> values, String property) {
        return values.stream().map(value -> {
            String pattern = value.strip().toLowerCase(Locale.ROOT).replaceFirst("/$", "");
            // The SDK supports a wildcard port on a concrete authority, never a wildcard host.
            String base = pattern.endsWith(":*") ? pattern.substring(0, pattern.length() - 2) : pattern;
            if (base.isEmpty() || base.contains("*") || base.endsWith("://")) {
                throw new IllegalArgumentException("mcp.modern.server." + property + " requires a concrete host");
            }
            return pattern;
        }).toList();
    }

    private record AuthorityHeaders(HeaderAccessor delegate) implements HeaderAccessor {
        @Override
        public List<String> getHeader(String name) {
            List<String> values = delegate.getHeader(name);
            if (values == null || !("Host".equalsIgnoreCase(name) || "Origin".equalsIgnoreCase(name))) {
                return values;
            }
            return values.stream().map(value -> value.toLowerCase(Locale.ROOT)).toList();
        }

        @Override
        public List<String> getHeaderNames() {
            return delegate.getHeaderNames();
        }
    }

    // The SDK checks the base JSON type but ignores its parameters and Accept syntax.
    static void validateMediaHeaders(HeaderAccessor headers) throws ServerTransportSecurityException {
        List<String> types = headers.getHeader("Content-Type");
        if (types == null || types.size() != 1) {
            throw new ServerTransportSecurityException(415, "Expected one Content-Type");
        }
        try {
            var charset = MediaType.parseMediaType(types.get(0)).getCharset();
            if (charset != null && !StandardCharsets.UTF_8.equals(charset)) {
                throw new ServerTransportSecurityException(415, "Expected UTF-8");
            }
        } catch (IllegalArgumentException invalid) {
            throw new ServerTransportSecurityException(415, "Invalid Content-Type");
        }
        try {
            List<String> accepts = headers.getHeader("Accept");
            if (accepts != null && !accepts.isEmpty()) {
                MediaType.parseMediaTypes(accepts);
            }
        } catch (IllegalArgumentException invalid) {
            throw new ServerTransportSecurityException(400, "Invalid Accept");
        }
    }

    // The SDK reads the request synchronously and silently replaces malformed bytes in String conversion.
    // Validate as it reads so its size limits and header checks still precede dispatch, without a second body copy.
    @Bean
    public FilterRegistrationBean<Filter> mcpModernFramingFilter() {
        FilterRegistrationBean<Filter> registration = new FilterRegistrationBean<>((request, response, chain) -> {
            var http = (HttpServletRequest) request;
            var reply = (HttpServletResponse) response;
            if (!"POST".equals(http.getMethod())) {
                reply.setHeader("Allow", "POST");
                reply.setStatus(405);
                return;
            }
            try {
                chain.doFilter(new HttpServletRequestWrapper(http) {
                    @Override
                    public String getCharacterEncoding() {
                        return StandardCharsets.UTF_8.name();
                    }

                    @Override
                    public ServletInputStream getInputStream() throws IOException {
                        return new Utf8InputStream(super.getInputStream());
                    }
                }, response);
            } catch (MalformedInputException malformed) {
                reply.sendError(400);
            }
        });
        registration.addServletNames("mcpModernServlet");
        registration.setDispatcherTypes(DispatcherType.REQUEST);
        registration.setAsyncSupported(true);
        return registration;
    }

    private static final class Utf8InputStream extends ServletInputStream {
        private final ServletInputStream source;
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
        private final ByteBuffer bytes = ByteBuffer.allocate(4096);
        private final CharBuffer chars = CharBuffer.allocate(bytes.capacity());

        Utf8InputStream(ServletInputStream source) {
            this.source = source;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = source.read(buffer, offset, length);
            int remaining = count;
            do {
                int size = Math.min(bytes.remaining(), Math.max(remaining, 0));
                bytes.put(buffer, offset, size).flip();
                var result = decoder.decode(bytes, chars.clear(), count == -1);
                if (result.isError()) result.throwException();
                bytes.compact(); // Preserve a partial multibyte sequence across reads.
                offset += size;
                remaining -= size;
            } while (remaining > 0);
            return count;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) == -1 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        @Override public boolean isFinished() { return source.isFinished(); }
        @Override public boolean isReady() { return source.isReady(); }
        @Override public void setReadListener(ReadListener listener) { source.setReadListener(listener); }
    }

    @Bean(name = "mcpModernServletRegistration")
    @ConditionalOnMissingBean(name = "mcpModernServletRegistration")
    public ServletRegistrationBean<HttpServletMcpTransport> mcpModernServletRegistration(
            McpModernServerProperties properties,
            HttpServletMcpTransport transport) {
        ServletRegistrationBean<HttpServletMcpTransport> reg =
            new ServletRegistrationBean<>(transport, properties.getEndpoint());
        reg.setName("mcpModernServlet");
        reg.setAsyncSupported(true);
        reg.setLoadOnStartup(1);
        return reg;
    }

    @Bean(name = "mcpModernTransportLifecycle")
    @ConditionalOnMissingBean(name = "mcpModernTransportLifecycle")
    public SmartLifecycle mcpModernTransportLifecycle(
            HttpServletMcpTransport transport,
            McpServer mcpServer) {
        // HttpServletMcpTransport.closeGracefully() is terminal. Only a new context can reopen it.
        enum State { NEW, RUNNING, CLOSED }
        var state = new AtomicReference<>(State.NEW);
        return new SmartLifecycle() {
            @Override
            public void start() {
                state.compareAndSet(State.NEW, State.RUNNING);
            }

            @Override
            public void stop() {
                if (state.compareAndSet(State.RUNNING, State.CLOSED)) {
                    try {
                        transport.closeGracefully();
                    } finally {
                        mcpServer.closeGracefully();
                    }
                }
            }

            @Override
            public boolean isRunning() {
                return state.get() == State.RUNNING;
            }

            @Override
            public int getPhase() {
                // Stop AFTER WebServerGracefulShutdownLifecycle (DEFAULT_PHASE - 1024) drains Tomcat
                return 0;
            }
        };
    }
}
