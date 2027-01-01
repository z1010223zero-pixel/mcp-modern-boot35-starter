package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpModernCodecAdversarialTest {
    private static final Instant NOW = Instant.parse("2026-07-28T00:00:00.123Z");
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final String PRIMARY = "a".repeat(32);
    private static final List<String> OLD = List.of("b".repeat(32), "c".repeat(32), "d".repeat(32), "e".repeat(32));
    private final RequestStateCodec rotating = codec(PRIMARY, NOW, OLD);
    private final McpRequestContext user = context("north/alice");

    private static RequestStateCodec codec(String key, Instant now, List<String> previous) {
        var props = new McpModernServerProperties();
        props.getState().setHmacSecret(key);
        props.getState().setVerificationHmacSecrets(previous);
        props.getState().setTtl(TTL);
        return McpModernServerAutoConfiguration.requestStateCodec(props, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static McpRequestContext context(String name) {
        var ctx = mock(McpRequestContext.class);
        when(ctx.transportContext()).thenReturn(McpTransportContext.create(
            Map.of(McpModernSecurityContextSupport.PRINCIPAL_KEY, name)));
        when(ctx.method()).thenReturn("tools/call");
        when(ctx.primitiveName()).thenReturn("lookup");
        return ctx;
    }

    @Test
    void acceptsAllFourFallbackKeysButSignsOnlyWithPrimary() {
        String current = rotating.seal(user, "current");
        assertThat(codec(PRIMARY, NOW, List.of()).open(user, current)).isEqualTo("current");
        for (String key : OLD) {
            var previous = codec(key, NOW, List.of());
            assertThat(previous.open(user, current)).isNull();
            assertThat(rotating.open(user, previous.seal(user, "old"))).isEqualTo("old");
        }
        assertThat(rotating.open(user, codec("f".repeat(32), NOW, List.of()).seal(user, "other"))).isNull();
    }

    @Test
    void expiryMayEqualNowPlusTtlButCannotExceedItByOneMillisecond() {
        for (String key : List.of(PRIMARY, OLD.get(3))) {
            String exact = codec(key, NOW, List.of()).seal(user, "exact");
            String future = codec(key, NOW.plusMillis(1), List.of()).seal(user, "future");
            assertThat(rotating.open(user, exact)).isEqualTo("exact");
            assertThat(rotating.open(user, future)).isNull();
            assertThat(codec(PRIMARY, NOW.plus(TTL), OLD).open(user, exact)).isEqualTo("exact");
            assertThat(codec(PRIMARY, NOW.plus(TTL).plusMillis(1), OLD).open(user, exact)).isNull();
        }
    }

    @Test
    void bindsFullTenantQualifiedNamesWithoutTruncationOrNormalization() {
        var previous = codec(OLD.get(3), NOW, List.of());
        for (String value : List.of("", "租户🔑é", "x".repeat(128 * 1024))) {
            for (String name : List.of(value + "/alice", "north/" + value, value)) {
                var owner = context(name);
                String token = previous.seal(owner, "state");
                assertThat(rotating.open(owner, token)).isEqualTo("state");
                assertThat(rotating.open(context(name + "x"), token)).isNull();
                assertThat(rotating.open(user, token)).isNull();
            }
        }
    }

    private static String sign(String encoded) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(OLD.get(3).getBytes(UTF_8), "HmacSHA256"));
        return encoded + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(encoded.getBytes(UTF_8)));
    }

    private String payload() {
        String token = rotating.seal(user, "state");
        return new String(Base64.getUrlDecoder().decode(token.substring(0, token.indexOf('.'))), UTF_8);
    }

    @Test
    void rejectsPaddedSignature() {
        assertThat(rotating.open(user, rotating.seal(user, "state") + "=")).isNull();
    }

    @Test
    void rejectsCorrectlySignedPaddedPayload() throws Exception {
        String json = payload();
        if (json.getBytes(UTF_8).length % 3 == 0) {
            json += " ";
        }
        String padded = Base64.getUrlEncoder().encodeToString(json.getBytes(UTF_8));
        assertThat(rotating.open(user, sign(padded.replace("=", "")))).isEqualTo("state");
        assertThat(rotating.open(user, sign(padded))).isNull();
    }

    @Test
    void rejectsMalformedJsonEvenWithValidFallbackMac() throws Exception {
        String json = payload();
        var encoder = Base64.getUrlEncoder().withoutPadding();
        assertThat(rotating.open(user, sign(encoder.encodeToString(json.getBytes(UTF_8))))).isEqualTo("state");
        for (String invalid : List.of("{", json.substring(0, json.length() - 1), json + " {}")) {
            assertThat(rotating.open(user, sign(encoder.encodeToString(invalid.getBytes(UTF_8))))).isNull();
        }
    }

    @Test
    void concurrentRoundTripsKeepStateAndIdentitiesIsolated() throws Exception {
        var previous = codec(OLD.get(3), NOW, List.of());
        int workers = 8;
        var barrier = new CyclicBarrier(workers);
        var pool = Executors.newFixedThreadPool(workers);
        var tasks = new ArrayList<Future<Void>>();
        try {
            for (int i = 0; i < workers; i++) {
                String name = "tenant-" + i + "/alice";
                var owner = context(name);
                tasks.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    for (int n = 0; n < 100; n++) {
                        String state = name + "-" + n;
                        String token = (n % 2 == 0 ? rotating : previous).seal(owner, state);
                        assertThat(rotating.open(owner, token)).isEqualTo(state);
                        assertThat(rotating.open(user, token)).isNull();
                    }
                    return null;
                }));
            }
            for (var task : tasks) {
                task.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
