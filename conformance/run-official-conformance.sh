#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FIXTURE_DIR="${ROOT_DIR}/conformance/mcp-modern-boot35-conformance-fixture"
OUT_BASE="${CONFORMANCE_OUTPUT_DIR:-${FIXTURE_DIR}/target/conformance-results}"
RUNNER_VERSION="${CONFORMANCE_RUNNER_VERSION:-0.2.0}"
MVN_FLAGS="${MVN_FLAGS:--B}"
RUN_ID="${CONFORMANCE_RUN_ID:-$(date -u +%Y%m%dT%H%M%SZ)-$$}"

validate_safe_dir_path() {
  local p="$1"
  local label="$2"
  if [ -z "${p}" ]; then
    echo "ERROR: ${label} must not be empty" >&2
    exit 2
  fi
  if [ -e "${p}" ] && [ ! -d "${p}" ]; then
    echo "ERROR: ${label} exists and is not a directory: ${p}" >&2
    exit 2
  fi
  python3 - "$p" "$label" <<'PYEOF'
import os, sys
raw, label = sys.argv[1], sys.argv[2]
resolved = os.path.realpath(os.path.abspath(raw))
home = os.path.realpath(os.path.expanduser("~"))
forbidden = {"/", home, "/tmp", "/var", "/etc", "/usr", "/bin", "/home"}
if resolved in forbidden:
    print(f"ERROR: refusing dangerous {label} path: {raw} (resolved={resolved})", file=sys.stderr)
    sys.exit(2)
PYEOF
}

# DOT-019: Never clear or overwrite caller-supplied output directories; always allocate an exclusive per-run subdir.
validate_safe_dir_path "${OUT_BASE}" "CONFORMANCE_OUTPUT_DIR"
if [ -n "${CONFORMANCE_RUN_DIR:-}" ]; then
  validate_safe_dir_path "${CONFORMANCE_RUN_DIR}" "CONFORMANCE_RUN_DIR"
  if [ -e "${CONFORMANCE_RUN_DIR}" ]; then
    echo "ERROR: CONFORMANCE_RUN_DIR already exists (refusing to reuse or clear): ${CONFORMANCE_RUN_DIR}" >&2
    exit 2
  fi
  mkdir -p "$(dirname "${CONFORMANCE_RUN_DIR}")"
  mkdir "${CONFORMANCE_RUN_DIR}"
  RUN_DIR="${CONFORMANCE_RUN_DIR}"
else
  mkdir -p "${OUT_BASE}"
  RUN_DIR="$(mktemp -d "${OUT_BASE}/run-${RUN_ID}-XXXXXX")"
fi

echo "Exclusive conformance run directory: ${RUN_DIR}"

echo "Building loopback-only conformance fixture (Spring Boot 3.5.16 + mcp-modern-boot35-starter)..."
mvn -f "${FIXTURE_DIR}/pom.xml" ${MVN_FLAGS} compile dependency:build-classpath -Dmdep.outputFile=target/classpath.txt
mvn -f "${FIXTURE_DIR}/pom.xml" ${MVN_FLAGS} dependency:tree -DoutputFile=target/ci-dep-tree.txt

# Verify Spring Boot 3.5.16 core BOM versions without leaking optional Spring Security / Spring AI
if grep -Eq "spring-security|spring-ai" "${FIXTURE_DIR}/target/ci-dep-tree.txt"; then
  echo "ERROR: Optional Spring Security or Spring AI leaked into conformance fixture classpath" >&2
  exit 1
fi
grep -q "org.apache.tomcat.embed:tomcat-embed-core:jar:10.1.55:compile" "${FIXTURE_DIR}/target/ci-dep-tree.txt"
grep -q "org.springframework:spring-webmvc:jar:6.2.19:compile" "${FIXTURE_DIR}/target/ci-dep-tree.txt"
grep -q "io.projectreactor:reactor-core:jar:3.7.19:compile" "${FIXTURE_DIR}/target/ci-dep-tree.txt"
grep -q "com.fasterxml.jackson.core:jackson-databind:jar:2.21.4:compile" "${FIXTURE_DIR}/target/ci-dep-tree.txt"
echo "CONFORMANCE_FIXTURE_BOM_OK"

