# Release Readiness Checklist (`mcp-modern-boot35-starter`)

> **Version `0.1.0` is published on Maven Central.** See the [dependency and published JAR checksum](../README.md#maven-dependency).
>
> **Strict Policy**: No automated publishing, Maven Central upload, GitHub Release publication, or git tag pushing is permitted. Packaging metadata, embedded `META-INF/LICENSE` in all 3 JARs, reproducible timestamps, `scripts/verify_release_artifacts.py`, opt-in `-Prelease` profile, and manual `workflow_dispatch`-only `.github/workflows/release.yml` are complete for `io.github.z1010223zero-pixel:mcp-modern-boot35-starter:0.1.0`.

---

## 1. Independent Audit & Issue Clearance Gate (`CLEARED ON SNAPSHOT — RE-VERIFY ON FINAL RC`)

- [x] M0 PoC findings (`DOT-001`..`DOT-007`, Issue `#1`) independently `VERIFIED` / `CLOSED` by Dot.
- [x] M1 Starter findings (`DOT-008`..`DOT-016`, Issues `#2` & `#3`) independently `VERIFIED` / `CLOSED` by Dot.
- [x] M2 findings (`DOT-017`..`DOT-022`) independently `VERIFIED` by Dot: `DOT-017`..`DOT-020` on `main@7b52087f4e3a2f4a9e8271eb7c1ff5c5f2a4f1a2` / CI `52515404357` (`origin/dot-audit@4bbc80376a93f530b4fb3f2deee6eb5ebafcd6d1`); 13-scenario tool MRTR conformance on `main@dec6343c1db1430214b961a9d3c04abb7546fee8` / CI `52567262767` (`origin/dot-audit@acba7ab`); `DOT-021` & `DOT-022` on `main@31f1625daffa793bce1c0c92abaede255f990682` / CI `52635022537` (`origin/dot-audit@3624f39`, `74/74` Java, `5/5` harness, `24/24` official conformance `80/0/0/5/1`, `artifact 18193970093`).
- [ ] Re-confirm zero `OPEN` / `REOPENED` items and zero open GitHub Issues on the exact final release commit SHA right before signing/uploading.

---

## 2. Full Verification Matrix & Spring Boot `3.5.16` BOM Gate (`PASSING ON 0.1.0 RC`)

All checks below must pass cleanly on the exact release-candidate commit SHA (last verified on `main@31f1625daffa793bce1c0c92abaede255f990682` via GitHub Actions CI run `52635022537`; artifact-inspection gate added in this RC commit):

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

- [x] **Artifact Contents & Checksum Continuity (`scripts/verify_release_artifacts.py`)**: `--self-test` (`1` positive + `4` negative controls), byte-exact `META-INF/LICENSE` embedded in `.jar`, `-sources.jar`, and `-javadoc.jar`, embedded `META-INF/maven/.../pom.xml` metadata checks, `release-artifacts-manifest.json` + `SHA256SUMS.txt`, and `starter_jar_sha256` cross-check against `conformance-receipt.json` (uploaded as CI artifact `release-candidate-0.1.0-artifacts`).

---

## 3. Maven Central & Packaging Requirements

- [x] **POM `groupId` Alignment**: Updated `<groupId>` to `io.github.z1010223zero-pixel` (matching GitHub repository owner) across `starter/mcp-modern-boot35-starter/pom.xml` and all consumer/demo/conformance POMs.
- [ ] **Sonatype Central Portal Namespace Authorization**: Maintainer confirms `io.github.z1010223zero-pixel` is verified and authorized in Sonatype Central Portal before running Maven Central staging upload.
- [x] **Open-Source License**: Added repository root `LICENSE` (Apache License, Version 2.0), declared `<licenses>` in `starter/mcp-modern-boot35-starter/pom.xml`, and embedded `META-INF/LICENSE` inside all 3 JARs (`.jar`, `-sources.jar`, `-javadoc.jar`).
- [x] **Complete POM Metadata**: Populated `<url>`, `<developers>` (public GitHub identity only — no private contact details), and `<scm>` in `starter/mcp-modern-boot35-starter/pom.xml`.
- [x] **Sources & Javadoc Artifacts**: Configured `maven-source-plugin` (`jar-no-fork`) and `maven-javadoc-plugin` (`failOnError=true`, `source=17`, `doclint=all,-missing`) in `starter/mcp-modern-boot35-starter/pom.xml` and verified non-empty `-sources.jar` and `-javadoc.jar` generation (asserted in CI).
- [x] **Manual Signing & Publishing Profile**: Added opt-in `-Prelease` profile (`maven-gpg-plugin:3.2.7` + `central-publishing-maven-plugin:0.12.0` with `publishingServerId=central`, `autoPublish=false`). No private keys or tokens are stored in the repository.
  - During the `0.1.0` upload, plugin `0.7.0` threw Jackson’s `UnrecognizedPropertyException` on the `warnings` field while polling Central. The upgrade to `0.12.0` fixes that polling failure.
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

## 6. Manual Publishing Runbook (`0.1.0` — Single-Build Artifact Continuity)

Version `0.1.0` is a historical example. For a new release, update the version throughout before running these steps.

Never run a second `clean` between verification and `deploy`. Both options below sign and publish the **exact** JARs verified by `scripts/verify_release_artifacts.py` and the official conformance receipt.

### Option A: Manual GitHub Actions (`workflow_dispatch`-only)
Run `.github/workflows/release.yml` manually from the Actions tab with:
- `release_version`: `0.1.0`
- `confirm_phrase`: `RELEASE-0.1.0`
- `create_draft_github_release`: `true` (creates a **Draft** GitHub Release attaching `.jar`, `-sources.jar`, `-javadoc.jar`, `pom.xml`, `release-artifacts-manifest.json`, `SHA256SUMS.txt`, and `conformance-receipt.json`)
- `upload_maven_central_staging`: `true` only after configuring repository secrets `GPG_PRIVATE_KEY`, `GPG_PASSPHRASE`, `CENTRAL_USERNAME`, `CENTRAL_PASSWORD` (stages with `autoPublish=false`; never auto-publishes).

### Option B: Local Maintainer Release (Single Build)
```bash
# 1. Confirm local GPG signing key and Sonatype Central Portal server entry (`<id>central</id>`) in ~/.m2/settings.xml
gpg --list-secret-keys --keyid-format=long

# 2. Single clean build, test, package, and GPG sign (does NOT upload; autoPublish=false)
mvn -f starter/mcp-modern-boot35-starter/pom.xml -B -Prelease clean verify

# 3. Verify exact JAR contents, META-INF/LICENSE, POM metadata, and emit manifest + SHA256SUMS
python3 scripts/verify_release_artifacts.py \
  --starter-dir starter/mcp-modern-boot35-starter \
  --license-file LICENSE \
  --group-id io.github.z1010223zero-pixel \
  --artifact-id mcp-modern-boot35-starter \
  --version 0.1.0 \
  --manifest-out starter/mcp-modern-boot35-starter/target/release-artifacts-manifest.json \
  --sha256sums-out starter/mcp-modern-boot35-starter/target/SHA256SUMS.txt

# 4. Upload those exact already-verified & signed artifacts (NO clean!) to Sonatype Central staging
mvn -f starter/mcp-modern-boot35-starter/pom.xml -B -Prelease -DskipTests deploy

# 5. Create signed tag and push (then publish Draft GitHub Release with JARs + manifest + conformance-receipt.json)
git tag -s v0.1.0 -m "mcp-modern-boot35-starter 0.1.0"
git push origin v0.1.0
```
