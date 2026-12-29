#!/usr/bin/env python3
"""Strict verifier for official @modelcontextprotocol/conformance raw checks.json receipts."""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path

REQUIRED_CHECKS_BY_SCENARIO: dict[str, set[str]] = {
    "server-stateless": {
        "sep-2575-server-implements-discover",
        "sep-2575-server-rejects-undeclared-capability",
        "sep-2575-missing-capability-http-400",
        "sep-2575-http-server-no-independent-requests-on-stream",
        "sep-2575-server-no-log-without-loglevel",
        "sep-2575-http-server-error-jsonrpc-id",
    },
    "tools-list": {"tools-list", "wire-schema-valid"},
    "tools-call-simple-text": {"tools-call-simple-text", "wire-schema-valid"},
    "tools-call-image": {"tools-call-image", "wire-schema-valid"},
    "tools-call-audio": {"tools-call-audio", "wire-schema-valid"},
    "tools-call-embedded-resource": {"tools-call-embedded-resource", "wire-schema-valid"},
    "tools-call-mixed-content": {"tools-call-mixed-content", "wire-schema-valid"},
    "tools-call-error": {"tools-call-error", "wire-schema-valid"},
    "tools-call-with-progress": {"tools-call-with-progress", "wire-schema-valid"},
    "server-sse-multiple-streams": {"server-accepts-multiple-post-streams"},
    "dns-rebinding-protection": {
        "localhost-host-rebinding-rejected",
        "localhost-host-valid-accepted",
    },
}

KNOWN_STATUSES = {"SUCCESS", "FAILURE", "WARNING", "SKIPPED", "INFO"}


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
) -> tuple[bool, list[str], dict]:
    errors: list[str] = []
    if not run_dir.is_dir():
        return False, [f"run-dir does not exist or is not a directory: {run_dir}"], {}
    if not starter_jar.is_file() or starter_jar.stat().st_size == 0:
        return False, [f"starter-jar missing or empty: {starter_jar}"], {}

    jar_sha256 = sha256_file(starter_jar)
    scenario_summaries: dict[str, dict] = {}
    totals = {"passed": 0, "failed": 0, "warnings": 0, "skipped": 0, "info": 0}

    for scenario in expected_scenarios:
        matches = sorted(
            p for p in run_dir.iterdir()
            if p.is_dir() and p.name.startswith(f"server-{scenario}-")
        )
        if len(matches) == 0:
            errors.append(f"[{scenario}] missing scenario output directory under {run_dir}")
            continue
        if len(matches) > 1:
            errors.append(
                f"[{scenario}] expected exactly 1 output directory, found {len(matches)}: "
                + ", ".join(m.name for m in matches)
            )
            continue

        scenario_dir = matches[0]
        checks_file = scenario_dir / "checks.json"
        if not checks_file.is_file():
            errors.append(f"[{scenario}] missing raw checks.json in {scenario_dir.name}")
            continue

        try:
            checks = json.loads(checks_file.read_text(encoding="utf-8"))
        except Exception as exc:
            errors.append(f"[{scenario}] invalid JSON in checks.json: {exc}")
            continue

        if not isinstance(checks, list) or len(checks) == 0:
            errors.append(f"[{scenario}] checks.json must be a non-empty JSON array")
            continue

        counts = {"passed": 0, "failed": 0, "warnings": 0, "skipped": 0, "info": 0}
        passed_ids: set[str] = set()
        failed_ids: list[str] = []

        for idx, item in enumerate(checks):
            if not isinstance(item, dict):
                errors.append(f"[{scenario}] check[{idx}] is not an object")
                continue
            check_id = item.get("id")
            status = item.get("status")
            if not isinstance(check_id, str) or not check_id:
                errors.append(f"[{scenario}] check[{idx}] missing non-empty id")
                continue
            if status not in KNOWN_STATUSES:
                errors.append(f"[{scenario}] check '{check_id}' has unknown status '{status}'")
                continue

            if status == "SUCCESS":
                counts["passed"] += 1
                passed_ids.add(check_id)
            elif status == "FAILURE":
                counts["failed"] += 1
                failed_ids.append(check_id)
            elif status == "WARNING":
                counts["warnings"] += 1
            elif status == "SKIPPED":
                counts["skipped"] += 1
            elif status == "INFO":
                counts["info"] += 1

        if counts["failed"] > 0:
            errors.append(f"[{scenario}] {counts['failed']} failed check(s): {', '.join(failed_ids)}")
        if counts["warnings"] > 0:
            errors.append(f"[{scenario}] {counts['warnings']} warning check(s) not allowed")
        if counts["passed"] == 0:
            errors.append(
                f"[{scenario}] 0 passed checks (all-skipped/info-only receipt rejected: "
                f"skipped={counts['skipped']}, info={counts['info']})"
            )

        required_ids = REQUIRED_CHECKS_BY_SCENARIO.get(scenario, set())
        missing_required = sorted(required_ids - passed_ids)
        if missing_required:
            errors.append(
                f"[{scenario}] missing required passing check ID(s): {', '.join(missing_required)}"
            )

        for k in totals:
            totals[k] += counts[k]

        scenario_summaries[scenario] = {
            "dir": scenario_dir.name,
            "checks_file": f"{scenario_dir.name}/checks.json",
            "passed": counts["passed"],
            "failed": counts["failed"],
            "warnings": counts["warnings"],
            "skipped": counts["skipped"],
            "info": counts["info"],
            "verdict": "PASS" if (counts["failed"] == 0 and counts["warnings"] == 0 and counts["passed"] > 0 and not missing_required) else "FAIL",
        }

    ok = len(errors) == 0 and len(scenario_summaries) == len(expected_scenarios)
    receipt = {
        "run_id": run_id,
        "runner": f"@modelcontextprotocol/conformance@{runner_version}",
        "spec_version": spec_version,
        "starter_jar_name": starter_jar.name,
        "starter_jar_sha256": jar_sha256,
        "expected_scenario_count": len(expected_scenarios),
        "verified_scenario_count": len(scenario_summaries),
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
    args = parser.parse_args()

    expected = [s.strip() for s in args.expected_scenarios.split(",") if s.strip()]
    ok, errors, receipt = verify_run(
        run_dir=args.run_dir,
        starter_jar=args.starter_jar,
        runner_version=args.runner_version,
        spec_version=args.spec_version,
        run_id=args.run_id,
        expected_scenarios=expected,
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
