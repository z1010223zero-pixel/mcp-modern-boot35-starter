# Release Readiness Checklist (`mcp-modern-boot35-starter`)

> **Current Status: `BLOCKED — NOT READY FOR PUBLIC RELEASE`**
>
> **Strict Policy**: No automated publishing, Maven Central upload, GitHub Release creation, or git tag pushing is permitted. Every release requires all technical/audit gates below to pass **and** explicit human maintainer approval.

---

## 1. Independent Audit & Issue Clearance Gate (`BLOCKED`)

- [x] M0 PoC findings (`DOT-001`..`DOT-007`, Issue `#1`) independently `VERIFIED` / `CLOSED` by Dot.
- [x] M1 Starter findings (`DOT-008`..`DOT-016`, Issues `#2` & `#3`) independently `VERIFIED` / `CLOSED` by Dot.
- [x] M2 internal protocol suite, post-migration demo, & conformance output safety findings (`DOT-017`, `DOT-018`, `DOT-019`) independently `VERIFIED` by Dot (latest audit `origin/dot-audit@53cd0cfa3cfa421daf8dde2e06950391a8d53ae0`).
- [ ] **`DOT-020` (P2)** independently `VERIFIED` by Dot on `origin/dot-audit` (follow-up fix for full 46-check ID/count contract, explicit `SKIPPED`/`INFO` allowlists, and per-scenario runner exit-code binding committed as `21861c97848f33f5fa85c8a3dce8f70fbf9ba62a`, `READY_FOR_REVIEW`).
- [ ] Zero `OPEN` or `REOPENED` items in `docs/REVIEW_TRACKER.md` and zero open GitHub Issues on the exact release-candidate commit SHA.

---

## 2. Full Verification Matrix & Spring Boot `3.5.16` BOM Gate (`PASSING ON SNAPSHOT`)

All checks below must pass cleanly on the exact release-candidate commit SHA (verified on `main@47402198a1ed57f8971633f3e10dcf7215e771d9` via GitHub Actions CI run `52496815196`):

- [x] **Host A (`poc/host-a-vanilla`)**: `mvn -B test` + `scripts/verify_bom_versions.py --self-test` + strict resolved-GAV BOM check (`BOM_VERIFY_OK`).
- [x] **Host B Path B1 (`poc/host-b-spring-ai-11`)**: `mvn -B test` + strict resolved-GAV BOM check (`BOM_VERIFY_OK`).
- [x] **Host B Path B2 negative probe (`poc/host-b-spring-ai-11`)**: `mvn -B -Plegacy-mcp-coexistence test` fails startup as expected with `NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper`.
- [x] **Starter (`starter/mcp-modern-boot35-starter`)**: `mvn -B install` (`34/34` real embedded Tomcat HTTP + `McpClient.sync` tests) + `BOM_VERIFY_OK`.
- [x] **Minimal Packaged-JAR Consumer (`starter/mcp-modern-boot35-consumer-smoke`)**: `mvn -B test` (`5/5` tests including strict `META-INF/spring-configuration-metadata.json` verification from the installed JAR) + zero `spring-security`/`spring-ai` leakage + exact Boot `3.5.16` core versions.
- [x] **Post-Migration Synthetic Demo (`examples/order-service-migration-demo`)**: `mvn -B test` (`5/5` tests including loopback-only defaults & `OrderDemoStartupGuard` negative controls) + `BOM_VERIFY_OK`.
- [x] **External Official Conformance (`conformance/mcp-modern-boot35-conformance-fixture`)**:
  - `python3 conformance/test_conformance_harness.py` (`3/3` safety & receipt verifier positive/negative self-tests).
  - `bash conformance/run-official-conformance.sh` (`@modelcontextprotocol/conformance@0.2.0`, `--spec-version 2026-07-28`, `11/11` applicable core scenarios, `RECEIPT_VERIFY_OK: passed=46 failed=0 warnings=0 skipped=5 info=1`, `CONFORMANCE_FIXTURE_BOM_OK`).
  - CI artifact `official-conformance-2026-07-28-results` (raw `checks.json` + `conformance-receipt.json` with 64-hex `starter_jar_sha256`) uploaded and inspectable.

