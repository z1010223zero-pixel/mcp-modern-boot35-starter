# Release Readiness Checklist (`mcp-modern-boot35-starter`)

> **Current Status: `RELEASE CANDIDATE READY (0.1.0) — AWAITING DOT VERIFICATION OF DOT-021/DOT-022 & FINAL SIGN-OFF / PUBLISHING`**
>
> **Strict Policy**: No automated publishing, Maven Central upload, GitHub Release creation, or git tag pushing is permitted. Packaging metadata, license, `-sources.jar`, `-javadoc.jar`, and the opt-in manual `-Prelease` profile are complete for `io.github.z1010223zero-pixel:mcp-modern-boot35-starter:0.1.0`. Final tag/upload requires `DOT-021` & `DOT-022` verification on the exact RC commit plus maintainer GPG signing key and Sonatype Central Portal token.

---

## 1. Independent Audit & Issue Clearance Gate (`CLEARED ON SNAPSHOT — RE-VERIFY ON FINAL RC`)

- [x] M0 PoC findings (`DOT-001`..`DOT-007`, Issue `#1`) independently `VERIFIED` / `CLOSED` by Dot.
- [x] M1 Starter findings (`DOT-008`..`DOT-016`, Issues `#2` & `#3`) independently `VERIFIED` / `CLOSED` by Dot.
- [x] M2 findings (`DOT-017`, `DOT-018`, `DOT-019`, `DOT-020`) independently `VERIFIED` by Dot on `main@7b52087f4e3a2f4a9e8271eb7c1ff5c5f2a4f1a2` + CI run `52515404357` (`origin/dot-audit@4bbc80376a93f530b4fb3f2deee6eb5ebafcd6d1`); 13-scenario tool MRTR conformance verified by Dot on `main@dec6343c1db1430214b961a9d3c04abb7546fee8` + CI run `52567262767` (`origin/dot-audit@acba7ab`).
- [ ] Verify `DOT-021` and `DOT-022` (currently `READY_FOR_REVIEW` in `docs/REVIEW_TRACKER.md`) on the exact `0.1.0` RC commit SHA, with zero `OPEN` / `REOPENED` items and zero open GitHub Issues.

---

## 2. Full Verification Matrix & Spring Boot `3.5.16` BOM Gate (`PASSING ON SNAPSHOT`)

All checks below must pass cleanly on the exact release-candidate commit SHA (verified on `main@47402198a1ed57f8971633f3e10dcf7215e771d9` via GitHub Actions CI run `52496815196`):

- [x] **Host A (`poc/host-a-vanilla`)**: `mvn -B test` + `scripts/verify_bom_versions.py --self-test` + strict resolved-GAV BOM check (`BOM_VERIFY_OK`).
- [x] **Host B Path B1 (`poc/host-b-spring-ai-11`)**: `mvn -B test` + strict resolved-GAV BOM check (`BOM_VERIFY_OK`).
- [x] **Host B Path B2 negative probe (`poc/host-b-spring-ai-11`)**: `mvn -B -Plegacy-mcp-coexistence test` fails startup as expected with `NoClassDefFoundError: io/modelcontextprotocol/json/jackson/JacksonMcpJsonMapper`.
- [x] **Starter (`starter/mcp-modern-boot35-starter`)**: `mvn -B clean install` (`41/41` real embedded Tomcat HTTP + `McpClient.sync` tests, including 3-phase bidirectional HMAC rotation, short-TTL expiry, and hardened concurrent multi-SSE tests) + non-empty `0.1.0.jar`, `0.1.0-sources.jar`, `0.1.0-javadoc.jar` + `BOM_VERIFY_OK`.
- [x] **Minimal Packaged-JAR Consumer (`starter/mcp-modern-boot35-consumer-smoke`)**: `mvn -B test` (`5/5` tests including strict 16-property `META-INF/spring-configuration-metadata.json` verification from the installed `0.1.0` JAR) + zero `spring-security`/`spring-ai` leakage + exact Boot `3.5.16` core versions.
- [x] **Post-Migration Synthetic Demo (`examples/order-service-migration-demo`)**: `mvn -B test` (`5/5` tests including loopback-only defaults & `OrderDemoStartupGuard` negative controls) + `BOM_VERIFY_OK`.
- [x] **External Official Conformance (`conformance/mcp-modern-boot35-conformance-fixture`)**:
  - `python3 conformance/test_conformance_harness.py` (`5/5` safety, MRTR contract, unknown-scenario, & receipt verifier positive/negative self-tests).
  - `bash conformance/run-official-conformance.sh` (`@modelcontextprotocol/conformance@0.2.0`, `--spec-version 2026-07-28`, `24/24` tools-focused core + MRTR scenarios, `RECEIPT_VERIFY_OK: passed=80 failed=0 warnings=0 skipped=5 info=1`, `CONFORMANCE_FIXTURE_BOM_OK`, `starter_jar=mcp-modern-boot35-starter-0.1.0.jar`).
  - CI artifact `official-conformance-2026-07-28-results` (raw `checks.json` + `conformance-receipt.json` with 64-hex `starter_jar_sha256`) uploaded and inspectable.

