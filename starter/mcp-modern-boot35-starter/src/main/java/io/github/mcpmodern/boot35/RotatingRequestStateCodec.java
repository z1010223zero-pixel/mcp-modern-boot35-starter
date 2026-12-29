package io.github.mcpmodern.boot35;

import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.RequestStateCodec;

import java.util.List;
import java.util.Objects;

/**
 * {@link RequestStateCodec} decorator supporting zero-downtime HMAC key rotation across stateless replicas.
 *
 * <p><strong>Rotation Contract:</strong></p>
 * <ul>
 *   <li>{@link #seal(McpRequestContext, String)} always signs new {@code requestState} tokens using the
 *       {@code primaryCodec} ({@code mcp.modern.server.state.hmac-secret}).</li>
 *   <li>{@link #open(McpRequestContext, String)} attempts {@code primaryCodec} first, then each configured
 *       previous codec in order ({@code mcp.modern.server.state.previous-hmac-secrets}), returning the first
 *       successful verification result or {@code null} if every key rejects the token.</li>
 *   <li>Recommended rolling-upgrade sequence:
 *       (1) deploy all nodes with {@code hmac-secret=NEW} and {@code previous-hmac-secrets=[OLD]};
 *       (2) wait until all nodes run the new config and in-flight {@code OLD} tokens expire (TTL elapsed);
 *       (3) remove {@code OLD} from {@code previous-hmac-secrets}.</li>
 *   <li><strong>Integrity != Confidentiality:</strong> As with {@code HmacRequestStateCodec}, HMAC signing
 *       provides tamper detection and authenticity only, not encryption. Principal binding and TTL
 *       expiration continue to be enforced identically on every key.</li>
 * </ul>
 */
public final class RotatingRequestStateCodec implements RequestStateCodec {

    private final RequestStateCodec primaryCodec;
    private final List<RequestStateCodec> previousCodecs;

    public RotatingRequestStateCodec(RequestStateCodec primaryCodec, List<RequestStateCodec> previousCodecs) {
        this.primaryCodec = Objects.requireNonNull(primaryCodec, "primaryCodec must not be null");
        this.previousCodecs = List.copyOf(Objects.requireNonNull(previousCodecs, "previousCodecs must not be null"));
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
        for (RequestStateCodec previous : previousCodecs) {
            opened = previous.open(context, token);
            if (opened != null) {
                return opened;
            }
        }
        return null;
    }

    public int getPreviousKeyCount() {
        return previousCodecs.size();
    }
}
