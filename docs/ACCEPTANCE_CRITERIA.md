# Acceptance Criteria

## 1. General Rules

- **No `MockMvc` for Servlet transport verification**: `MockMvc` targets `DispatcherServlet` and does not accurately exercise a standalone `ServletRegistrationBean` (`HttpServletMcpTransport`), async Servlet SSE streaming, or Tomcat 10.1 container behavior. All transport acceptance tests must use a real HTTP client (e.g., JDK `java.net.http.HttpClient` or `curl`) against an embedded servlet container (`RANDOM_PORT`).
- **No borrowed conformance claims**: Passing tests inside upstream `modelcontextprotocol/java-sdk` does **not** count as this project passing conformance. This project must execute applicable MCP `2026-07-28` conformance scenarios against its own Spring Boot `3.5.x` server.
- **No silent BOM hijacking**: Every milestone must attach the resolved `mvn dependency:tree` proving Boot `3.5.16`'s managed container/runtime versions remain intact.

## 2. M0 Acceptance Checklist

### Host A (`poc/host-a-vanilla`)
- [x] Unauthenticated `POST /mcp` rejected with `401` via Spring Security `FilterChain`.
- [x] Untrusted `Origin` header rejected with `403` via `DefaultServerTransportSecurityValidator`.
- [x] `server/discover` returns `200` with JSON-RPC `2.0` envelope, matching `id`, no `error`, and `supportedVersions` containing `2026-07-28`.
- [x] `tools/call` (JSON) returns `200` and propagates authenticated `Principal` from `SecurityContextHolder`.
- [x] `tools/call` (SSE progress) returns `200` with `text/event-stream`, proving real-time incremental delivery of `step-1` progress frame while server task is gate-blocked before `step-2` and final JSON-RPC result on Tomcat `10.1.55`.
- [x] Domain/business failure returns HTTP `200` with `result.isError=true` (no `error` field); unknown tool returns HTTP `400` with JSON-RPC protocol error code `-32602` (no `result` field).
- [x] Abrupt client disconnect mid-SSE does not hang the server; subsequent requests succeed and the disconnected server task finishes cleanly within its bounded timeout.
- [ ] Explicit graceful shutdown test with an active in-flight SSE request during container stop (planned for M0 Day 3).

### Host B (`poc/host-b-spring-ai-11`)
- [x] Existing Spring AI `1.1.8` `@Tool` / `ToolCallback` exposed via MCP `2026-07-28` without modifying business method code (`OrderToolService`).
- [x] Parameter JSON Schema (`orderId`, `failAfterInsert`) and return semantics preserved via `tools/list` and `tools/call`.
- [x] Spring AOP `@PreAuthorize` enforced at execution time (unauthorized `bob` blocked with `ACCESS_DENIED`, authorized `alice` succeeds) and `@Transactional` commit + rollback verified against H2 database.
- [x] Exact dependency conflict report for keeping vs replacing `spring-ai-starter-mcp-server-webmvc:1.1.8` documented (`NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper`).

### M0 Day 3 (Security & Graceful Shutdown) — Pending
- [ ] Explicit shared `HmacRequestStateCodec` verification (cross-instance resume, TTL expiration, principal/tenant binding, tamper/mismatch rejection).
- [ ] Graceful shutdown test with an active in-flight SSE request during container stop.
- [ ] Final M0 Go/No-Go decision documented.

## 3. Audit & Verification Policy

- Passing unit/integration tests or green CI alone is **not** sufficient to declare end-to-end acceptance.
- All audit findings from `dot-audit/DOT-REVIEW.md` must be tracked in `docs/REVIEW_TRACKER.md` and independently verified by Dot before marking `VERIFIED`.
