# Architecture & Technical Choices

## 1. Scope & Positioning

This project targets a specific, time-bounded migration need: enabling existing **Spring Boot 3.5.x / Java 17+** enterprise applications to expose **MCP `2026-07-28` ("Modern")** stateless endpoints without a forced upgrade to Spring Boot 4.x / Spring Framework 7 / Jackson 3.

It is **not** intended to replace Spring AI 2.x on greenfield Spring Boot 4.x applications.

## 2. Key Architectural Decisions

### 2.1 SDK Dependency Isolation (Jackson 2 vs Jackson 3)
- `io.modelcontextprotocol.sdk:mcp` bundles `mcp-json-jackson3`, which conflicts with Spring Boot 3.5.x's Jackson 2 baseline.
- We depend directly on `io.modelcontextprotocol.sdk:mcp-core:2.2.1` + `io.modelcontextprotocol.sdk:mcp-json-jackson2:2.2.1`, reusing Spring Boot's managed Jackson 2 `ObjectMapper` via `JacksonMcpJsonMapper`.
- **Host BOM integrity rule**: The Starter must **not** force-override the host's Tomcat/Servlet, Reactor, or Jackson BOMs. If a future SDK version breaks binary compatibility with Boot 3.5.16's managed versions (`tomcat-embed-core:10.1.55`, `reactor-core:3.7.19`, `jackson-databind:2.21.4`), we stop rather than hijack host dependencies.

### 2.2 Transport Mounting (`HttpServletMcpTransport` via `ServletRegistrationBean`)
- **Chosen for M0/M1**: Mount `mcp-core`'s official `HttpServletMcpTransport` using Spring Boot's `ServletRegistrationBean` with `asyncSupported = true`.
  - Pros: Reuses the official SDK's protocol-compliant Servlet transport; executes inside Spring Security's `FilterChain` and Micrometer's Servlet observation filter; minimal glue code.
  - Trade-off: Bypasses Spring MVC `HandlerInterceptor`s (acceptable because security/auth/observability belong in Servlet Filters and MCP handler wrappers).
- **Deferred**: Rewriting a custom `RouterFunction<ServerResponse>` transport for Spring Framework 6.2.

### 2.3 Spring AI 1.1.x Coexistence Reality (Host B)
- Spring AI `1.1.x` legacy MCP starters transitively depend on `io.modelcontextprotocol.sdk:mcp-core:0.18.x`, which shares the exact same Maven GAV as `2.2.1`.
- Therefore, M0 Day 2 explicitly separates:
  - **Path B1 (Primary)**: Keep Spring AI `1.1.x` `@Tool` / `ToolCallback` / `@Transactional` / `@PreAuthorize` beans, exclude `spring-ai-starter-mcp-server-*`, and bridge them to `McpSyncTool` on `mcp-core:2.2.1`.
  - **Path B2 (Exploratory)**: Document the exact conflict behavior when legacy Spring AI 1.1 MCP starters remain on the classpath, and check whether single-artifact `2.2.1` (which includes both legacy and modern packages) is viable or out of scope.

## 3. Security Boundaries (Non-Negotiable)

1. **HMAC Signing != Encryption (`requestState` for MRTR)**
   - `HmacRequestStateCodec` provides **integrity and authenticity** (tamper detection), **not** confidentiality. Secrets or sensitive PII must never be placed in `requestState`.
   - Production multi-replica deployments must configure a shared secret with rotation support, strict TTL expiration, and binding to authenticated principal + tenant + operation.
   - HMAC alone does not prevent same-user replay; initial versions restrict MRTR tools to read-only or business-idempotent operations unless an external deduplication store is configured.

2. **Tenant Identity & Authorization vs Header Forwarding**
   - Client-supplied headers (such as `X-Tenant-Id`) are untrusted input. A header forwarding allowlist only controls extraction—it never establishes trust.
   - Tenant identity must be derived from the authenticated `Principal` (e.g., JWT claims / Spring Security `Authentication`) or a verified server-side mapping.
   - Authorization must be enforced **at execution time** (`tools/call`, resource read), not only by hiding entries in `tools/list`.

3. **Origin Validation != Authentication**
   - `DefaultServerTransportSecurityValidator` (`Origin` / `Host` allowlists) mitigates DNS Rebinding and cross-origin browser abuse. It does **not** replace authentication (Spring Security OAuth2 Resource Server / JWT / mTLS).

4. **Explicit Tool Exposure**
   - Future Starter auto-configuration must require explicit opt-in annotations or explicit bridge configuration; never blindly scan and expose arbitrary Spring beans or controller methods.

5. **Configuration Namespace**
   - All future Starter properties use the single consistent prefix `mcp.modern.server.*` to avoid collisions with `spring.ai.*`.
