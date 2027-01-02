# Production checklist

Run these checks through the production proxy configuration in staging. Repeat
the rotation and drain tests with at least two replicas.

## Protect the endpoint

- [ ] In the host `SecurityFilterChain`, require authentication for `POST /mcp`
  (or the configured endpoint). Test an unauthenticated request for 401.
  Enforce tool permissions on the service proxy. Verify a denied write returns
  `ACCESS_DENIED` with no side effects, even on HTTP 200. Review every
  `ToolCallbackProvider` before enabling the Spring AI bridge.
- [ ] Set `mcp.modern.server.allowed-hosts` and `mcp.modern.server.allowed-origins`
  to the hosts and browser origins Tomcat should see, including relevant ports.
  With valid credentials, verify an allowed request succeeds, an untrusted
  Origin returns 403 and an untrusted Host returns 421 at the starter.
- [ ] On the unreleased checkout, repeat a successful authenticated request
  with one change at a time. Verify HTTP `400` for malformed UTF-8, an empty body
  or malformed `Accept`, and `415` for missing or duplicate `Content-Type`,
  `text/plain` or `application/json; charset=ISO-8859-1`. Verify non-POST methods
  reaching the MCP filter return `405` with `Allow: POST`. Confirm no tool ran.
  See [HTTP diagnostics](TROUBLESHOOTING.md#http-errors-at-mcp).
- [ ] With observations enabled, restart async processing after redispatch.
  Verify `onStartAsync` attaches the listener to the new cycle and final
  `onComplete` closes the HTTP observation exactly once. Repeat with timeout
  and error outcomes and check for unfinished stream observations.
- [ ] If using Actuator, restrict `/actuator/health` to trusted probes and
  operators in the host filter chain. Set `management.endpoints.web.exposure.include=health`.
  Set both `management.endpoint.health.show-components` and
  `management.endpoint.health.show-details` to `when-authorized` with
  `management.endpoint.health.roles=OPS`. Verify probes see status only and
  operators see `mcpModern`. Check [Boot's exposure rules](https://docs.spring.io/spring-boot/3.5/reference/actuator/endpoints.html).

## Rotate request state keys

- [ ] Generate each key from at least 32 cryptographically random bytes,
  Base64-encode once and mount the same text from a secret manager on every
  replica. Set `mcp.modern.server.state.allow-ephemeral-key=false`. Align clocks,
  TTL and tenant-qualified principal identities. Keep secrets out of
  `requestState` because the signed payload remains readable.
- [ ] With controlled test clocks, verify `TimeBoundHmacCodec` accepts otherwise
  valid state at `exp == now + ttl` and rejects future-dated state with
  `exp > now + ttl` (HTTP `400`, JSON-RPC `-32602`, no resume callback).
  Test both primary and rotation keys using the verifier's clock and TTL.
- [ ] Complete each phase on **all replicas** before advancing. Under
  `mcp.modern.server.state`, use the following [rolling configuration](MIGRATION_GUIDE.md#5-rotate-hmac-keys-without-losing-continuations).

| Phase | `hmac-secret` | `verification-hmac-secrets[0]` | Check |
| --- | --- | --- | --- |
| 1. Stage | OLD | NEW | Every replica accepts NEW before any signs with it. |
| 2. Switch | NEW | OLD | Resume across mixed replicas in both directions. |
| 3. Retire | NEW | Omit | Wait longer than `ttl` after the last OLD issuance before removing OLD. Verify NEW still works and OLD fails. |

## Bound work and drain Tomcat

- [ ] Opt long-running handlers into `McpSyncStreamingGuard`. Under
  `mcp.modern.server.streaming`, cap `max-concurrency` at downstream capacity
  per replica after reserving headroom for REST and rollout surge. Start with
  `max-queue-capacity=0` and verify `STREAM_OVERLOADED` under saturation.
  Queueing consumes `default-timeout`. Test interruption and resource release
  within `shutdown-grace-period`. Client disconnects alone do not cancel work.
- [ ] Set `server.shutdown=graceful` and budget
  `spring.lifecycle.timeout-per-shutdown-phase` above the longest expected
  stream (e.g. 45s for 30s work). Allow the supervisor time for routing changes
  and all shutdown phases. Keep proxy idle timeouts above the longest progress gap.
  Remove a replica from routing, stop it and verify new direct connections fail
  or return 503 while an existing SSE client receives its final result and EOF.
  See [drain diagnostics](TROUBLESHOOTING.md#tomcat-stops-accepting-requests-while-an-sse-stream-is-active).
