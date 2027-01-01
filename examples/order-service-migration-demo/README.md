# Order Service Migration Demo (Spring Boot 3.5.16 + Spring AI 1.1.8 → Stateless MCP `2026-07-28`)

This standalone synthetic demo demonstrates a post-migration Spring Boot `3.5.16` service using `mcp-modern-boot35-starter` to expose stateless **MCP `2026-07-28` ("Modern")** alongside existing Spring AI `1.1.8` `@Tool` beans and REST endpoints **without upgrading to Spring Boot 4.x and without overriding any Spring Boot `3.5.16` parent BOM core versions**.

> Scope note: This module exercises the post-migration application and shows the `pom.xml` diff below; it does not execute a pre-migration legacy binary side-by-side.

## What Stays Untouched
- `OrderService`: existing Spring AI `1.1.8` `@Tool` / `@ToolParam`, `@PreAuthorize`, and `@Transactional` JDBC logic.
- `OrderRestController`: existing Spring WebMVC REST endpoints (`/api/orders`, `/api/orders/{orderId}`).
- Spring Boot `3.5.16` parent BOM (`tomcat-embed-core:10.1.55`, `spring-webmvc:6.2.19`, `reactor-core:3.7.19`, `jackson-databind:2.21.4`, `spring-security:6.5.11`).

## Safe Local-Demo Defaults & Production Hardening (`OrderDemoStartupGuard`)
- **Loopback-only listener by default**: `server.address: 127.0.0.1` restricts the embedded Tomcat socket to the local loopback interface. MCP protocol `Host`/`Origin` checks are **not** a substitute for network listener isolation.
- **No static HMAC secret committed**: `mcp.modern.server.state.allow-ephemeral-key: true` is used only for single-node local demo runs (`mcp.modern.server.state.hmac-secret` is empty by default and reads `${MCP_MODERN_HMAC_SECRET:}`).
- **Fail-fast startup guard**: `OrderDemoStartupGuard` refuses to start (`IllegalStateException`) if `server.address` is unset/wildcard (`0.0.0.0`) or non-loopback while `demo.security.allow-in-memory-users=true` or `mcp.modern.server.state.allow-ephemeral-key=true`.
- **Production deployments**: Disable `demo.security.allow-in-memory-users=false`, wire real production authentication (e.g., OAuth2 Resource Server / IdP), inject a `>= 32`-byte `MCP_MODERN_HMAC_SECRET` from a secret manager, and set `MCP_MODERN_ALLOW_EPHEMERAL_KEY=false`.

## Before / After Migration Diff (`pom.xml`)

Remove the incompatible legacy MCP server starter (Path B2 causes `NoClassDefFoundError: JacksonMcpJsonMapper` if kept alongside `mcp-core:2.2.1`) and add `mcp-modern-boot35-starter` while keeping `spring-ai-model:1.1.8`:

```xml
<!-- REMOVE:
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-mcp-server-webmvc</artifactId>
    <version>1.1.8</version>
</dependency>
-->

<!-- ADD: -->
<dependency>
    <groupId>io.github.z1010223zero-pixel</groupId>
    <artifactId>mcp-modern-boot35-starter</artifactId>
    <version>0.1.0</version>
</dependency>
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-model</artifactId>
    <version>1.1.8</version>
</dependency>
```

## Key Configuration (`src/main/resources/application.yml`)
- `server.address: 127.0.0.1` — loopback-only local listener.
- The demo adds the optional, Boot-managed `spring-boot-starter-actuator` and exposes only `health` over HTTP. `OrderSecurityConfig` requires authentication for `/actuator/health`, `/api/**` and `/mcp`. Health details are hidden by default.
- `mcp.modern.server.spring-ai.bridge-enabled: true` — opts into bridging existing `ToolCallbackProvider` / `@Tool` beans.
- `mcp.modern.server.state.hmac-secret` / `allow-ephemeral-key` — ephemeral key for local loopback demo; inject `MCP_MODERN_HMAC_SECRET` (`>= 32` bytes) and `MCP_MODERN_ALLOW_EPHEMERAL_KEY=false` for multi-node or external deployments.
- `mcp.modern.server.allowed-origins` / `allowed-hosts` — explicit host/origin allowlists.
- `mcp.modern.server.observation.enabled: true` — activates low-cardinality Micrometer `Observation` tracking whenever an `ObservationRegistry` bean is present.
- `OrderMcpConfig` also demonstrates extending `DefaultMcpToolErrorMapper` with an allowlisted domain exception (`OrderValidationException`) and adding a native Modern guarded async tool (`audit_order_summary`) via `McpSyncStreamingGuard` plus a native SSE progress streaming tool (`stream_order_export`).

## Reproducible Verification

First install the Starter JAR locally, then run the demo's real-HTTP + official `McpClient.sync` test suite and strict BOM check:

```bash
mvn -f starter/mcp-modern-boot35-starter/pom.xml -B install
mvn -f examples/order-service-migration-demo/pom.xml -B test
mvn -f examples/order-service-migration-demo/pom.xml -B dependency:tree -DoutputFile=target/demo-dep-tree.txt
python3 scripts/verify_bom_versions.py examples/order-service-migration-demo/target/demo-dep-tree.txt
```

## Verify the running demo with curl

After installing the starter, run this from the repository root. The override shows component details for this loopback run only. Omit it to get just `{"status":"UP"}`.

```bash
mvn -f examples/order-service-migration-demo/pom.xml spring-boot:run \
  -Dspring-boot.run.arguments=--management.endpoint.health.show-details=always
```

In a second Bash terminal, run the following commands in order. Use these synthetic credentials only on loopback.

```bash
base=http://127.0.0.1:8080
auth=operator:operator-demo-pass

# Expect HTTP 200 and components.mcpModern.status = UP.
curl -i -u "$auth" "$base/actuator/health"

mcp() {
  curl -sS -N -u "$auth" "$base/mcp" \
    -H "Origin: $base" -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H 'MCP-Protocol-Version: 2026-07-28' "$@"
}

# Discovery should list 2026-07-28 in supportedVersions.
mcp -H 'Mcp-Method: server/discover' -d '{
  "jsonrpc":"2.0","id":1,"method":"server/discover","params":{
    "_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}
  }}'

# The seeded order belongs to CUST-ACME.
mcp -H 'Mcp-Method: tools/call' -H 'Mcp-Name: lookup_order' -d '{
  "jsonrpc":"2.0","id":2,"method":"tools/call","params":{
    "name":"lookup_order","arguments":{"orderId":"ORD-1001"},
    "_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}
  }}'

# -N disables curl buffering. Expect two progress events and then export_done.
mcp -i -H 'Mcp-Method: tools/call' -H 'Mcp-Name: stream_order_export' -d '{
  "jsonrpc":"2.0","id":3,"method":"tools/call","params":{
    "name":"stream_order_export","arguments":{"batchId":"B-42"},
    "_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{},"progressToken":"export-42"}
  }}'
```

With the default demo keys and tools, `components.mcpModern.details` reports protocol `2026-07-28`, tool count `4` and HMAC mode `EPHEMERAL_DEV`. Supplying a single `MCP_MODERN_HMAC_SECRET` changes the mode to `SINGLE_KEY`.