CLASSPATH_FILE="${FIXTURE_DIR}/target/classpath.txt"
STARTER_JAR="$(python3 - "${CLASSPATH_FILE}" <<'PYEOF'
import os, sys
entries = open(sys.argv[1], encoding="utf-8").read().strip().split(os.pathsep)
matches = [e for e in entries if os.path.basename(e).startswith("mcp-modern-boot35-starter-") and e.endswith(".jar")]
if len(matches) != 1 or not os.path.isfile(matches[0]):
    print(f"ERROR: expected exactly 1 resolved mcp-modern-boot35-starter JAR on classpath, found {matches}", file=sys.stderr)
    sys.exit(1)
print(matches[0])
PYEOF
)"

# DOT-020: Allocate an ephemeral free loopback port by default and bind a unique per-run server-name nonce
# so readiness proves we are talking strictly to THIS child JVM process and never a pre-existing wrong server.
if [ -n "${CONFORMANCE_PORT:-}" ]; then
  PORT="${CONFORMANCE_PORT}"
else
  PORT="$(python3 - <<'PYEOF'
import socket
with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
    s.bind(("127.0.0.1", 0))
    print(s.getsockname()[1])
PYEOF
)"
fi

EXPECTED_SERVER_NAME="mcp-modern-boot35-conformance-${RUN_ID}"
CP="${FIXTURE_DIR}/target/classes:$(cat "${CLASSPATH_FILE}")"
LOG_FILE="${RUN_DIR}/conformance-fixture.log"

java -cp "${CP}" com.example.conformance.ConformanceFixtureApplication \
  --server.address=127.0.0.1 \
  --server.port="${PORT}" \
  --mcp.modern.server.server-name="${EXPECTED_SERVER_NAME}" >"${LOG_FILE}" 2>&1 &
SERVER_PID=$!
trap 'kill "${SERVER_PID}" 2>/dev/null || true; wait "${SERVER_PID}" 2>/dev/null || true' EXIT

READY=0
for _ in $(seq 1 60); do
  if ! kill -0 "${SERVER_PID}" 2>/dev/null; then
    echo "ERROR: Conformance fixture child process (PID ${SERVER_PID}) exited before becoming ready (port ${PORT} may be in use)" >&2
    cat "${LOG_FILE}" >&2
    exit 1
  fi
  if python3 - "${PORT}" "${EXPECTED_SERVER_NAME}" <<'PYEOF'
import json, sys, urllib.request, urllib.error

port, expected_name = sys.argv[1], sys.argv[2]
url = f"http://127.0.0.1:{port}/mcp"
payload = json.dumps({
    "jsonrpc": "2.0",
    "id": 1,
    "method": "server/discover",
    "params": {
        "_meta": {
            "io.modelcontextprotocol/protocolVersion": "2026-07-28",
            "io.modelcontextprotocol/clientCapabilities": {},
        }
    },
}).encode("utf-8")
req = urllib.request.Request(
    url,
    data=payload,
    method="POST",
    headers={
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
        "Origin": f"http://127.0.0.1:{port}",
        "MCP-Protocol-Version": "2026-07-28",
        "Mcp-Method": "server/discover",
    },
)
try:
    with urllib.request.urlopen(req, timeout=2) as resp:
        if resp.status != 200:
            sys.exit(1)
        body = json.loads(resp.read().decode("utf-8"))
        server_info = (
            body.get("result", {})
                .get("_meta", {})
                .get("io.modelcontextprotocol/serverInfo", {})
        )
        actual_name = server_info.get("name")
        if actual_name != expected_name:
            print(f"WRONG_SERVER_IDENTITY: expected={expected_name} actual={actual_name}", file=sys.stderr)
            sys.exit(3)
        sys.exit(0)
