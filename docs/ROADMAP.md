# Roadmap

This project follows a strict gate-driven progression. Do **not** expand into multi-module Starter development until M0 passes all Go/No-Go criteria and independent review.

## M0: Compatibility & Migration Feasibility PoC (Current Phase)

- [x] **M0 Day 1 — `poc/host-a-vanilla`**
  - Vanilla Spring Boot `3.5.16` + Java 17 + `mcp-core:2.2.1` + `mcp-json-jackson2:2.2.1` (zero Boot BOM overrides).
  - Real HTTP verification (JDK `HttpClient` against embedded Tomcat `10.1.55`) covering auth, Origin validation, `server/discover`, JSON `tools/call`, strict JSON integral `id`/`code` assertions + negative type-mismatch checks (`DOT-001`), gate-latched incremental SSE progress streaming (`DOT-002`), and bounded active-before-disconnect + bounded task cleanup (`DOT-003`).
- [x] **M0 Day 2 — `poc/host-b-spring-ai-11`**
  - Spring Boot `3.5.16` + Spring AI `1.1.8` host with untouched `@Tool` / `@ToolParam`, `MethodToolCallbackProvider`, `@Transactional`, and `@PreAuthorize`.
  - Verified Path B1 (structural JSON Schema fidelity against `ToolCallback` baseline (`DOT-004`), fail-fast duplicate tool detection across providers (`DOT-005`), AOP security/tx preservation; 5/5 tests passing) and documented Path B2 root-cause incompatibility (`NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper`).
- [x] **M0 Day 3 — Security Boundaries & Graceful Shutdown (`HostADay3VerificationTest`)**
  - Verified explicit shared-key `HmacRequestStateCodec` cross-instance resume, wrong-key/tamper/principal/tenant/TTL rejection (`open(...) == null`), and non-confidentiality (plaintext Base64URL payload).
  - Verified real embedded Tomcat `10.1.55` graceful shutdown (`server.shutdown=graceful`) while an SSE stream is actively in-flight, confirming `step-2` + final JSON-RPC result delivery before clean context exit.
- [ ] **M0 Go / No-Go Gate (Awaiting Dot Independent Review)**
  - Hold M1 Starter expansion until Dot independently reviews M0 evidence and updates `dot-audit/DOT-REVIEW.md`.

### M0 Go / No-Go Gate Criteria
- **Go**: Both Host A and Host B (Path B1) pass without overriding Boot 3.5.16's core BOM (`tomcat-embed-core`, `reactor-core`, `jackson-databind`), without breaking existing `@Tool` schema, AOP transactions, or security checks, and Day 3 security + graceful-shutdown checks pass independent review.
- **No-Go**: If compatibility requires upgrading the host to Tomcat 11 / Servlet 6.1 or overriding large portions of Boot 3.5's BOM, stop Starter development and pivot to a standalone sidecar/gateway or Boot 3.5 → 4.x migration reference.

## M1: Minimal Production-Grade Starter (Pending M0 Go)

- Auto-configuration under `mcp.modern.server.*`
- Explicit opt-in tool registration + Spring AI `1.1.x` `@Tool` bridge (fail-fast duplicate detection)
- Secure defaults (Origin validation, fail-fast shared HMAC secret in non-dev, execution-time authz hooks, sync streaming timeout/cancellation guard)
- Optional Micrometer `Observation` & graceful shutdown integration

## M2: Conformance & Release Readiness (Pending M1)

- End-to-end migration demo on a realistic Spring Boot 3.5 application
- Official MCP `2026-07-28` server Conformance Test Suite verification against the Starter
- Release checklist (no automatic publishing without explicit human approval)
