# Roadmap

This project follows a strict gate-driven progression. Do **not** expand into multi-module Starter development until M0 passes all Go/No-Go criteria.

## M0: Compatibility & Migration Feasibility PoC (Current Phase)

- [x] **M0 Day 1 — `poc/host-a-vanilla`**
  - Vanilla Spring Boot `3.5.16` + Java 17 + `mcp-core:2.2.1` + `mcp-json-jackson2:2.2.1` (zero Boot BOM overrides).
  - Real HTTP verification (JDK `HttpClient` against embedded Tomcat `10.1.55`) covering auth, Origin validation, `server/discover`, JSON `tools/call`, gate-latched incremental SSE progress streaming (`DOT-002`), strict JSON-RPC envelope & `-32602` error separation (`DOT-001`), and client disconnect + bounded task cleanup (`DOT-003`).
- [x] **M0 Day 2 — `poc/host-b-spring-ai-11`**
  - Spring Boot `3.5.16` + Spring AI `1.1.8` host with untouched `@Tool` / `@ToolParam`, `MethodToolCallbackProvider`, `@Transactional`, and `@PreAuthorize`.
  - Verified Path B1 (replace legacy MCP starter, bridge `ToolCallback` without altering business semantics or AOP proxies, 4/4 real HTTP tests passing) and documented Path B2 root-cause incompatibility (`NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper`).
- [ ] **M0 Day 3 — Security & Go/No-Go Gate**
  - Verify explicit shared `HmacRequestStateCodec` config (cross-instance resume, TTL expiration, principal/tenant binding, negative tampered/mismatched tests) and graceful shutdown under an active in-flight SSE request.
  - Record final M0 Go/No-Go decision.

### M0 Go / No-Go Gate
- **Go**: Both Host A and Host B (Path B1) pass without overriding Boot 3.5.16's core BOM (`tomcat-embed-core`, `reactor-core`, `jackson-databind`), without breaking existing `@Tool` schema, AOP transactions, or security checks, and Day 3 security + graceful-shutdown checks pass.
- **No-Go**: If compatibility requires upgrading the host to Tomcat 11 / Servlet 6.1 or overriding large portions of Boot 3.5's BOM, stop Starter development and pivot to a standalone sidecar/gateway or Boot 3.5 → 4.x migration reference.

## M1: Minimal Production-Grade Starter (Pending M0 Go)

- Auto-configuration under `mcp.modern.server.*`
- Explicit opt-in tool registration + Spring AI `1.1.x` `@Tool` bridge
- Secure defaults (Origin validation, fail-fast shared HMAC secret in non-dev, execution-time authz hooks, sync streaming timeout/cancellation guard)
- Optional Micrometer `Observation` & graceful shutdown integration

## M2: Conformance & Release Readiness (Pending M1)

- End-to-end migration demo on a realistic Spring Boot 3.5 application
- Official MCP `2026-07-28` server Conformance Test Suite verification against the Starter
- Release checklist (no automatic publishing without explicit human approval)
