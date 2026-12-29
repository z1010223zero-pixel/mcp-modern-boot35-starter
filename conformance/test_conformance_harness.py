#!/usr/bin/env python3
"""Automated positive & negative self-tests for DOT-019 (output dir safety) and DOT-020 (receipt & server identity)."""

from __future__ import annotations

import http.server
import json
import os
import socketserver
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
CONFORMANCE_DIR = ROOT_DIR / "conformance"
SCRIPT_PATH = CONFORMANCE_DIR / "run-official-conformance.sh"
VERIFIER_PATH = CONFORMANCE_DIR / "verify_conformance_results.py"


class _DecoyMcpHandler(http.server.BaseHTTPRequestHandler):
    def do_POST(self) -> None:  # noqa: N802
        length = int(self.headers.get("Content-Length", "0"))
        if length > 0:
            self.rfile.read(length)
        body = json.dumps({
            "jsonrpc": "2.0",
            "id": 1,
            "result": {
                "supportedVersions": ["2026-07-28"],
                "capabilities": {"tools": {}},
                "_meta": {
                    "io.modelcontextprotocol/serverInfo": {
                        "name": "wrong-decoy-server",
                        "version": "9.9.9",
                    }
                },
            },
        }).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, fmt: str, *args: object) -> None:
        return


def _write_scenario(run_dir: Path, scenario: str, checks: list[dict]) -> None:
    d = run_dir / f"server-{scenario}-2026-12-29T00-00-00-000Z"
    d.mkdir(parents=True, exist_ok=True)
    (d / "checks.json").write_text(json.dumps(checks), encoding="utf-8")