except urllib.error.HTTPError:
    sys.exit(1)
except Exception:
    sys.exit(1)
PYEOF
  then
    READY=1
    break
  else
    RC=$?
    if [ "${RC}" -eq 3 ]; then
      echo "ERROR: Port ${PORT} answered with a different server identity instead of child PID ${SERVER_PID}" >&2
      exit 1
    fi
  fi
  sleep 0.25
done

if [ "${READY}" -ne 1 ]; then
  echo "ERROR: Conformance fixture did not pass identity-bound readiness on 127.0.0.1:${PORT}" >&2
  cat "${LOG_FILE}" >&2
  exit 1
fi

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
  input-required-result-basic-elicitation
  input-required-result-basic-sampling
  input-required-result-basic-list-roots
  input-required-result-request-state
  input-required-result-multiple-input-requests
  input-required-result-multi-round
  input-required-result-missing-input-response
  input-required-result-result-type
  input-required-result-unsupported-methods
  input-required-result-tampered-state
  input-required-result-capability-check
  input-required-result-ignore-extra-params
  input-required-result-validate-input
)

EXIT_CODES_FILE="${RUN_DIR}/scenario-exit-codes.json"
echo "{}" > "${EXIT_CODES_FILE}"

PASS=0
FAIL=0
for sc in "${SCENARIOS[@]}"; do
  if ! kill -0 "${SERVER_PID}" 2>/dev/null; then
    echo "ERROR: Conformance fixture child process died mid-run before scenario ${sc}" >&2
    exit 1
  fi
  echo "=== [official @modelcontextprotocol/conformance@${RUNNER_VERSION}] scenario=${sc} ==="
  set +e
  if [ -n "${CONFORMANCE_BIN:-}" ]; then
    "${CONFORMANCE_BIN}" server \
      --url "http://127.0.0.1:${PORT}/mcp" \
      --spec-version 2026-07-28 \
      --scenario "${sc}" \
      --output-dir "${RUN_DIR}"
    SC_RC=$?
  else
    npx --yes "@modelcontextprotocol/conformance@${RUNNER_VERSION}" server \
      --url "http://127.0.0.1:${PORT}/mcp" \
      --spec-version 2026-07-28 \
      --scenario "${sc}" \
      --output-dir "${RUN_DIR}"
    SC_RC=$?
  fi
  set -e

  python3 - "${EXIT_CODES_FILE}" "${sc}" "${SC_RC}" <<'PYEOF'
import json, sys
from pathlib import Path
p = Path(sys.argv[1])
data = json.loads(p.read_text(encoding="utf-8"))
data[sys.argv[2]] = int(sys.argv[3])
p.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n", encoding="utf-8")
PYEOF

  if [ "${SC_RC}" -eq 0 ]; then
    PASS=$((PASS + 1))
  else
    FAIL=$((FAIL + 1))
  fi
done

EXPECTED_CSV="$(IFS=,; echo "${SCENARIOS[*]}")"
set +e
python3 "${ROOT_DIR}/conformance/verify_conformance_results.py" \
  --run-dir "${RUN_DIR}" \
  --starter-jar "${STARTER_JAR}" \
  --runner-version "${RUNNER_VERSION}" \
  --spec-version 2026-07-28 \
  --run-id "${RUN_ID}" \
  --expected-scenarios "${EXPECTED_CSV}" \
  --exit-codes-file "${EXIT_CODES_FILE}"
VERIFY_RC=$?
set -e

echo "OFFICIAL_CONFORMANCE_SUMMARY: PASS=${PASS} FAIL=${FAIL} TOTAL=${#SCENARIOS[@]} VERIFY_RC=${VERIFY_RC} RUNNER=@modelcontextprotocol/conformance@${RUNNER_VERSION} RUN_DIR=${RUN_DIR}"
if [ "${FAIL}" -ne 0 ] || [ "${VERIFY_RC}" -ne 0 ]; then
  exit 1
fi
