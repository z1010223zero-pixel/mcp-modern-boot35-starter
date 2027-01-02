#!/usr/bin/env python3
"""Strict verifier for official @modelcontextprotocol/conformance raw checks.json receipts."""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from collections import Counter
from pathlib import Path

# Exact required passing check IDs (and minimum occurrence count) for the fixed
# loopback fixture on @modelcontextprotocol/conformance@0.2.0 (--spec-version 2026-07-28).
REQUIRED_CHECK_COUNTS_BY_SCENARIO: dict[str, dict[str, int]] = {
    "server-stateless": {
        "sep-2575-request-meta-invalid-missing-meta": 1,
        "sep-2575-http-server-meta-invalid-400": 3,
        "sep-2575-request-meta-invalid-missing-protocol-version": 1,
        "sep-2575-request-meta-invalid-missing-client-capabilities": 1,
        "sep-2575-request-meta-client-info-optional": 1,
        "sep-2575-server-implements-discover": 1,
        "sep-2575-server-identifies-in-result-meta": 1,
        "sep-2575-server-declares-prompts-in-discover": 1,
        "sep-2575-discover-capabilities-match-handlers": 1,
        "sep-2575-server-unsupported-version-error": 1,
        "sep-2575-http-server-unsupported-version-400": 1,
        "sep-2575-http-server-header-mismatch-400": 1,
        "sep-2575-server-rejects-undeclared-capability": 1,
        "sep-2575-missing-capability-http-400": 1,
        "sep-2575-http-server-method-not-found-404-initialize": 1,
        "sep-2575-http-server-method-not-found-404-ping": 1,
        "sep-2575-http-server-method-not-found-404-logging-setlevel": 1,
        "sep-2575-http-server-method-not-found-404-resources-subscribe": 1,
        "sep-2575-http-server-method-not-found-404-resources-unsubscribe": 1,
        "sep-2575-http-server-method-not-found-404": 1,
        "sep-2575-http-server-no-independent-requests-on-stream": 1,
        "sep-2575-server-no-log-without-loglevel": 1,
        "sep-2575-http-server-error-jsonrpc-id": 1,
    },
    "tools-list": {
        "tools-list": 1,
        "tools-name-format": 1,
        "tools-list-deterministic-order": 1,
        "wire-schema-valid": 1,
    },
    "tools-call-simple-text": {
        "tools-call-simple-text": 1,
        "wire-schema-valid": 1,
    },
    "tools-call-image": {
        "tools-call-image": 1,
        "wire-schema-valid": 1,
    },
    "tools-call-audio": {
        "tools-call-audio": 1,
        "wire-schema-valid": 1,
    },
    "tools-call-embedded-resource": {
        "tools-call-embedded-resource": 1,
        "wire-schema-valid": 1,
    },
    "tools-call-mixed-content": {
        "tools-call-mixed-content": 1,
        "wire-schema-valid": 1,
    },
    "tools-call-error": {
        "tools-call-error": 1,
        "wire-schema-valid": 1,
    },
    "tools-call-with-progress": {
        "tools-call-with-progress": 1,
        "wire-schema-valid": 1,
    },
    "server-sse-multiple-streams": {
        "server-accepts-multiple-post-streams": 1,
    },
    "dns-rebinding-protection": {
        "localhost-host-rebinding-rejected": 1,
        "localhost-host-valid-accepted": 1,
    },
    "input-required-result-basic-elicitation": {
        "sep-2322-elicitation-incomplete": 1,
        "sep-2322-elicitation-complete": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-basic-sampling": {
        "sep-2322-sampling-incomplete": 1,
        "sep-2322-sampling-complete": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-basic-list-roots": {
        "sep-2322-list-roots-incomplete": 1,
        "sep-2322-list-roots-complete": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-request-state": {
        "sep-2322-request-state-incomplete": 1,
        "sep-2322-request-state-complete": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-multiple-input-requests": {
        "sep-2322-multiple-inputs-incomplete": 1,
        "sep-2322-multiple-inputs-complete": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-multi-round": {
        "sep-2322-multi-round-r1": 1,
        "sep-2322-multi-round-r2": 1,
        "sep-2322-multi-round-r3": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-missing-input-response": {
        "sep-2322-missing-response-rerequests": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-result-type": {
        "sep-2322-result-type-included": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-unsupported-methods": {
        "sep-2322-not-on-unsupported-requests": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-tampered-state": {
        "sep-2322-reject-tampered-state": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-capability-check": {
        "sep-2322-respect-client-capabilities": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-ignore-extra-params": {
        "sep-2322-ignore-unexpected-params": 1,
        "wire-schema-valid": 1,
    },
    "input-required-result-validate-input": {
        "sep-2322-validate-input-responses": 1,
        "sep-2322-error-on-protocol-error": 1,
        "wire-schema-valid": 1,
    },
}

