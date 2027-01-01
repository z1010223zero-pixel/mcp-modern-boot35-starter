package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.RequestStateCodec;

import java.util.List;
import java.util.Objects;

/**
 * {@link RequestStateCodec} decorator supporting 3-phase zero-downtime HMAC key rotation across stateless replicas.
 *
 * <p><strong>Rotation Contract (Mandatory 3-Phase Rolling Upgrade):</strong></p>
 * <ul>
 *   <li>{@link #seal(McpRequestContext, String)} always signs new {@code requestState} tokens using the
 *       {@code primaryCodec} ({@code mcp.modern.server.state.hmac-secret}).</li>
 *   <li>{@link #open(McpRequestContext, String)} attempts {@code primaryCodec} first, then each configured
 *       additional verification codec in order ({@code mcp.modern.server.state.verification-hmac-secrets}),
 *       returning the first successful verification result or {@code null} if every key rejects the token.</li>
 *   <li><strong>Phase 1 (Pre-stage incoming key):</strong> Deploy <em>all</em> replicas with
 *       {@code hmac-secret=OLD} and {@code verification-hmac-secrets=[NEW]}. Every replica continues sealing
 *       with {@code OLD} while learning to verify {@code NEW}.</li>
 *   <li><strong>Phase 2 (Switch signing key):</strong> Only after <em>all</em> replicas complete Phase 1,
 *       deploy {@code hmac-secret=NEW} and {@code verification-hmac-secrets=[OLD]}. During the mixed rollout,
 *       both {@code OLD -&gt; NEW} and {@code NEW -&gt; OLD} cross-node continuations succeed.</li>
 *   <li><strong>Phase 3 (Wait past TTL, then retire):</strong> After <em>all</em> replicas complete Phase 2
 *       and more than {@code mcp.modern.server.state.ttl} has elapsed since the last {@code OLD}-sealed token
 *       was issued, remove {@code OLD} ({@code hmac-secret=NEW}, {@code verification-hmac-secrets=[]}).</li>
 *   <li><strong>Important:</strong> Skipping Phase 1 (issuing {@code NEW}-signed tokens while un-upgraded
 *       replicas only know {@code OLD}) requires atomic switchover or traffic isolation and is <em>not</em>
 *       zero-downtime.</li>
 *   <li><strong>Integrity != Confidentiality:</strong> As with {@code HmacRequestStateCodec}, HMAC signing
 *       provides tamper detection and authenticity only, not encryption. Principal binding and TTL
 *       expiration continue to be enforced identically on every key.</li>
 * </ul>
 */
public final class RotatingRequestStateCodec implements RequestStateCodec {

    private final RequestStateCodec primaryCodec;
    private final List<RequestStateCodec> additionalVerificationCodecs;

    public RotatingRequestStateCodec(
            RequestStateCodec primaryCodec, List<RequestStateCodec> additionalVerificationCodecs) {
        this.primaryCodec = Objects.requireNonNull(primaryCodec, "primaryCodec must not be null");
        this.additionalVerificationCodecs = List.copyOf(
            Objects.requireNonNull(additionalVerificationCodecs, "additionalVerificationCodecs must not be null"));
    }

    @Override
    public String seal(McpRequestContext context, String state) {
        return primaryCodec.seal(context, state);
    }

    @Override
    public String open(McpRequestContext context, String token) {
        String opened = primaryCodec.open(context, token);
        if (opened != null) {
            return opened;
        }
        for (RequestStateCodec candidate : additionalVerificationCodecs) {
            opened = candidate.open(context, token);
            if (opened != null) {
                return opened;
            }
        }
        return null;
    }

    public int getAdditionalVerificationKeyCount() {
        return additionalVerificationCodecs.size();
    }
}
