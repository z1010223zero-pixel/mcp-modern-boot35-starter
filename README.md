# mcp-modern-boot35-starter

Stateless **MCP `2026-07-28` ("Modern")** compatibility exploration and future Spring Boot Starter for **Spring Boot 3.5.x + Java 17+** enterprise applications.

## Problem Statement

- Official Spring AI `2.1+` supports the stateless **MCP `2026-07-28`** specification (`protocol: MODERN`), but requires **Spring Boot 4.x**.
- In `spring-projects/spring-ai#6954`, Spring maintainers confirmed they do not plan to backport MCP `2026-07-28` support to Spring Boot `3.5.x` / Spring AI `1.1.x`.
- While Spring Boot `3.5.x` OSS support ended on `2026-06-30` (`3.5.16` is the final OSS release), commercial support runs through `2032-06-30` and many production enterprise codebases cannot upgrade to Spring Boot 4.x / Spring Framework 7 / Jackson 3 immediately.

This project investigates and (pending M0 Go/No-Go gates) builds a migration-friendly path so existing Spring Boot `3.5.x` / Java `17+` services can adopt stateless MCP `2026-07-28` without forcing a host framework upgrade.

## Current Project Status (Honest Progress)

| Milestone | Scope | Status |
| :--- | :--- | :--- |
| **M0 Day 1 (`poc/host-a-vanilla`)** | Vanilla Spring Boot `3.5.16` + Java 17 + `mcp-core:2.2.1` + `mcp-json-jackson2:2.2.1` (no Boot BOM overrides) | **Implemented & verified in isolated sandbox (6/6 real HTTP tests passed)** |
| **M0 Day 2 (`poc/host-b-spring-ai-11`)** | Spring Boot `3.5.16` + Spring AI `1.1.x` (`@Tool`/`ToolCallback`, `@Transactional`, `@PreAuthorize`) bridge & conflict verification | **Not started** |
| **M0 Day 3** | Security boundary verification (shared HMAC key/TTL/binding, execution-time authz) & Go/No-Go decision | **Not started** |
| **M1 (Starter)** | AutoConfiguration, explicit tool exposure, Spring AI 1.1 bridge | **Blocked on M0 Go gate** |
| **M2 (Conformance & Release)** | Official MCP `2026-07-28` Conformance Suite & Maven Central | **Not started** |

> Note: This repository currently contains **only** the M0 Day 1 PoC (`poc/host-a-vanilla`) and design/governance docs. No Starter artifact has been built or published yet.

## Verified Dependency Matrix (`poc/host-a-vanilla`)

Without overriding Spring Boot `3.5.16`'s parent BOM:

- **JDK**: `17` (`OpenJDK 17.0.21.1` in isolated test environment)
- **Spring Boot**: `3.5.16`
- **Tomcat / Servlet**: `tomcat-embed-core:10.1.55` (Jakarta Servlet 6.0; `mcp-core:2.2.1` compiles against `provided` Servlet 6.1)
- **Spring Framework / WebMVC**: `6.2.19`
- **Spring Security**: `6.5.11`
- **Project Reactor**: `reactor-core:3.7.19` (`reactor-bom:2024.0.18`; `mcp-core:2.2.1` declares `3.9.0`)
- **Jackson 2**: `jackson-databind:2.21.4`, `jackson-annotations:2.21`
- **JSpecify**: `1.0.0` (`mcp-core:2.2.1` declares `1.0.1`)
- **MCP Java SDK**: `io.modelcontextprotocol.sdk:mcp-core:2.2.1` + `io.modelcontextprotocol.sdk:mcp-json-jackson2:2.2.1`
- **JSON Schema Validator**: `com.networknt:json-schema-validator:2.0.8`

Full resolved dependency tree: `poc/host-a-vanilla/dependency-tree.txt`.

## Reproducible Verification (`poc/host-a-vanilla`)

Run inside an isolated environment with JDK 17 and Maven 3.8+:

```bash
cd poc/host-a-vanilla
mvn -B test
```

Latest isolated sandbox result: `Tests run: 6, Failures: 0, Errors: 0, Skipped: 0` (JDK `HttpClient` against embedded Tomcat `10.1.55`, no `MockMvc`).

Known caveats observed during M0 Day 1 testing:
1. **Sync streaming cancellation**: When an HTTP client disconnects mid-SSE stream, the server remains healthy for subsequent requests, but the synchronous handler thread is not interrupted automatically and logs `DefaultAsyncNotifier: Failed to emit notification ... FAIL_CANCELLED`. Any future Starter must add timeout/cancellation guards for sync streaming tools.
2. **Default `HmacRequestStateCodec` key**: Without an explicit shared key, the SDK generates a random per-process key (unsafe for multi-replica MRTR).

## Docs & Governance

- [Architecture & Technical Choices](docs/ARCHITECTURE.md)
- [Roadmap](docs/ROADMAP.md)
- [Acceptance Criteria](docs/ACCEPTANCE_CRITERIA.md)
- [Review Tracker](docs/REVIEW_TRACKER.md)