---

## 3. Maven Central & Packaging Requirements (`COMPLETED FOR 0.1.0 RC`)

- [x] **Verified Namespace (`groupId`)**: Updated `<groupId>` to `io.github.z1010223zero-pixel` (matching GitHub repository owner) across `starter/mcp-modern-boot35-starter/pom.xml` and all consumer/demo/conformance POMs.
- [x] **Open-Source License**: Added repository root `LICENSE` (Apache License, Version 2.0) and declared `<licenses>` in `starter/mcp-modern-boot35-starter/pom.xml`.
- [x] **Complete POM Metadata**: Populated `<url>`, `<developers>` (public GitHub identity only — no private contact details), and `<scm>` in `starter/mcp-modern-boot35-starter/pom.xml`.
- [x] **Sources & Javadoc Artifacts**: Configured `maven-source-plugin` (`jar-no-fork`) and `maven-javadoc-plugin` (`failOnError=true`, `source=17`, `doclint=all,-missing`) in `starter/mcp-modern-boot35-starter/pom.xml` and verified non-empty `-sources.jar` and `-javadoc.jar` generation (asserted in CI).
- [x] **Manual Signing & Publishing Profile**: Added opt-in `-Prelease` profile (`maven-gpg-plugin:3.2.7` + `central-publishing-maven-plugin:0.7.0` with `publishingServerId=central`, `autoPublish=false`). No private keys or tokens are stored in the repository.
- [x] **Release Version & Changelog**: Bumped `0.1.0-SNAPSHOT` to `0.1.0` across Starter and dependent modules, and added `CHANGELOG.md`.

---

## 4. Security, Privacy & Honest Scope Disclosures

- [x] **Public Repository Hygiene**: Zero personal identity/contact data, homelab hostnames/IPs, private filesystem paths, real tokens/secrets, or real business data in tracked files or commit history.
- [x] **Loopback-Only Example & Fixture Defaults**: Both `examples/order-service-migration-demo` (`OrderDemoStartupGuard`) and `conformance/mcp-modern-boot35-conformance-fixture` (`LoopbackOnlyGuard`) bind strictly to `127.0.0.1` and fail fast on non-loopback misconfiguration.
- [x] **Explicit Scope Boundaries Documented in `README.md` & Conformance `README.md`**:
  - Tools-focused Starter: `resources-*`, `prompts-*`, `completion-complete`, `caching`, `input-required-result-non-tool-request` (`prompts/get`), and optional `tasks-*` extensions are out of scope.
  - External official conformance covers `24` tools-focused `2026-07-28` scenarios (`11` core + `13` MRTR `input-required-result-*`; `80` passed, `5` `SKIPPED` subscription checks, `1` `INFO` on `server-sse-multiple-streams` JSON response).
  - Security boundaries: host application owns HTTP authentication (`SecurityFilterChain`) and rate limiting; `HmacRequestStateCodec` provides integrity/authenticity (not encryption); `McpSyncStreamingGuard` is an opt-in cooperative cancellation helper.
  - Lifecycle note: Spring Boot `3.5.x` OSS support ended on `2026-06-30` (`3.5.16` is the final OSS release; commercial support continues through `2032-06-30`).

---

## 5. Explicit Human Approval Sign-Off (`REQUIRED BEFORE ANY RELEASE`)

- [ ] Maintainer reviews final CI run, uploaded conformance artifact (`conformance-receipt.json` + raw `checks.json`), and `origin/dot-audit` `VERIFIED` verdicts on the exact release commit.
- [ ] Maintainer explicitly approves version number, license, and target repository.
- [ ] Maintainer manually creates the signed git tag, Maven Central staging upload, and GitHub Release.

---

## 6. Manual Publishing Runbook (`0.1.0`)

Execute locally only **after** GitHub Actions CI passes and `DOT-021`/`DOT-022` are marked `VERIFIED` on the exact release commit:

```bash
# 1. Confirm local GPG signing key and Sonatype Central Portal server entry (`<id>central</id>`) in ~/.m2/settings.xml
gpg --list-secret-keys --keyid-format=long

# 2. Verify signed bundle locally (does not publish; autoPublish=false in central-publishing-maven-plugin)
mvn -f starter/mcp-modern-boot35-starter/pom.xml -B -Prelease clean verify

# 3. Upload staging bundle to Sonatype Central Portal (review and click Publish in Central Portal UI)
mvn -f starter/mcp-modern-boot35-starter/pom.xml -B -Prelease clean deploy

# 4. Create signed tag and push (then draft/publish GitHub Release attaching JARs + conformance-receipt.json)
git tag -s v0.1.0 -m "mcp-modern-boot35-starter 0.1.0"
git push origin v0.1.0
```
