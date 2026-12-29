# Acceptance Criteria

## 1. General Rules

- **No `MockMvc` for Servlet transport verification**: `MockMvc` targets `DispatcherServlet` and does not accurately exercise a standalone `ServletRegistrationBean` (`HttpServletMcpTransport`), async Servlet SSE streaming, or Tomcat 10.1 container behavior. All transport acceptance tests must use a real HTTP client (e.g., JDK `java.net.http.HttpClient` or `curl`) against an embedded servlet container (`RANDOM_PORT`).
- **No borrowed conformance claims**: Passing tests inside upstream `modelcontextprotocol/java-sdk` does **not** count as this project passing conformance. This project must execute applicable MCP `2026-07-28` conformance scenarios against its own Spring Boot `3.5.x` server.
- **No silent BOM hijacking**: Every milestone must attach the resolved `mvn dependency:tree` proving Boot `3.5.16`'s managed container/runtime versions remain intact.

## 2. M0 Acceptance Checklist

### Host A (`poc/host-a-vanilla`)
- [x] Unauthenticated `POST /mcp` rejected with `401` via Spring Security `FilterChain`.
- [x] Untrusted `Origin` header rejected with `403` via `DefaultServerTransportSecurityValidator`.
- [x] `server/discover` returns `200` with strict JSON-RPC `2.0` envelope (`isIntegralNumber()` + exact `id`, no `error`, negative type-mismatch self-check) and `supportedVersions` containing `2026-07-28`.
- [x] `tools/call` (JSON) returns `200` and propagates authenticated `Principal` from `SecurityContextHolder`.
- [x] `tools/call` (SSE progress) returns `200` with `text/event-stream`, proving real-time incremental delivery of `step-1` progress frame while server task is gate-blocked before `step-2` and final JSON-RPC result on Tomcat `10.1.55`.
- [x] Domain/business failure returns HTTP `200` with `result.isError=true` (no `error` field); unknown tool returns HTTP `400` with strict integral JSON-RPC protocol error code `-32602` (no `result` field).
- [x] Abrupt client disconnect mid-SSE (with bounded 2s frame read, exact `progressToken`/`step-1` check, and active-before-disconnect proof) does not hang the server; subsequent requests succeed and the disconnected server task finishes cleanly within its bounded timeout.
- [x] Explicit graceful shutdown test (`server.shutdown=graceful`) with an active in-flight SSE request during container stop uses per-frame bounded deadlines, a positive pre-shutdown probe (`200`), a strict Tomcat drain barrier (accepting only HTTP `503` or `ConnectException`, never `HttpTimeoutException`), negative self-checks for stalled SSE reads and slow-but-accepting servers, plus forced shutdown timeout verification (`--spring.lifecycle.timeout-per-shutdown-phase=400ms` aborting graceful wait and closing the connector within a bounded window in `HostADay3VerificationTest`).
- [x] Official Modern MCP Java SDK client (`McpClient.sync` + `HttpClientMcpTransport`) end-to-end interoperability verified against embedded Tomcat `10.1.55` (`discover`, `listTools`, JSON `tools/call`, real-time SSE progress callback, business error, and protocol error in `HostAModernClientInteropTest`).

### Host B (`poc/host-b-spring-ai-11`)
- [x] Existing Spring AI `1.1.8` `@Tool` / `ToolCallback` exposed via MCP `2026-07-28` without modifying business method code (`OrderToolService`).
- [x] Full `JsonNode` tree JSON Schema equality (capturing top-level attributes such as `additionalProperties`) and `description` preserved against the fixed original Spring AI `1.1.8` `ToolCallback` baseline, with a negative top-level mutation test, exact exposed tool set (`DOT-004`), and complex `@ToolParam` parity (nested Java `record`, `enum`, `List<String>`, optional `required=false` parameter + real HTTP `tools/call` in `HostBComplexSchemaHttpTest`).
- [x] Fail-fast startup detection (`IllegalStateException`) when multiple `ToolCallbackProvider`s declare duplicate tool names, verified in both direct bridge unit tests (`DOT-005`) and full Spring Boot context startup (`HostBDuplicateProviderStartupTest`).
- [x] Spring AOP `@PreAuthorize` enforced at execution time (unauthorized `bob` blocked with stable `ACCESS_DENIED`, authorized `alice` succeeds) and `@Transactional` commit + rollback verified against H2 database without leaking internal exception messages (`HostBRealHttpIntegrationTest`, `HostBErrorContractHttpTest`, Issue `#1`).
- [x] Reproducible Path B2 conflict probe (`mvn -B -Plegacy-mcp-coexistence test` in `poc/host-b-spring-ai-11`) verified to reproduce `NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper` against `spring-ai-starter-mcp-server-webmvc:1.1.8`.

### M0 Day 3 (Security & Go/No-Go)
- [x] Explicit shared-key `HmacRequestStateCodec` verification (cross-instance resume, wrong-key/tamper/principal/tenant/TTL rejection, and plaintext non-confidentiality check in `HostADay3VerificationTest`).
- [x] Real two-node embedded Tomcat `10.1.55` HTTP MRTR continuation verified (`HostAMultiNodeMrtrHttpTest`: Node 1 seals `requestState` via shared-key `HmacRequestStateCodec`, Node 2 resumes over HTTP, and cross-principal hijack / mid-token tamper are rejected with HTTP `400` + JSON-RPC `-32602`).
- [ ] Business-level MRTR idempotency / external replay deduplication (host-application scope; 3-phase zero-downtime HMAC key rotation is implemented in the Starter via `mcp.modern.server.state.verification-hmac-secrets`).
- [ ] Independent review by Dot (`dot-audit/DOT-REVIEW.md`) and final M0 Go/No-Go decision before M1 Starter expansion.

## 3. Audit & Verification Policy

- Passing unit/integration tests or green CI alone is **not** sufficient to declare end-to-end acceptance.
- All audit findings from `dot-audit/DOT-REVIEW.md` must be tracked in `docs/REVIEW_TRACKER.md` and independently verified by Dot before marking `VERIFIED`.
