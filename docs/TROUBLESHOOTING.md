# Troubleshooting MCP 2026-07-28 on Spring Boot 3.5.x

This guide uses the repository's tested combination of Boot 3.5.16, Jackson 2 and MCP Java SDK 2.2.1. Run the example commands from the repository root.

## Startup fails with `NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper`

Check the application's runtime dependency tree for a legacy Spring AI MCP server starter, including transitive dependencies. Run `mvn dependency:tree -Dscope=runtime` in the application module.

The Spring AI 1.1.8 MCP WebMVC starter expects the older SDK's `io.modelcontextprotocol.json.jackson` package. The modern SDK's Jackson 2 adapter lives under `io.modelcontextprotocol.json.jackson2`. Changing the Boot-managed Jackson version cannot restore that package.

1. Remove or exclude `spring-ai-starter-mcp-server-*` and the legacy MCP server auto-configuration it brings in. Keep the modern starter and check that `mcp-core` and `mcp-json-jackson2` resolve to 2.2.1.
2. To reuse Spring AI tools, retain `spring-ai-model`, expose the tools through a `ToolCallbackProvider` bean and set `mcp.modern.server.spring-ai.bridge-enabled=true`.
3. Restart and verify `tools/list` and a representative `tools/call`. Compare with the [working bridge example](../poc/host-b-spring-ai-11/). Its default tests should pass. The second command intentionally reproduces the startup failure.

```sh
mvn -f poc/host-b-spring-ai-11/pom.xml -B test
mvn -f poc/host-b-spring-ai-11/pom.xml -B -Plegacy-mcp-coexistence test
```

## MCP health is missing or out of service

Since 0.2.0, the starter registers `mcpModernHealthIndicator` when the servlet server
and Actuator health are enabled. Check `management.health.mcpModern.enabled` and
Actuator component visibility before diagnosing a missing `mcpModern` component.
With details visible, look for `protocol`, `toolCount`, `hmacMode` and
`streamingGuard` (`maxConcurrency`, `active`, `queued`). Custom repositories or
codecs may omit the count or mode. A stopped transport or shut-down guard gives
`OUT_OF_SERVICE`. Tomcat may already have stopped accepting connections.

## HTTP errors at /mcp

These checks describe the unreleased checkout. Use valid credentials and an
allowed Host and Origin so the request reaches the default MCP filters.

| HTTP status | What to check |
| --- | --- |
| `400` | Send a nonempty UTF-8 JSON body. Malformed UTF-8 bytes fail before dispatch, even inside a JSON string. Check for malformed media ranges in `Accept`. Try `Accept: application/json, text/event-stream`. |
| `415` | Send exactly one `Content-Type: application/json` header. Missing, duplicate, malformed or unsupported types fail. Omit the charset or specify `charset=UTF-8`. Invalid and non-UTF-8 charsets fail even with valid body bytes. |
| `405` | Use POST. Other methods reaching the framing filter return `Allow: POST`. Check whether a proxy or host filter handles OPTIONS first. |

For a 400 with JSON-RPC `-32020`, compare
`MCP-Protocol-Version` with `params._meta["io.modelcontextprotocol/protocolVersion"]`
and check `Mcp-Method` and any required `Mcp-Name`.
For `-32700`, check for excessive nesting or extra data after the JSON value.
SDK 2.2.1 rejects bodies over 16 MiB with 413 even for chunked uploads.
A reverse proxy can impose a smaller limit.

## Observations stay open after async redispatch

Servlet listeners belong to one async cycle. If a dispatch starts another
cycle, the starter re-registers the listener on the new context in `onStartAsync`.
Timeout and error callbacks record the outcome. The final `onComplete` runs
unfinished stream cleanups and stops the HTTP observation exactly once.
If it stays open, check that the last cycle completes and that any replacement
filter reattaches its listener on every restart.

## Continuations fail intermittently during HMAC rotation

If a retry with `requestState` returns HTTP 400 and JSON-RPC `-32602`, check whether the issuing and resuming replicas share keys, TTL and principal identity. Check clock skew. Compare secret **versions** in deployment configuration without logging tokens or key material. HMAC protects integrity. The payload remains readable.

The unreleased `TimeBoundHmacCodec` rejects signed state when `exp > now + ttl`
on the verifying node, including for rotation keys. A fast issuer or a shorter
verifier TTL can cause this even with matching keys. Compare clocks and TTLs
before rotating again. The accepted time window is `now <= exp <= now + ttl`
in milliseconds. The host still owns replay protection.

Use the following properties under `mcp.modern.server.state`. OLD and NEW stand for distinct secret values of at least 32 UTF-8 bytes each. Use shared secrets across replicas. Ephemeral keys cannot support this rollout.

| Phase | `hmac-secret` signs | `verification-hmac-secrets` | When to advance |
| --- | --- | --- | --- |
| 1. Pre-stage | OLD | [NEW] | Confirm every replica can verify NEW before any replica signs with it. |
| 2. Switch | NEW | [OLD] | Test continuation in both directions during the rollout. Record when the last OLD signer stopped. |
| 3. Retire | NEW | [] | Enter this phase only after all OLD tokens have expired. |

Wait **past** the longest issuing TTL (default 5 minutes) from the last possible OLD issuance, allowing for clock skew. SDK 2.2.1 still accepts a token at the exact expiry millisecond. Omit the verification list or use an empty list for single-key operation. A blank or null entry fails startup.

**Rollback from phase 2** restores phase 1 on every replica. Keep NEW as a verification key so requests issued during phase 2 can finish. Confirm that a NEW token resumes on a rolled-back node and that its freshly issued OLD token resumes on a phase 2 node. To return to OLD alone, wait past the same expiry window measured from the last NEW issuance. If phase 3 has already started, first restore phase 2 everywhere before resuming OLD signing.

## Tomcat stops accepting requests while an SSE stream is active

Use graceful shutdown and allow enough time for the longest expected in-flight stream. For example, for streams expected to finish within 30 seconds, start with the following and allow additional time in the process supervisor for other shutdown phases.

```properties
server.shutdown=graceful
spring.lifecycle.timeout-per-shutdown-phase=45s
```

Remove the instance from routing, then initiate graceful shutdown. To verify the drain in a test, first confirm a fresh request succeeds and an existing SSE client receives progress. During shutdown a new direct connection may be refused or return HTTP 503. A probe timeout alone is inconclusive. Check that the original client receives its final result and reaches EOF.

If progress arrives but the final result is missing, compare the stream duration with the shutdown phase timeout, proxy timeout and process termination deadline. Tomcat can abort an unfinished stream when the grace period expires. An initial HTTP 200 only confirms that the response started. Guarded callbacks should honor interruption and release resources in `finally`. A callback that ignores interruption keeps its worker occupied until it exits.

## Maven Central polling fails on `"warnings"` (maintainers)

During the 0.1.0 upload, `central-publishing-maven-plugin` 0.7.0 threw Jackson's `UnrecognizedPropertyException` while reading the Central deployment status. The upload may already have succeeded. Check the existing deployment ID and validation status in the Central Portal before retrying.

Version 0.12.0 fixed this polling failure for this project. Check the effective release profile for a stale plugin pin with `mvn -f starter/mcp-modern-boot35-starter/pom.xml -Prelease help:effective-pom`. Keep the application Jackson BOM unchanged. Follow the [release checklist](RELEASE_CHECKLIST.md) to preserve the verified signed artifacts and avoid a duplicate upload.
