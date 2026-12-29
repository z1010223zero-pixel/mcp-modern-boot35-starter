#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FIXTURE_DIR="${ROOT_DIR}/conformance/mcp-modern-boot35-conformance-fixture"
PORT="${CONFORMANCE_PORT:-18080}"
OUT_DIR="${CONFORMANCE_OUTPUT_DIR:-${FIXTURE_DIR}/target/conformance-results}"
RUNNER_VERSION="${CONFORMANCE_RUNNER_VERSION:-0.2.0}"
MVN_FLAGS="${MVN_FLAGS:--B}"

echo "Building loopback-only conformance fixture (Spring Boot 3.5.16 + mcp-modern-boot35-starter)..."
mvn -f "${FIXTURE_DIR}/pom.xml" ${MVN_FLAGS} compile dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
mvn -f "${FIXTURE_DIR}/pom.xml" ${MVN_FLAGS} dependency:tree -DoutputFile=target/ci-dep-tree.txt

# Verify Spring Boot 3.5.16 core BOM versions without leaking optional Spring Security / Spring AI
if grep -Eq "spring-security|spring-ai" "${FIXTURE_DIR}/target/ci-dep-tree.txt"; then
  echo "ERROR: Optional Spring Security or Spring AI leaked into conformance fixture classpath"
  exit 1
fi
grep -q "org.apache.tomcat.embed:tomcat-embed-core:jar:10.1.55:compile" "${FIXTURE_DIR}/target/ci-dep-tree.txt"
grep -q "org.springframework:spring-webmvc:jar:6.2.19:compile" "${FIXTURE_DIR}/target/ci-dep-tree.txt"
grep -q "io.projectreactor:reactor-core:jar:3.7.19:compile" "${FIXTURE_DIR}/target/ci-dep-tree.txt"
grep -q "com.fasterxml.jackson.core:jackson-databind:jar:2.21.4:compile" "${FIXTURE_DIR}/target/ci-dep-tree.txt"
echo "CONFORMANCE_FIXTURE_BOM_OK"

CP="${FIXTURE_DIR}/target/classes:$(cat "${FIXTURE_DIR}/target/classpath.txt")"
LOG_FILE="${FIXTURE_DIR}/target/conformance-fixture.log"
java -cp "${CP}" com.example.conformance.ConformanceFixtureApplication \
  --server.address=127.0.0.1 \
  --server.port="${PORT}" >"${LOG_FILE}" 2>&1 &
SERVER_PID=$!
trap 'kill "${SERVER_PID}" 2>/dev/null || true; wait "${SERVER_PID}" 2>/dev/null || true' EXIT

READY=0
for _ in $(seq 1 60); do
  CODE="$(curl -sS -o /dev/null -w '%{http_code}' -X POST "http://127.0.0.1:${PORT}/mcp" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -H "Origin: http://127.0.0.1:${PORT}" \
    -H 'MCP-Protocol-Version: 2026-07-28' \
    -H 'Mcp-Method: tools/list' \
    -d '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}}}' 2>/dev/null || true)"
  if [ "${CODE}" = "200" ]; then
    READY=1
    break
  fi
  sleep 0.25
done

if [ "${READY}" -ne 1 ]; then
  echo "ERROR: Conformance fixture did not become ready on 127.0.0.1:${PORT}"
  cat "${LOG_FILE}"
  exit 1
fi

rm -rf "${OUT_DIR}"
mkdir -p "${OUT_DIR}"

SCENARIOS=(
  server-stateless
  tools-list
  tools-call-simple-text
  tools-call-image
  tools-call-audio
  tools-call-embedded-resource
  tools-call-mixed-content
  tools-call-error
  tools-call-with-progress
  server-sse-multiple-streams
  dns-rebinding-protection
)

PASS=0
FAIL=0
for sc in "${SCENARIOS[@]}"; do
  echo "=== [official @modelcontextprotocol/conformance@${RUNNER_VERSION}] scenario=${sc} ==="
  if [ -n "${CONFORMANCE_BIN:-}" ]; then
    if "${CONFORMANCE_BIN}" server \
      --url "http://127.0.0.1:${PORT}/mcp" \
      --spec-version 2026-07-28 \
      --scenario "${sc}" \
      --output-dir "${OUT_DIR}"; then
      PASS=$((PASS + 1))
    else
      FAIL=$((FAIL + 1))
    fi
  else
    if npx --yes "@modelcontextprotocol/conformance@${RUNNER_VERSION}" server \
      --url "http://127.0.0.1:${PORT}/mcp" \
      --spec-version 2026-07-28 \
      --scenario "${sc}" \
      --output-dir "${OUT_DIR}"; then
      PASS=$((PASS + 1))
    else
      FAIL=$((FAIL + 1))
    fi
  fi
done

echo "OFFICIAL_CONFORMANCE_SUMMARY: PASS=${PASS} FAIL=${FAIL} TOTAL=${#SCENARIOS[@]} RUNNER=@modelcontextprotocol/conformance@${RUNNER_VERSION}"
if [ "${FAIL}" -ne 0 ]; then
  exit 1
fi
