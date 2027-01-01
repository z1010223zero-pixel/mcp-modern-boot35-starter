# Migrating an enterprise MCP endpoint to Boot 3.5

This guide targets Java 17+, Spring Boot 3.5.16, Jackson 2 and the stateless MCP
`2026-07-28` protocol. The tested Spring AI bridge uses 1.1.8. Run repository
commands from the checkout root. Apply POM and configuration examples to the host.

## 1. Inventory the old endpoint and prepare a parallel deployment

Record each tool name, input schema, allowed roles, transaction boundaries and
client protocol version. Save a passing read, a denied write and a streaming
request as acceptance cases. Use synthetic inputs. Keep the old endpoint serving
legacy clients while testing the new deployment on a separate route.

Run `mvn -B dependency:tree -Dscope=runtime` in the host. Choose the applicable path.

* **Spring AI 1.1.x** — Remove `spring-ai-starter-mcp-server-webmvc`, other legacy
  MCP server starters and their auto-configuration, including transitive imports.
  Keep the model layer and service beans. The Path B2 combination expects
  `io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper`. SDK 2.2.1 uses
  the `jackson2` package. Leave Boot's Jackson versions intact.
* **Raw MCP SDK** — Remove the manual server, transport servlet registration and
  duplicate SDK pins. Register each modern `McpSyncTool` as a Spring bean. Port
  legacy callbacks to `McpSyncTool.of(definition, handler)` with a
  `McpSyncResponse.result(...)` or streaming response. Move custom principal
  binding, origin checks and state settings into the host configuration before
  removing the old wiring. Check for duplicate tool names across both paths.

For a diagnostic reproduction only, the second command below **should fail**
with the missing mapper above. Keep that profile out of the host and normal CI.
See [Path B2 troubleshooting](TROUBLESHOOTING.md).

```sh
mvn -f poc/host-b-spring-ai-11/pom.xml -B test
mvn -f poc/host-b-spring-ai-11/pom.xml -B -Plegacy-mcp-coexistence test
```

## 2. Replace dependencies and verify the resolved versions

Keep the Boot 3.5.16 parent or its dependency management. Add this dependency
to the application.

```xml
<dependency>
  <groupId>io.github.z1010223zero-pixel</groupId>
  <artifactId>mcp-modern-boot35-starter</artifactId>
  <version>0.1.0</version>
</dependency>
```

For Spring AI tools, import `org.springframework.ai:spring-ai-bom:1.1.8` as
`type=pom`, `scope=import` in `dependencyManagement` and add
`org.springframework.ai:spring-ai-model` without a version. For Spring Security
add `org.springframework.boot:spring-boot-starter-security` under Boot management.
Both integrations are optional dependencies of the starter.

```sh
python scripts/verify_bom_versions.py --self-test
module=starter/mcp-modern-boot35-starter
mvn -f "$module/pom.xml" -B dependency:tree -DoutputFile=target/ci-dep-tree.txt
python scripts/verify_bom_versions.py "$module/target/ci-dep-tree.txt"
```

Repeat the last two commands with `module` set to the host module path. Expect
`SELF_TEST_OK` and `BOM_VERIFY_OK`. Inspect the tree separately for
`io.modelcontextprotocol.sdk:mcp-core:2.2.1` and
`io.modelcontextprotocol.sdk:mcp-json-jackson2:2.2.1`. Resolve conflicts at
the importing dependency. The verifier checks five Boot-managed artifacts.

## 3. Secure the route and expose selected tools

Start with the following host settings. Replace the example host and browser
origin with the values actually seen by Tomcat. Mount a private properties file
as described in step 5 before startup.

```properties
spring.config.import=file:/run/mcp/state.properties
mcp.modern.server.enabled=true
mcp.modern.server.endpoint=/mcp
mcp.modern.server.allowed-hosts[0]=tools.example.com
mcp.modern.server.allowed-origins[0]=https://console.example.com
mcp.modern.server.state.allow-ephemeral-key=false
mcp.modern.server.state.ttl=5m
mcp.modern.server.spring-ai.bridge-enabled=true
mcp.modern.server.observation.enabled=true
```

For native tools alone leave `bridge-enabled=false` (the default). With the
bridge enabled, explicitly supply a provider for the existing Spring-managed
service. Pass the injected proxy so transaction and method security advice runs.

```java
@Bean
ToolCallbackProvider orderTools(OrderService orders) {
    return MethodToolCallbackProvider.builder().toolObjects(orders).build();
}
```

Use `org.springframework.ai.tool.ToolCallbackProvider` and
`org.springframework.ai.tool.method.MethodToolCallbackProvider`. Review every
provider bean because the bridge exposes tools from all of them.

Require authentication for `POST /mcp` in the host's `SecurityFilterChain`.
Enable `@EnableMethodSecurity` and put `@PreAuthorize` on public service methods
called through the proxy by native handlers or annotated with Spring AI `@Tool`.
Preserve a stable, tenant-qualified principal across replicas. For native tools
map denials using `McpToolErrorMapper` into `isError=true` results. The bridge
does this automatically. Verify a denied user receives `ACCESS_DENIED` with no
write, even when HTTP status is 200. Check the authorized write separately.