# Explicit allowlist of SKIPPED check IDs (only subscription checks on this tools-focused fixture).
ALLOWED_SKIPPED_BY_SCENARIO: dict[str, set[str]] = {
    "server-stateless": {
        "sep-2575-server-sends-subscription-ack",
        "sep-2575-server-tags-subscription-id",
        "sep-2575-server-honors-notification-filter",
        "sep-2575-server-sends-prompts-list-changed-on-subscription",
        "sep-2575-server-sends-tools-list-changed-on-subscription",
    },
}

# Explicit allowlist of INFO check IDs (JSON response note on optional SSE streams).
ALLOWED_INFO_BY_SCENARIO: dict[str, set[str]] = {
    "server-sse-multiple-streams": {
        "server-sse-streams-functional",
    },
}

KNOWN_STATUSES = {"SUCCESS", "FAILURE", "WARNING", "SKIPPED", "INFO"}


def _read_json(path: Path):
    def unique_object(pairs):
        obj = {}
        for key, value in pairs:
            if key in obj:
                raise ValueError("duplicate JSON object key")
            obj[key] = value
        return obj

    def reject_constant(_):
        raise ValueError("non-finite JSON number")

    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_object,
                      parse_constant=reject_constant)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def verify_run(
    run_dir: Path,
    starter_jar: Path,
    runner_version: str,
    spec_version: str,
    run_id: str,
    expected_scenarios: list[str],
    exit_codes: dict[str, int],
) -> tuple[bool, list[str], dict]:
    errors: list[str] = []
    if not run_dir.is_dir():
        return False, [f"run-dir does not exist or is not a directory: {run_dir}"], {}
    if not starter_jar.is_file() or starter_jar.stat().st_size == 0:
        return False, [f"starter-jar missing or empty: {starter_jar}"], {}

    jar_sha256 = sha256_file(starter_jar)
    scenario_summaries: dict[str, dict] = {}
    totals = {"passed": 0, "failed": 0, "warnings": 0, "skipped": 0, "info": 0}
    runner_nonzero_count = 0
    if not expected_scenarios:
        errors.append("at least one expected scenario is required")

    for scenario in expected_scenarios:
        scenario_errors: list[str] = []
        raw_rc = exit_codes.get(scenario)
        if raw_rc is None or isinstance(raw_rc, bool) or not isinstance(raw_rc, int):
            scenario_errors.append(f"[{scenario}] missing or non-integer runner exit code")
            runner_exit_code = None
            runner_nonzero_count += 1
        else:
            runner_exit_code = raw_rc
            if runner_exit_code != 0:
                scenario_errors.append(f"[{scenario}] conformance runner exited non-zero: rc={runner_exit_code}")
                runner_nonzero_count += 1

        matches = sorted(
            p for p in run_dir.iterdir()
            if p.is_dir() and p.name.startswith(f"server-{scenario}-")
        )
        if len(matches) == 0:
            scenario_errors.append(f"[{scenario}] missing scenario output directory under {run_dir}")
            errors.extend(scenario_errors)
            scenario_summaries[scenario] = {
                "dir": None,
                "checks_file": None,
                "runner_exit_code": runner_exit_code,
                "passed": 0,
                "failed": 0,
                "warnings": 0,
                "skipped": 0,
                "info": 0,
                "verdict": "FAIL",
                "errors": scenario_errors,
            }
            continue
        if len(matches) > 1:
            scenario_errors.append(
                f"[{scenario}] expected exactly 1 output directory, found {len(matches)}: "
                + ", ".join(m.name for m in matches)
            )
            errors.extend(scenario_errors)
            scenario_summaries[scenario] = {
                "dir": None,
                "checks_file": None,
                "runner_exit_code": runner_exit_code,
                "passed": 0,
                "failed": 0,
                "warnings": 0,
                "skipped": 0,
                "info": 0,
                "verdict": "FAIL",
                "errors": scenario_errors,
            }
            continue

        scenario_dir = matches[0]
        checks_file = scenario_dir / "checks.json"
        if not checks_file.is_file():
            scenario_errors.append(f"[{scenario}] missing raw checks.json in {scenario_dir.name}")
            errors.extend(scenario_errors)
            scenario_summaries[scenario] = {
                "dir": scenario_dir.name,
                "checks_file": None,
                "runner_exit_code": runner_exit_code,
                "passed": 0,
                "failed": 0,
                "warnings": 0,
                "skipped": 0,
                "info": 0,
                "verdict": "FAIL",
                "errors": scenario_errors,
            }
            continue

        try:
            checks = _read_json(checks_file)
        except Exception as exc:
            scenario_errors.append(f"[{scenario}] invalid JSON in checks.json: {exc}")
            errors.extend(scenario_errors)
            scenario_summaries[scenario] = {
                "dir": scenario_dir.name,
                "checks_file": f"{scenario_dir.name}/checks.json",
                "runner_exit_code": runner_exit_code,
                "passed": 0,
                "failed": 0,
                "warnings": 0,
                "skipped": 0,
                "info": 0,
                "verdict": "FAIL",
                "errors": scenario_errors,
            }
            continue

        if not isinstance(checks, list) or len(checks) == 0:
            scenario_errors.append(f"[{scenario}] checks.json must be a non-empty JSON array")
            errors.extend(scenario_errors)
            scenario_summaries[scenario] = {
                "dir": scenario_dir.name,
                "checks_file": f"{scenario_dir.name}/checks.json",
                "runner_exit_code": runner_exit_code,
                "passed": 0,
                "failed": 0,
                "warnings": 0,
                "skipped": 0,
                "info": 0,
                "verdict": "FAIL",
                "errors": scenario_errors,
            }
            continue

        counts = {"passed": 0, "failed": 0, "warnings": 0, "skipped": 0, "info": 0}
        passed_counts: Counter[str] = Counter()
        failed_ids: list[str] = []
        skipped_ids: set[str] = set()
        info_ids: set[str] = set()

        for idx, item in enumerate(checks):
            if not isinstance(item, dict):
                scenario_errors.append(f"[{scenario}] check[{idx}] is not an object")
                continue
            check_id = item.get("id")
            status = item.get("status")
            if not isinstance(check_id, str) or not check_id.strip():
                scenario_errors.append(f"[{scenario}] check[{idx}] missing non-empty id")
                continue
            if not isinstance(status, str) or status not in KNOWN_STATUSES:
                scenario_errors.append(f"[{scenario}] check[{idx}] has unknown status")
                continue

            if status == "SUCCESS":
                counts["passed"] += 1
                passed_counts[check_id] += 1
            elif status == "FAILURE":
                counts["failed"] += 1
                failed_ids.append(check_id)
            elif status == "WARNING":
                counts["warnings"] += 1
            elif status == "SKIPPED":
                counts["skipped"] += 1
                skipped_ids.add(check_id)
            elif status == "INFO":
                counts["info"] += 1
                info_ids.add(check_id)

        if counts["failed"] > 0:
            scenario_errors.append(f"[{scenario}] {counts['failed']} failed check(s): {', '.join(failed_ids)}")
        if counts["warnings"] > 0:
            scenario_errors.append(f"[{scenario}] {counts['warnings']} warning check(s) not allowed")
        if counts["passed"] == 0:
            scenario_errors.append(
                f"[{scenario}] 0 passed checks (all-skipped/info-only receipt rejected: "
                f"skipped={counts['skipped']}, info={counts['info']})"
            )

        if scenario not in REQUIRED_CHECK_COUNTS_BY_SCENARIO:
            scenario_errors.append(
                f"[{scenario}] no required check contract defined in REQUIRED_CHECK_COUNTS_BY_SCENARIO"
            )
            required_counts: dict[str, int] = {}
        else:
            required_counts = REQUIRED_CHECK_COUNTS_BY_SCENARIO[scenario]
        missing_required: list[str] = []
        for req_id, min_count in sorted(required_counts.items()):
            actual_count = passed_counts.get(req_id, 0)
            if actual_count < min_count:
                if min_count == 1:
                    missing_required.append(req_id)
                else:
                    missing_required.append(f"{req_id} (expected>={min_count}, actual={actual_count})")
        if missing_required:
            scenario_errors.append(
                f"[{scenario}] missing required passing check ID(s): {', '.join(missing_required)}"
            )

        allowed_skipped = ALLOWED_SKIPPED_BY_SCENARIO.get(scenario, set())
        unexpected_skipped = sorted(skipped_ids - allowed_skipped)
        if unexpected_skipped:
            scenario_errors.append(
                f"[{scenario}] unexpected SKIPPED check ID(s): {', '.join(unexpected_skipped)}"
            )

        allowed_info = ALLOWED_INFO_BY_SCENARIO.get(scenario, set())
        unexpected_info = sorted(info_ids - allowed_info)
        if unexpected_info:
            scenario_errors.append(
                f"[{scenario}] unexpected INFO check ID(s): {', '.join(unexpected_info)}"
            )

        for k in totals:
            totals[k] += counts[k]

        errors.extend(scenario_errors)
        scenario_summaries[scenario] = {
            "dir": scenario_dir.name,
            "checks_file": f"{scenario_dir.name}/checks.json",
            "runner_exit_code": runner_exit_code,
            "passed": counts["passed"],
            "failed": counts["failed"],
            "warnings": counts["warnings"],
            "skipped": counts["skipped"],
            "info": counts["info"],
            "verdict": "PASS" if not scenario_errors else "FAIL",
            "errors": scenario_errors,
        }

    verified_pass_count = sum(1 for s in scenario_summaries.values() if s["verdict"] == "PASS")
    ok = len(errors) == 0 and verified_pass_count == len(expected_scenarios)
    receipt = {
        "run_id": run_id,
        "runner": f"@modelcontextprotocol/conformance@{runner_version}",
        "spec_version": spec_version,
        "starter_jar_name": starter_jar.name,
        "starter_jar_sha256": jar_sha256,
        "expected_scenario_count": len(expected_scenarios),
        "verified_scenario_count": verified_pass_count,
        "runner_nonzero_scenario_count": runner_nonzero_count,
        "totals": totals,
        "scenarios": scenario_summaries,
        "verdict": "PASS" if ok else "FAIL",
        "errors": errors,
    }
    return ok, errors, receipt


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify official MCP conformance checks.json receipts.")
    parser.add_argument("--run-dir", required=True, type=Path)
    parser.add_argument("--starter-jar", required=True, type=Path)
    parser.add_argument("--runner-version", required=True)
    parser.add_argument("--spec-version", default="2026-07-28")
    parser.add_argument("--run-id", required=True)
    parser.add_argument("--expected-scenarios", required=True, help="Comma-separated scenario names")
    parser.add_argument(
        "--exit-codes-file",
        required=True,
        type=Path,
        help="JSON file mapping each expected scenario name to its integer runner process exit code",
    )
    args = parser.parse_args()

    if not args.exit_codes_file.is_file():
        print(f"RECEIPT_VERIFY_FAIL: missing exit-codes-file: {args.exit_codes_file}", file=sys.stderr)
        return 1
    try:
        exit_codes = _read_json(args.exit_codes_file)
        if not isinstance(exit_codes, dict):
            raise ValueError("exit-codes-file must contain a JSON object")
    except Exception as exc:
        print(f"RECEIPT_VERIFY_FAIL: invalid exit-codes-file: {exc}", file=sys.stderr)
        return 1

    expected = [s.strip() for s in args.expected_scenarios.split(",") if s.strip()]
    ok, errors, receipt = verify_run(
        run_dir=args.run_dir,
        starter_jar=args.starter_jar,
        runner_version=args.runner_version,
        spec_version=args.spec_version,
        run_id=args.run_id,
        expected_scenarios=expected,
        exit_codes=exit_codes,
    )

    if args.run_dir.is_dir():
        receipt_path = args.run_dir / "conformance-receipt.json"
        receipt_path.write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    if not ok:
        for err in errors:
            print(f"RECEIPT_VERIFY_FAIL: {err}", file=sys.stderr)
        return 1

    t = receipt["totals"]
    print(
        f"RECEIPT_VERIFY_OK: scenarios={receipt['verified_scenario_count']}/{receipt['expected_scenario_count']} "
        f"passed={t['passed']} failed={t['failed']} warnings={t['warnings']} skipped={t['skipped']} info={t['info']} "
        f"starter_jar={receipt['starter_jar_name']} sha256={receipt['starter_jar_sha256'][:16]}... "
        f"receipt={args.run_dir / 'conformance-receipt.json'}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