class ConformanceHarnessSafetyAndReceiptTests(unittest.TestCase):
    def test_dot019_dangerous_and_conflicting_paths_rejected_without_deleting_sentinels(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            # 1. Root path '/' must be rejected before any action
            res_root = subprocess.run(
                ["bash", str(SCRIPT_PATH)],
                env={**os.environ, "CONFORMANCE_OUTPUT_DIR": "/"},
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_root.returncode, 0)
            self.assertIn("refusing dangerous CONFORMANCE_OUTPUT_DIR", res_root.stderr)

            # 2. Existing regular file as CONFORMANCE_OUTPUT_DIR must be rejected and preserved
            reg_file = tmp_path / "caller-sentinel-file.txt"
            reg_file.write_text("DO-NOT-DELETE", encoding="utf-8")
            res_file = subprocess.run(
                ["bash", str(SCRIPT_PATH)],
                env={**os.environ, "CONFORMANCE_OUTPUT_DIR": str(reg_file)},
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_file.returncode, 0)
            self.assertIn("is not a directory", res_file.stderr)
            self.assertEqual(reg_file.read_text(encoding="utf-8"), "DO-NOT-DELETE")

            # 3. Existing CONFORMANCE_RUN_DIR conflict must be rejected and existing sentinel preserved
            existing_run = tmp_path / "existing-run"
            existing_run.mkdir()
            sentinel = existing_run / "keep-me.txt"
            sentinel.write_text("SENTINEL-INTACT", encoding="utf-8")
            res_conflict = subprocess.run(
                ["bash", str(SCRIPT_PATH)],
                env={
                    **os.environ,
                    "CONFORMANCE_OUTPUT_DIR": str(tmp_path),
                    "CONFORMANCE_RUN_DIR": str(existing_run),
                },
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_conflict.returncode, 0)
            self.assertIn("CONFORMANCE_RUN_DIR already exists", res_conflict.stderr)
            self.assertEqual(sentinel.read_text(encoding="utf-8"), "SENTINEL-INTACT")

    def test_dot020_busy_port_decoy_server_rejected_and_caller_sentinel_preserved(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            caller_sentinel = tmp_path / "existing-caller-sentinel.txt"
            caller_sentinel.write_text("CALLER-DATA-SAFE", encoding="utf-8")

            with socketserver.TCPServer(("127.0.0.1", 0), _DecoyMcpHandler) as decoy:
                decoy_port = decoy.server_address[1]
                t = threading.Thread(target=decoy.serve_forever, daemon=True)
                t.start()
                try:
                    env = {
                        **os.environ,
                        "CONFORMANCE_OUTPUT_DIR": str(tmp_path),
                        "CONFORMANCE_PORT": str(decoy_port),
                        "MVN_FLAGS": "-B -o",
                    }
                    res = subprocess.run(
                        ["bash", str(SCRIPT_PATH)],
                        env=env,
                        capture_output=True,
                        text=True,
                        timeout=60,
                    )
                finally:
                    decoy.shutdown()
                    t.join(timeout=5)

            # Must fail fast (child JVM cannot bind occupied port OR wrong identity rejected)
            self.assertNotEqual(res.returncode, 0)
            # Caller's sentinel file in CONFORMANCE_OUTPUT_DIR MUST remain untouched
            self.assertEqual(caller_sentinel.read_text(encoding="utf-8"), "CALLER-DATA-SAFE")
            # A dedicated run-* subdirectory was created without touching sibling files
            run_subdirs = [p for p in tmp_path.iterdir() if p.is_dir() and p.name.startswith("run-")]
            self.assertEqual(len(run_subdirs), 1)

    def test_dot020_receipt_verifier_positive_and_negative_controls(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            fake_jar = tmp_path / "mcp-modern-boot35-starter-0.1.0-SNAPSHOT.jar"
            fake_jar.write_bytes(b"PK\x03\x04synthetic-jar-bytes")

            # Positive control: valid tools-list receipt
            ok_dir = tmp_path / "ok-run"
            ok_dir.mkdir()
            _write_scenario(
                ok_dir,
                "tools-list",
                [
                    {"id": "tools-list", "status": "SUCCESS"},
                    {"id": "wire-schema-valid", "status": "SUCCESS"},
                ],
            )
            res_ok = subprocess.run(
                [
                    sys.executable,
                    str(VERIFIER_PATH),
                    "--run-dir", str(ok_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-ok",
                    "--expected-scenarios", "tools-list",
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res_ok.returncode, 0, msg=res_ok.stderr)
            self.assertIn("RECEIPT_VERIFY_OK", res_ok.stdout)
            receipt = json.loads((ok_dir / "conformance-receipt.json").read_text(encoding="utf-8"))
            self.assertEqual(receipt["verdict"], "PASS")
            self.assertEqual(len(receipt["starter_jar_sha256"]), 64)

            # Negative 1: all-SKIPPED receipt must fail
            skip_dir = tmp_path / "all-skipped"
            skip_dir.mkdir()
            _write_scenario(
                skip_dir,
                "tools-list",
                [{"id": "tools-list", "status": "SKIPPED"}],
            )
            res_skip = subprocess.run(
                [
                    sys.executable,
                    str(VERIFIER_PATH),
                    "--run-dir", str(skip_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-skip",
                    "--expected-scenarios", "tools-list",
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_skip.returncode, 0)
            self.assertIn("0 passed checks", res_skip.stderr)

            # Negative 2: missing checks.json must fail
            missing_checks_dir = tmp_path / "missing-checks"
            (missing_checks_dir / "server-tools-list-2026-12-29T00-00-00-000Z").mkdir(parents=True)
            res_missing = subprocess.run(
                [
                    sys.executable,
                    str(VERIFIER_PATH),
                    "--run-dir", str(missing_checks_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-missing",
                    "--expected-scenarios", "tools-list",
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_missing.returncode, 0)
            self.assertIn("missing raw checks.json", res_missing.stderr)

            # Negative 3: missing required check ID (wire-schema-valid omitted) must fail
            partial_dir = tmp_path / "missing-required"
            partial_dir.mkdir()
            _write_scenario(
                partial_dir,
                "tools-list",
                [{"id": "tools-list", "status": "SUCCESS"}],
            )
            res_partial = subprocess.run(
                [
                    sys.executable,
                    str(VERIFIER_PATH),
                    "--run-dir", str(partial_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-partial",
                    "--expected-scenarios", "tools-list",
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_partial.returncode, 0)
            self.assertIn("missing required passing check ID(s): wire-schema-valid", res_partial.stderr)

            # Negative 4: FAILURE check must fail
            fail_dir = tmp_path / "failed-check"
            fail_dir.mkdir()
            _write_scenario(
                fail_dir,
                "tools-list",
                [
                    {"id": "tools-list", "status": "SUCCESS"},
                    {"id": "wire-schema-valid", "status": "FAILURE"},
                ],
            )
            res_fail = subprocess.run(
                [
                    sys.executable,
                    str(VERIFIER_PATH),
                    "--run-dir", str(fail_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-fail",
                    "--expected-scenarios", "tools-list",
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_fail.returncode, 0)
            self.assertIn("1 failed check(s): wire-schema-valid", res_fail.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