With an `ObservationRegistry` and a meter handler, compare
`mcp.modern.server.request` with `mcp.modern.server.tool`. A successful HTTP
exchange can have `mcp.tool.outcome=tool_error`. Uncaught sync exceptions use
`exception` and a sanitized `tool_execution_exception` marker. Keep arguments,
credentials and exception messages out of meter tags. See the
[order service demo](../examples/order-service-migration-demo/) for host wiring.

**Actuator in the unreleased checkout.** The published 0.1.0 JAR above predates
`McpModernHealthIndicator`. With the checkout installed locally and
`spring-boot-starter-actuator` in the host, verify the `mcpModern` component of
`/actuator/health` with authorized detail access. The order demo requires
authentication and hides details by default. Set
`management.health.mcpModern.enabled=false` to disable only this contributor.
See [health diagnostics](TROUBLESHOOTING.md#mcp-health-is-missing-or-out-of-service).

## 4. Size streaming work and drain Tomcat

The guard is opt-in. For bounded work return
`guard.execute(ctx.transportContext(), () -> service.export())` with a callback
returning a tool outcome. For progress frames use the transport context around
`guard.runBounded(...)` inside the streaming body, as in the
[HTTP isolation test](../starter/mcp-modern-boot35-starter/src/test/java/io/github/mcpmodern/boot35/McpModernSecurityAndMetricsRealHttpTest.java).

```properties
mcp.modern.server.streaming.max-concurrency=8
mcp.modern.server.streaming.max-queue-capacity=0
mcp.modern.server.streaming.default-timeout=30s
mcp.modern.server.streaming.shutdown-grace-period=5s
server.shutdown=graceful
spring.lifecycle.timeout-per-shutdown-phase=45s
```

For example, a pool of 12 connections with four reserved for REST leaves eight
workers per replica if each holds one connection. Account for surge replicas
against the database limit. A zero queue rejects excess work with
`STREAM_OVERLOADED`. A positive queue consumes part of the same deadline.
Honor interruption and close resources in `finally`.

Remove a replica from routing, initiate graceful shutdown and verify that new
direct connections are refused or return 503 while an existing stream delivers
its final result and EOF. Allow the supervisor time for routing changes and
all shutdown phases. Check proxy idle timeouts against the longest progress gap.
See [SSE drain diagnostics](TROUBLESHOOTING.md).

## 5. Rotate HMAC keys without losing continuations

Use distinct random OLD and NEW secrets of at least 32 UTF-8 bytes each.
HMAC protects integrity only. Keep secrets and sensitive data out of
`requestState`. Synchronize replica clocks and TTLs.

The following Kubernetes example assumes a Deployment named `orders` in the
selected namespace, readiness probes, rolling updates with zero unavailable
replicas and spare surge capacity. Mount its Secret volume `mcp-state` read-only
at `/run/mcp`. Provision four immutable, versioned Secrets through your secret
manager. Each contains a file named `state.properties` with the keys below.
Substitute real values privately. Omit the verification property entirely
where indicated and remove any other overrides for these two properties.

| Secret name | `mcp.modern.server.state.hmac-secret` | `mcp.modern.server.state.verification-hmac-secrets[0]` |
| --- | --- | --- |
| mcp-old | OLD | omit |
| mcp-stage | OLD | NEW |
| mcp-switch | NEW | OLD |
| mcp-new | NEW | omit |

Start on `mcp-old`. The shell helper changes only the referenced Secret name
in the pod template. Run each phase separately and stop on any rollout or
continuation failure.

```sh
roll() {
  kubectl patch deployment orders --type=strategic -p \
    "{\"spec\":{\"template\":{\"spec\":{\"volumes\":[{\"name\":\"mcp-state\",\"secret\":{\"secretName\":\"$1\"}}]}}}}" &&
  kubectl rollout status deployment/orders --timeout=10m
}
```

1. **Pre-stage** with `roll mcp-stage`. Verify every replica accepts both keys
   before any starts signing with NEW.
2. **Switch** with `roll mcp-switch`. During the rollout, resume a continuation
   from each version on the other with the same principal. Record the last
   possible OLD issuance, including draining pods.
3. **Retire** with `roll mcp-new` only after strictly more than the longest
   issuing TTL (default five minutes) plus clock-skew allowance has elapsed
   since that issuance. Confirm NEW resumes and OLD is rejected.

**Rollback** during phase 1 with `roll mcp-old` if NEW has never signed.
During phase 2 run `roll mcp-stage` and verify NEW continuations still resume.
If phase 3 has started, first run `roll mcp-switch` and wait for every replica
to accept OLD again, then run `roll mcp-stage`. Wait past the full TTL and skew
window from the last NEW issuance before `roll mcp-old`. Investigate HTTP 400
with JSON-RPC `-32602` using the [rotation checklist](TROUBLESHOOTING.md).

## 6. Validate and shift traffic

```sh
mvn -f starter/mcp-modern-boot35-starter/pom.xml -B test
mvn -f starter/mcp-modern-boot35-starter/pom.xml -B -DskipTests install
mvn -f starter/mcp-modern-boot35-consumer-smoke/pom.xml -B test
```

The install step puts the checkout's JAR in the local repository for the
standalone consumer. On the canary, use a modern client to run
`server/discover`, compare `tools/list` with the inventory, then replay the
authorized, denied and streaming `tools/call` cases. Check side effects, SSE
progress tokens, final results and cross-replica continuation before expanding
traffic. If a check fails, stop routing new clients to the canary and drain
its active streams and continuations. Keep legacy clients on their original
endpoint until upgraded.
