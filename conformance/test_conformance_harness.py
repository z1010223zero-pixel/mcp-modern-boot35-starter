#!/usr/bin/env python3
"""Automated positive & negative self-tests for DOT-019 (output dir safety) and DOT-020 (receipt & server identity)."""

from __future__ import annotations

import http.server
import json
import os
import shutil
import socketserver
import subprocess
import sys
import tempfile
import threading
import unittest
import uuid
from contextlib import contextmanager
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
CONFORMANCE_DIR = ROOT_DIR / "conformance"
SCRIPT_PATH = CONFORMANCE_DIR / "run-official-conformance.sh"
VERIFIER_PATH = CONFORMANCE_DIR / "verify_conformance_results.py"


@contextmanager
def _fixture_dir():
    # Inherit the temp root ACL on restricted Windows runners, as in release tests.
    if os.name != "nt":
        with tempfile.TemporaryDirectory() as tmp:
            yield Path(tmp)
        return
    path = Path(tempfile.gettempdir()) / f"conformance-{uuid.uuid4().hex}"
    path.mkdir()
    try:
        yield path
    finally:
        shutil.rmtree(path)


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


def _write_exit_codes(run_dir: Path, mapping: dict[str, int]) -> Path:
    p = run_dir / "scenario-exit-codes.json"
    p.write_text(json.dumps(mapping), encoding="utf-8")
    return p


def _valid_tools_list_checks() -> list[dict]:
    return [
        {"id": "tools-list", "status": "SUCCESS"},
        {"id": "tools-name-format", "status": "SUCCESS"},
        {"id": "tools-list-deterministic-order", "status": "SUCCESS"},
        {"id": "wire-schema-valid", "status": "SUCCESS"},
    ]


