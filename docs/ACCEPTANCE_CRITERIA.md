# Acceptance Criteria

## 1. General Rules

- **No `MockMvc` for Servlet transport verification**: `MockMvc` targets `DispatcherServlet` and does not accurately exercise a standalone `ServletRegistrationBean` (`HttpServletMcpTransport`), async Servlet SSE streaming, or Tomcat 10.1 container behavior. All transport acceptance tests must use a real HTTP client (e.g., JDK `java.net.http.HttpClient` or `curl`) against an embedded servlet container (`RANDOM_PORT`).
- **No borrowed conformance claims**: Passing tests inside upstream `modelcontextprotocol/java-sdk` does **not** count as this project passing conformance. This project must execute applicable MCP `2026-07-28` conformance scenarios against its own Spring Boot `3.5.x` server.
- **No silent BOM hijacking**: Every milestone must attach the resolved `mvn dependency:tree` proving Boot `3.5.16`'s managed container/runtime versions remain intact.

## 2. M0 Acceptance Checklist

### Host A (`poc/host-a-vanilla`)
- [x] Unauthenticated `POST /mcp` rejected with `401` via Spring Security `FilterChain`.
- [x] Untrusted `Origin` header rejected with `403` via `DefaultServerTransportSecurityValidator`.
- [x] `server/discover` returns `200` with `supportedVersions` containing `2026-07-28`.
- [x] `tools/call` (JSON) returns `200` and propagates authenticated `Principal` from `SecurityContextHolder`.
- [x] `tools/call` (SSE progress) returns `200` with `text/event-stream`, progress frames, and final result frame on Tomcat `10.1.55`.
- [x] Domain/business failure returns HTTP `200` with MCP `isError=true`; unknown tool returns JSON-RPC protocol error (`-32602`).
- [x] Client disconnect mid-SSE does not hang the server; subsequent requests succeed.
- [ ] Explicit graceful shutdown test with an in-flight request during container stop (planned for M0 Day 3).

### Host B (`poc/host-b-spring-ai-11`) — Pending
- [ ] Existing Spring AI `1.1.x` `@Tool` / `ToolCallback` exposed via MCP `2026-07-28` without modifying business method code.
- [ ] Parameter JSON Schema and return semantics preserved.
- [ ] Spring AOP `@Transactional` and `@PreAuthorize` proxies remain active during MCP tool invocation.
- [ ] Exact dependency conflict report for keeping vs replacing `spring-ai-starter-mcp-server-*`.

## 3. Audit & Verification Policy

- Passing unit/integration tests or green CI alone is **not** sufficient to declare end-to-end acceptance.
- All audit findings from `dot-audit/DOT-REVIEW.md` must be tracked in `docs/REVIEW_TRACKER.md` and independently verified by Dot before marking `VERIFIED`.
