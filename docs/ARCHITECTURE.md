# Architecture & Technical Choices

## 1. Scope & Positioning

This project targets a specific, time-bounded migration need: enabling existing **Spring Boot 3.5.x / Java 17+** enterprise applications to expose **MCP `2026-07-28` ("Modern")** stateless endpoints without a forced upgrade to Spring Boot 4.x / Spring Framework 7 / Jackson 3.

It is **not** intended to replace Spring AI 2.x on greenfield Spring Boot 4.x applications.

## 2. Key Architectural Decisions

### 2.1 SDK Dependency Isolation (Jackson 2 vs Jackson 3)
- `io.modelcontextprotocol.sdk:mcp` bundles `mcp-json-jackson3`, which conflicts with Spring Boot 3.5.x's Jackson 2 baseline.
- We depend directly on `io.modelcontextprotocol.sdk:mcp-core:2.2.1` + `io.modelcontextprotocol.sdk:mcp-json-jackson2:2.2.1`, reusing Spring Boot's managed Jackson 2 `ObjectMapper` via `io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper`.
- **Host BOM integrity rule**: The Starter must **not** force-override the host's Tomcat/Servlet, Reactor, or Jackson BOMs. If a future SDK version breaks binary compatibility with Boot 3.5.16's managed versions (`tomcat-embed-core:10.1.55`, `reactor-core:3.7.19`, `jackson-databind:2.21.4`), we stop rather than hijack host dependencies.

### 2.2 Transport Mounting (`HttpServletMcpTransport` via `ServletRegistrationBean`)
- **Chosen for M0/M1**: Mount `mcp-core`'s official `HttpServletMcpTransport` using Spring Boot's `ServletRegistrationBean` with `asyncSupported = true`.
  - Pros: Reuses the official SDK's protocol-compliant Servlet transport; executes inside Spring Security's `FilterChain` and Micrometer's Servlet observation filter; minimal glue code.
  - Trade-off: Bypasses Spring MVC `HandlerInterceptor`s (acceptable because security/auth/observability belong in Servlet Filters and MCP handler wrappers).
- **Deferred**: Rewriting a custom `RouterFunction<ServerResponse>` transport for Spring Framework 6.2.

### 2.3 Spring AI 1.1.x Coexistence Reality (Host B — Verified)
- **Path B1 (Supported & Verified in `poc/host-b-spring-ai-11`)**:
  - Retain `org.springframework.ai:spring-ai-model:1.1.8` and all existing `@Tool` / `@ToolParam` / `ToolCallbackProvider` / `@Transactional` / `@PreAuthorize` Spring beans untouched.
  - Exclude `spring-ai-starter-mcp-server-*` (which pulls legacy MCP SDK `0.18.x`).
  - Bridge `ToolCallback` instances to `McpSyncTool` on `mcp-core:2.2.1`, capturing the authenticated `SecurityContext` in `HttpServletMcpTransport.contextExtractor` and restoring it around `callback.call(argsJson)` in a `try/finally` block so Spring Security AOP proxies (`@PreAuthorize`) and `@Transactional` work identically on worker threads.
- **Path B2 (Verified Incompatible — Out of Scope for Coexistence)**:
  - Adding `org.springframework.ai:spring-ai-starter-mcp-server-webmvc:1.1.8` alongside `mcp-core:2.2.1` + `mcp-json-jackson2:2.2.1` fails Spring context initialization with:
    `java.lang.NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper`
    at `McpServerSseWebMvcAutoConfiguration.webMvcSseServerTransportProvider(McpServerSseWebMvcAutoConfiguration.java:81)`.
  - Root cause: Spring AI `1.1.8`'s legacy MCP auto-configuration was compiled against MCP SDK `0.18.x` (`io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper`), whereas Maven dependency mediation resolves `mcp-json-jackson2` to `2.2.1`, where the class moved to `io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper`.
  - Conclusion: Running Spring AI 1.1's legacy MCP auto-configuration and MCP SDK 2.2.1 in the same JVM classpath is unsupported; migration replaces the legacy MCP server starter with Path B1.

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