class ConformanceHarnessSafetyAndReceiptTests(unittest.TestCase):
    def test_dot019_dangerous_and_conflicting_paths_rejected_without_deleting_sentinels(self) -> None:
        with _fixture_dir() as tmp_path:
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
        with _fixture_dir() as tmp_path:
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
        with _fixture_dir() as tmp_path:
            fake_jar = tmp_path / "mcp-modern-boot35-starter-0.1.0.jar"
            fake_jar.write_bytes(b"PK\x03\x04synthetic-jar-bytes")

            # Positive control: complete valid tools-list receipt + exit code 0
            ok_dir = tmp_path / "ok-run"
            ok_dir.mkdir()
            _write_scenario(ok_dir, "tools-list", _valid_tools_list_checks())
            rc_file = _write_exit_codes(ok_dir, {"tools-list": 0})
            res_ok = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(ok_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-ok",
                    "--expected-scenarios", "tools-list",
                    "--exit-codes-file", str(rc_file),
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res_ok.returncode, 0, msg=res_ok.stderr)
            self.assertIn("RECEIPT_VERIFY_OK", res_ok.stdout)
            receipt = json.loads((ok_dir / "conformance-receipt.json").read_text(encoding="utf-8"))
            self.assertEqual(receipt["verdict"], "PASS")
            self.assertEqual(receipt["scenarios"]["tools-list"]["runner_exit_code"], 0)
            self.assertEqual(len(receipt["starter_jar_sha256"]), 64)

            # Negative 1: all-SKIPPED receipt must fail
            skip_dir = tmp_path / "all-skipped"
            skip_dir.mkdir()
            _write_scenario(skip_dir, "tools-list", [{"id": "tools-list", "status": "SKIPPED"}])
            rc_skip = _write_exit_codes(skip_dir, {"tools-list": 0})
            res_skip = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(skip_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-skip",
                    "--expected-scenarios", "tools-list",
                    "--exit-codes-file", str(rc_skip),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_skip.returncode, 0)
            self.assertIn("0 passed checks", res_skip.stderr)

            # Negative 2: missing checks.json must fail
            missing_checks_dir = tmp_path / "missing-checks"
            (missing_checks_dir / "server-tools-list-2026-12-29T00-00-00-000Z").mkdir(parents=True)
            rc_missing = _write_exit_codes(missing_checks_dir, {"tools-list": 0})
            res_missing = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(missing_checks_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-missing",
                    "--expected-scenarios", "tools-list",
                    "--exit-codes-file", str(rc_missing),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_missing.returncode, 0)
            self.assertIn("missing raw checks.json", res_missing.stderr)

            # Negative 3: missing a single required check ID (tools-list-deterministic-order omitted) must fail
            partial_dir = tmp_path / "missing-one-required"
            partial_dir.mkdir()
            _write_scenario(
                partial_dir,
                "tools-list",
                [c for c in _valid_tools_list_checks() if c["id"] != "tools-list-deterministic-order"],
            )
            rc_partial = _write_exit_codes(partial_dir, {"tools-list": 0})
            res_partial = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(partial_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-partial",
                    "--expected-scenarios", "tools-list",
                    "--exit-codes-file", str(rc_partial),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_partial.returncode, 0)
            self.assertIn("missing required passing check ID(s): tools-list-deterministic-order", res_partial.stderr)

            # Negative 4: unexpected SKIPPED check ID (not in allowlist) must fail even if all required checks pass
            unexp_skip_dir = tmp_path / "unexpected-skip"
            unexp_skip_dir.mkdir()
            _write_scenario(
                unexp_skip_dir,
                "tools-list",
                _valid_tools_list_checks() + [{"id": "unexpected-skipped-check", "status": "SKIPPED"}],
            )
            rc_unexp_skip = _write_exit_codes(unexp_skip_dir, {"tools-list": 0})
            res_unexp_skip = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(unexp_skip_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-unexp-skip",
                    "--expected-scenarios", "tools-list",
                    "--exit-codes-file", str(rc_unexp_skip),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_unexp_skip.returncode, 0)
            self.assertIn("unexpected SKIPPED check ID(s): unexpected-skipped-check", res_unexp_skip.stderr)

            # Negative 5: complete valid checks.json BUT non-zero runner exit code must fail & archive verdict=FAIL
            nonzero_rc_dir = tmp_path / "nonzero-runner-rc"
            nonzero_rc_dir.mkdir()
            _write_scenario(nonzero_rc_dir, "tools-list", _valid_tools_list_checks())
            rc_nonzero = _write_exit_codes(nonzero_rc_dir, {"tools-list": 1})
            res_nonzero = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(nonzero_rc_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-nonzero-rc",
                    "--expected-scenarios", "tools-list",
                    "--exit-codes-file", str(rc_nonzero),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_nonzero.returncode, 0)
            self.assertIn("conformance runner exited non-zero: rc=1", res_nonzero.stderr)
            failed_receipt = json.loads((nonzero_rc_dir / "conformance-receipt.json").read_text(encoding="utf-8"))
            self.assertEqual(failed_receipt["verdict"], "FAIL")
            self.assertEqual(failed_receipt["runner_nonzero_scenario_count"], 1)
            self.assertEqual(failed_receipt["scenarios"]["tools-list"]["verdict"], "FAIL")
            self.assertEqual(failed_receipt["scenarios"]["tools-list"]["runner_exit_code"], 1)

            # Negative 6: FAILURE check must fail
            fail_dir = tmp_path / "failed-check"
            fail_dir.mkdir()
            _write_scenario(
                fail_dir,
                "tools-list",
                [
                    {"id": "tools-list", "status": "SUCCESS"},
                    {"id": "tools-name-format", "status": "SUCCESS"},
                    {"id": "tools-list-deterministic-order", "status": "SUCCESS"},
                    {"id": "wire-schema-valid", "status": "FAILURE"},
                ],
            )
            rc_fail = _write_exit_codes(fail_dir, {"tools-list": 0})
            res_fail = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(fail_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-fail",
                    "--expected-scenarios", "tools-list",
                    "--exit-codes-file", str(rc_fail),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_fail.returncode, 0)
            self.assertIn("1 failed check(s): wire-schema-valid", res_fail.stderr)

    def test_dot020_server_stateless_missing_header_mismatch_and_unexpected_info_rejected(self) -> None:
        if __package__:
            from . import verify_conformance_results as vcr
        else:  # CI runs this file directly.
            import verify_conformance_results as vcr

        with _fixture_dir() as tmp_path:
            fake_jar = tmp_path / "mcp-modern-boot35-starter-0.1.0.jar"
            fake_jar.write_bytes(b"PK\x03\x04synthetic-jar-bytes")

            # Build full server-stateless checks minus sep-2575-http-server-header-mismatch-400
            checks = []
            for cid, cnt in vcr.REQUIRED_CHECK_COUNTS_BY_SCENARIO["server-stateless"].items():
                if cid == "sep-2575-http-server-header-mismatch-400":
                    continue
                for _ in range(cnt):
                    checks.append({"id": cid, "status": "SUCCESS"})
            checks.append({"id": "unexpected-info-check", "status": "INFO"})

            run_dir = tmp_path / "stateless-gap"
            run_dir.mkdir()
            _write_scenario(run_dir, "server-stateless", checks)
            rc_file = _write_exit_codes(run_dir, {"server-stateless": 0})
            res = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(run_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-stateless-gap",
                    "--expected-scenarios", "server-stateless",
                    "--exit-codes-file", str(rc_file),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res.returncode, 0)
            self.assertIn("sep-2575-http-server-header-mismatch-400", res.stderr)
            self.assertIn("unexpected INFO check ID(s): unexpected-info-check", res.stderr)

    def test_mrtr_receipt_contract_enforces_required_checks_and_rejects_unknown_scenario(self) -> None:
        with _fixture_dir() as tmp_path:
            fake_jar = tmp_path / "mcp-modern-boot35-starter-0.1.0.jar"
            fake_jar.write_bytes(b"PK\x03\x04synthetic-jar-bytes")

            multi_round_valid = [
                {"id": "sep-2322-multi-round-r1", "status": "SUCCESS"},
                {"id": "sep-2322-multi-round-r2", "status": "SUCCESS"},
                {"id": "sep-2322-multi-round-r3", "status": "SUCCESS"},
                {"id": "wire-schema-valid", "status": "SUCCESS"},
            ]
            tampered_valid = [
                {"id": "sep-2322-reject-tampered-state", "status": "SUCCESS"},
                {"id": "wire-schema-valid", "status": "SUCCESS"},
            ]

            # Positive control: multi-round + tampered-state valid receipts pass
            ok_dir = tmp_path / "mrtr-ok"
            ok_dir.mkdir()
            _write_scenario(ok_dir, "input-required-result-multi-round", multi_round_valid)
            _write_scenario(ok_dir, "input-required-result-tampered-state", tampered_valid)
            rc_ok = _write_exit_codes(
                ok_dir,
                {
                    "input-required-result-multi-round": 0,
                    "input-required-result-tampered-state": 0,
                },
            )
            res_ok = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(ok_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-mrtr-ok",
                    "--expected-scenarios", "input-required-result-multi-round,input-required-result-tampered-state",
                    "--exit-codes-file", str(rc_ok),
                ],
                capture_output=True,
                text=True,
            )
            self.assertEqual(res_ok.returncode, 0, msg=res_ok.stderr)
            self.assertIn("RECEIPT_VERIFY_OK", res_ok.stdout)

            # Negative 1: omitting sep-2322-multi-round-r2 must fail
            missing_r2_dir = tmp_path / "mrtr-missing-r2"
            missing_r2_dir.mkdir()
            _write_scenario(
                missing_r2_dir,
                "input-required-result-multi-round",
                [c for c in multi_round_valid if c["id"] != "sep-2322-multi-round-r2"],
            )
            rc_r2 = _write_exit_codes(missing_r2_dir, {"input-required-result-multi-round": 0})
            res_r2 = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(missing_r2_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-mrtr-missing-r2",
                    "--expected-scenarios", "input-required-result-multi-round",
                    "--exit-codes-file", str(rc_r2),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_r2.returncode, 0)
            self.assertIn("missing required passing check ID(s): sep-2322-multi-round-r2", res_r2.stderr)

            # Negative 2: omitting sep-2322-reject-tampered-state must fail
            missing_tamper_dir = tmp_path / "mrtr-missing-tamper"
            missing_tamper_dir.mkdir()
            _write_scenario(
                missing_tamper_dir,
                "input-required-result-tampered-state",
                [{"id": "wire-schema-valid", "status": "SUCCESS"}],
            )
            rc_tamper = _write_exit_codes(missing_tamper_dir, {"input-required-result-tampered-state": 0})
            res_tamper = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(missing_tamper_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-mrtr-missing-tamper",
                    "--expected-scenarios", "input-required-result-tampered-state",
                    "--exit-codes-file", str(rc_tamper),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_tamper.returncode, 0)
            self.assertIn("missing required passing check ID(s): sep-2322-reject-tampered-state", res_tamper.stderr)

            # Negative 3: unknown scenario with no required contract must fail
            unknown_dir = tmp_path / "mrtr-unknown"
            unknown_dir.mkdir()
            _write_scenario(unknown_dir, "nonexistent-scenario", [{"id": "wire-schema-valid", "status": "SUCCESS"}])
            rc_unknown = _write_exit_codes(unknown_dir, {"nonexistent-scenario": 0})
            res_unknown = subprocess.run(
                [
                    sys.executable, "-B",
                    str(VERIFIER_PATH),
                    "--run-dir", str(unknown_dir),
                    "--starter-jar", str(fake_jar),
                    "--runner-version", "0.2.0",
                    "--run-id", "test-unknown",
                    "--expected-scenarios", "nonexistent-scenario",
                    "--exit-codes-file", str(rc_unknown),
                ],
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(res_unknown.returncode, 0)
            self.assertIn("no required check contract defined", res_unknown.stderr)


class ReceiptEdgeTests(unittest.TestCase):
    def setUp(self) -> None:
        self.run_dir = self.enterContext(_fixture_dir())
        self.jar = self.run_dir / "starter.jar"
        self.jar.write_bytes(b"synthetic starter")
        self.checks = _valid_tools_list_checks()

    def rejected(self, diagnostic, expected=("tools-list",), *, raw=None):
        if __package__:
            from . import verify_conformance_results as verifier
        else:
            import verify_conformance_results as verifier

        _write_scenario(self.run_dir, "tools-list", self.checks)
        if raw is not None:
            next(self.run_dir.glob("server-tools-list-*/checks.json")).write_bytes(raw)
        ok, errors, receipt = verifier.verify_run(
            self.run_dir, self.jar, "0.2.0", "2026-07-28", "edge",
            list(expected), dict.fromkeys(expected, 0),
        )
        self.assertFalse(ok)
        self.assertEqual(receipt["verdict"], "FAIL")
        self.assertIn(diagnostic, "\n".join(errors))
        self.assertEqual(receipt["errors"], errors)
        return receipt

    def test_malformed_json_cannot_hide_failure(self):
        valid = json.dumps(self.checks).encode()
        for raw in (b'[', b'\xff', valid + b'{}',
                    valid.replace(b'"SUCCESS"', b'"FAILURE", "status": "SUCCESS"', 1),
                    valid.replace(b'"id":', b'"extra": NaN, "id":', 1)):
            with self.subTest(raw=raw):
                receipt = self.rejected("invalid JSON in checks.json", raw=raw)
                self.assertEqual(receipt["verified_scenario_count"], 0)

    def test_duplicate_exit_code_cannot_mask_runner_failure(self):
        _write_scenario(self.run_dir, "tools-list", self.checks)
        codes = self.run_dir / "codes.json"
        codes.write_text('{"tools-list":1,"tools-list":0}', encoding="utf-8")
        result = subprocess.run([
            sys.executable, "-B", str(VERIFIER_PATH), "--run-dir", str(self.run_dir),
            "--starter-jar", str(self.jar), "--runner-version", "0.2.0", "--run-id", "edge",
            "--expected-scenarios", "tools-list", "--exit-codes-file", str(codes),
        ], capture_output=True, text=True)
        self.assertEqual(result.returncode, 1)
        self.assertIn("invalid exit-codes-file: duplicate JSON object key", result.stderr)

    def test_partial_failure_preserves_both_counts(self):
        self.checks.append({"id": "extra", "status": "FAILURE"})
        receipt = self.rejected("1 failed check(s): extra")
        self.assertEqual(receipt["totals"]["passed"], 4)
        self.assertEqual(receipt["totals"]["failed"], 1)
        self.assertEqual(receipt["scenarios"]["tools-list"]["verdict"], "FAIL")

    def test_required_fields_even_on_extra_checks(self):
        for item, diagnostic in ((None, "not an object"), ({"id": "extra"}, "unknown status"),
                                 ({"status": "SUCCESS"}, "missing non-empty id"),
                                 ({"id": "  ", "status": "SUCCESS"}, "missing non-empty id")):
            with self.subTest(item=item):
                self.checks = _valid_tools_list_checks() + [item]
                self.rejected(diagnostic)

    def test_zero_checks_and_zero_successes_are_rejected(self):
        for raw in (b'[]', b'{}', b'null'):
            with self.subTest(raw=raw):
                self.rejected("must be a non-empty JSON array", raw=raw)
        self.checks = [{"id": "tools-list", "status": "SKIPPED"}]
        self.rejected("0 passed checks")

    def test_tampered_success_cannot_replace_required_check(self):
        self.checks[1]["id"] = "tools-list"
        receipt = self.rejected("missing required passing check ID(s): tools-name-format")
        self.assertEqual(receipt["totals"]["passed"], 4)

    def test_malformed_status_returns_failed_receipt(self):
        self.checks.append({"id": "extra", "status": ["SUCCESS"]})
        self.rejected("unknown status")

    def test_empty_scenario_selection_cannot_pass(self):
        self.rejected("at least one expected scenario", ())

    def test_missing_scenario_even_with_zero_exit_code(self):
        receipt = self.rejected("[tools-call-image] missing scenario output directory",
                                ("tools-list", "tools-call-image"))
        self.assertEqual(receipt["verified_scenario_count"], 1)
        self.assertEqual(receipt["scenarios"]["tools-call-image"]["verdict"], "FAIL")

    def test_extra_warning_invalidates_complete_successes(self):
        self.checks.append({"id": "extra", "status": "WARNING"})
        receipt = self.rejected("1 warning check(s) not allowed")
        self.assertEqual(receipt["totals"]["warnings"], 1)

    def test_skip_allowlist_is_scenario_specific(self):
        self.checks.append({"id": "sep-2575-server-sends-subscription-ack", "status": "SKIPPED"})
        receipt = self.rejected("unexpected SKIPPED check ID(s): sep-2575-server-sends-subscription-ack")
        self.assertEqual(receipt["totals"]["skipped"], 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
