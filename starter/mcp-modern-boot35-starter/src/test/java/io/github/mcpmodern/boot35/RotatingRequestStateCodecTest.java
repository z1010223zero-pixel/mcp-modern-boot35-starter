package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.RequestStateCodec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RotatingRequestStateCodecTest {

    private static final String OLD = "a".repeat(32);
    private static final String NEW = "b".repeat(32);
    private static final Duration TTL = Duration.ofMinutes(5);
    private static final Instant ISSUED = Instant.parse("2026-07-28T00:00:00Z");
    private final McpRequestContext context = mock(McpRequestContext.class);

    RotatingRequestStateCodecTest() {
        when(context.transportContext()).thenReturn(McpTransportContext.EMPTY);
        when(context.method()).thenReturn("tools/call");
        when(context.primitiveName()).thenReturn("lookup");
    }

    private static RequestStateCodec key(String secret, Instant now) {
        return HmacRequestStateCodec.builder()
            .key(secret.getBytes(StandardCharsets.UTF_8))
            .principalExtractor(ignored -> "alice")
            .clock(Clock.fixed(now, ZoneOffset.UTC)).ttl(TTL).build();
    }

    private static RotatingRequestStateCodec phaseTwo(Instant now) {
        return new RotatingRequestStateCodec(key(NEW, now), List.of(key(OLD, now)));
    }

    @Test
    void rejectsCorruptAndTruncatedBase64AndChangedPayload() {
        var codec = phaseTwo(ISSUED);
        String token = key(OLD, ISSUED).seal(context, "order-123");
        assertThat(codec.open(context, token)).isEqualTo("order-123");
        int separator = token.indexOf('.');
        assertThat(codec.open(context, token.substring(0, separator + 1) + "!")).isNull();
        assertThat(codec.open(context, token.substring(0, token.length() - 3))).isNull();

        String payload = new String(Base64.getUrlDecoder().decode(token.substring(0, separator)),
            StandardCharsets.UTF_8);
        assertThat(payload).contains("order-123");
        String changed = Base64.getUrlEncoder().withoutPadding().encodeToString(
            payload.replace("order-123", "order-124").getBytes(StandardCharsets.UTF_8));
        assertThat(codec.open(context, changed + token.substring(separator))).isNull();
    }

    @Test
    void rejectsUnknownSigningKey() {
        // The SDK carries no key ID. Present a valid token from outside the configured key set.
        var unknown = key("c".repeat(32), ISSUED);
        String token = unknown.seal(context, "state");
        assertThat(unknown.open(context, token)).isEqualTo("state");
        assertThat(phaseTwo(ISSUED).open(context, token)).isNull();
    }

    @Test
    void bothKeysAcceptTheExpiryInstantAndRejectTheNextMillisecond() {
        Instant expiry = ISSUED.plus(TTL);
        for (String secret : List.of(OLD, NEW)) {
            String token = key(secret, ISSUED).seal(context, "state");
            assertThat(phaseTwo(expiry.minusMillis(1)).open(context, token)).isEqualTo("state");
            assertThat(phaseTwo(expiry).open(context, token)).isEqualTo("state");
            assertThat(phaseTwo(expiry.plusMillis(1)).open(context, token)).isNull();
        }
    }

    @ParameterizedTest
    @NullAndEmptySource
    void rejectsMissingVerificationSecretAtItsConfiguredIndex(String invalid) {
        var properties = new McpModernServerProperties();
        properties.getState().setHmacSecret(OLD);
        properties.getState().setVerificationHmacSecrets(Arrays.asList(NEW, invalid));
        assertThatIllegalStateException()
            .isThrownBy(() -> new McpModernServerAutoConfiguration().mcpModernRequestStateCodec(properties))
            .withMessageContaining("verification-hmac-secrets[1] must not be blank");
    }

    @Test
    void rejectsNullCodecListButAllowsNoFallbackKeys() {
        var properties = new McpModernServerProperties();
        properties.getState().setHmacSecret(OLD);
        properties.getState().setVerificationHmacSecrets(null);
        assertThat(properties.getState().getVerificationHmacSecrets()).isEmpty();
        assertThat(new McpModernServerAutoConfiguration().mcpModernRequestStateCodec(properties))
            .isInstanceOf(McpModernServerAutoConfiguration.TimeBoundHmacCodec.class);

        var old = key(OLD, ISSUED);
        assertThatNullPointerException().isThrownBy(() -> new RotatingRequestStateCodec(old, null));
        var single = new RotatingRequestStateCodec(old, List.of());
        assertThat(single.open(context, single.seal(context, "state"))).isEqualTo("state");
        assertThat(single.open(context, key(NEW, ISSUED).seal(context, "other"))).isNull();
    }

    @Test
    void rollbackResumesOldSigningWhileAcceptingOutstandingNewTokens() {
        var old = key(OLD, ISSUED);
        var incoming = key(NEW, ISSUED);
        var phaseTwo = phaseTwo(ISSUED);
        String outstanding = phaseTwo.seal(context, "before");
        assertThat(old.open(context, outstanding)).isNull();
        var rolledBack = new RotatingRequestStateCodec(old, List.of(incoming));
        assertThat(rolledBack.open(context, outstanding)).isEqualTo("before");
        String resumed = rolledBack.seal(context, "after");
        assertThat(old.open(context, resumed)).isEqualTo("after");
        assertThat(incoming.open(context, resumed)).isNull();
        assertThat(phaseTwo.open(context, resumed)).isEqualTo("after");
    }
}