---

## 3. Maven Central & Packaging Requirements (`BLOCKED — HUMAN DECISIONS REQUIRED`)

Before `starter/mcp-modern-boot35-starter` can be published to Maven Central (or any public Maven repository), a human maintainer must decide and complete:

- [ ] **Verified Namespace (`groupId`)**: Confirm ownership of `io.github.mcpmodern` in Sonatype Central Portal, or update `<groupId>` in `starter/mcp-modern-boot35-starter/pom.xml` (and consumer/demo/conformance POMs) to the maintainer's verified namespace.
- [ ] **Open-Source License**: Add a repository root `LICENSE` file (e.g., Apache License 2.0) and declare `<licenses>` in `starter/mcp-modern-boot35-starter/pom.xml`.
- [ ] **Complete POM Metadata**: Populate `<url>`, `<developers>` (using public GitHub identity only — no private contact details), and `<scm>` in `starter/mcp-modern-boot35-starter/pom.xml`.
- [ ] **Sources & Javadoc Artifacts**: Configure `maven-source-plugin` and `maven-javadoc-plugin` in `starter/mcp-modern-boot35-starter/pom.xml` and verify clean `mvn -B verify` generation of `-sources.jar` and `-javadoc.jar` with zero Javadoc errors.
- [ ] **Manual Signing Profile**: Add an opt-in `release` Maven profile (`maven-gpg-plugin`) invoked only by a human maintainer with local signing keys (never store private keys or passphrases in the repository or CI secrets without explicit maintainer setup).
- [ ] **Release Version & Changelog**: Bump `0.1.0-SNAPSHOT` to a release version (e.g., `0.1.0`) and add release notes / `CHANGELOG.md` only after explicit human approval.

---

## 4. Security, Privacy & Honest Scope Disclosures

- [x] **Public Repository Hygiene**: Zero personal identity/contact data, homelab hostnames/IPs, private filesystem paths, real tokens/secrets, or real business data in tracked files or commit history.
- [x] **Loopback-Only Example & Fixture Defaults**: Both `examples/order-service-migration-demo` (`OrderDemoStartupGuard`) and `conformance/mcp-modern-boot35-conformance-fixture` (`LoopbackOnlyGuard`) bind strictly to `127.0.0.1` and fail fast on non-loopback misconfiguration.
- [x] **Explicit Scope Boundaries Documented in `README.md` & Conformance `README.md`**:
  - Tools-focused Starter: `resources-*`, `prompts-*`, `completion-complete`, `caching`, and optional `tasks-*` extensions are out of scope.
  - External official conformance covers `11` core `2026-07-28` scenarios (`46` passed, `5` `SKIPPED` subscription checks, `1` `INFO` on `server-sse-multiple-streams` JSON response); MRTR (`input-required-result-*`) external conformance fixture scenarios remain a follow-up (multi-node stateless MRTR is currently covered by Starter integration tests).
  - Security boundaries: host application owns HTTP authentication (`SecurityFilterChain`) and rate limiting; `HmacRequestStateCodec` provides integrity/authenticity (not encryption); `McpSyncStreamingGuard` is an opt-in cooperative cancellation helper.
  - Lifecycle note: Spring Boot `3.5.x` OSS support ended on `2026-06-30` (`3.5.16` is the final OSS release; commercial support continues through `2032-06-30`).

---

## 5. Explicit Human Approval Sign-Off (`REQUIRED BEFORE ANY RELEASE`)

- [ ] Maintainer reviews final CI run, uploaded conformance artifact (`conformance-receipt.json` + raw `checks.json`), and `origin/dot-audit` `VERIFIED` verdicts on the exact release commit.
- [ ] Maintainer explicitly approves version number, license, and target repository.
- [ ] Maintainer manually creates the signed git tag, Maven Central staging upload, and GitHub Release.
