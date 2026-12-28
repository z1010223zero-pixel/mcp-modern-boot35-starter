#!/usr/bin/env python3
"""
Strict Maven dependency:tree GAV version verifier for Spring Boot 3.5.16 BOM integrity (DOT-007).

Parses each resolved Maven tree line into exact colon-delimited GAV fields
(groupId:artifactId:packaging:[classifier:]version:scope) instead of substring matching,
so adjacent versions (10.1.550), prerelease suffixes (10.1.55-RC1), patch suffixes (10.1.55.1),
or groupId/artifactId prefix collisions are strictly rejected.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path
from typing import Dict, List, Optional, Tuple

EXPECTED_BOOT_3516_VERSIONS: Dict[Tuple[str, str], str] = {
    ("org.apache.tomcat.embed", "tomcat-embed-core"): "10.1.55",
    ("org.springframework", "spring-webmvc"): "6.2.19",
    ("org.springframework.security", "spring-security-core"): "6.5.11",
    ("io.projectreactor", "reactor-core"): "3.7.19",
    ("com.fasterxml.jackson.core", "jackson-databind"): "2.21.4",
}

TREE_PREFIX_RE = re.compile(r"^(?:\[INFO\]\s*)?(?:[|+\-\\\s]+)?")


def parse_resolved_gav(line: str) -> Optional[Tuple[str, str, str]]:
    """
    Parse a single `mvn dependency:tree` line into (groupId, artifactId, version).
    Returns None for non-dependency lines or omitted/conflict annotations.
    """
    raw = line.strip()
    if not raw:
        return None
    cleaned = TREE_PREFIX_RE.sub("", raw).strip()
    if not cleaned:
        return None

    # Ignore Maven verbose omitted/conflict lines like "(group:art:jar:ver:scope - omitted for ...)"
    if cleaned.startswith("(") or " - omitted " in cleaned:
        return None

    # Strip optional trailing whitespace annotations (e.g. " (optional)")
    coord = cleaned.split()[0]
    parts = coord.split(":")
    # Standard Maven dependency:tree formats:
    # - 4 parts (root): groupId:artifactId:packaging:version
    # - 5 parts:        groupId:artifactId:packaging:version:scope
    # - 6 parts:        groupId:artifactId:packaging:classifier:version:scope
    if len(parts) == 4:
        group_id, artifact_id, _packaging, version = parts
    elif len(parts) == 5:
        group_id, artifact_id, _packaging, version, _scope = parts
    elif len(parts) == 6:
        group_id, artifact_id, _packaging, _classifier, version, _scope = parts
    else:
        return None

    if not group_id or not artifact_id or not version:
        return None
    return (group_id, artifact_id, version)


def verify_tree_text(
    tree_text: str,
    expected: Dict[Tuple[str, str], str] = EXPECTED_BOOT_3516_VERSIONS,
) -> List[str]:
    """Return a list of violation messages (empty list means exact match)."""
    resolved: Dict[Tuple[str, str], List[str]] = {}
    for line in tree_text.splitlines():
        parsed = parse_resolved_gav(line)
        if parsed is None:
            continue
        group_id, artifact_id, version = parsed
        key = (group_id, artifact_id)
        if key in expected:
            versions = resolved.setdefault(key, [])
            if version not in versions:
                versions.append(version)

    errors: List[str] = []
    for key, exp_ver in expected.items():
        found = resolved.get(key, [])
        gav_label = f"{key[0]}:{key[1]}"
        if not found:
            errors.append(f"MISSING {gav_label}: expected exact version {exp_ver}")
        elif found != [exp_ver]:
            errors.append(
                f"MISMATCH {gav_label}: expected exact version [{exp_ver}], found {found}"
            )
    return errors


def run_self_test() -> None:
    valid_tree = "\n".join(
        [
            "com.example.poc:demo:jar:0.0.1-SNAPSHOT",
            "+- org.apache.tomcat.embed:tomcat-embed-core:jar:10.1.55:compile",
            "|  +- org.springframework:spring-webmvc:jar:6.2.19:compile",
            "+- org.springframework.security:spring-security-core:jar:6.5.11:compile",
            "+- io.projectreactor:reactor-core:jar:3.7.19:compile",
            "\\- com.fasterxml.jackson.core:jackson-databind:jar:2.21.4:compile",
        ]
    )
    assert verify_tree_text(valid_tree) == [], "Valid tree must pass"

    # Negative 1: adjacent version (10.1.550 instead of 10.1.55)
    adjacent = valid_tree.replace(":10.1.55:", ":10.1.550:")
    errs = verify_tree_text(adjacent)
    assert errs and "10.1.550" in errs[0], f"Adjacent version must fail, got {errs}"

    # Negative 2: prerelease suffix (10.1.55-RC1 instead of 10.1.55)
    prerelease = valid_tree.replace(":10.1.55:", ":10.1.55-RC1:")
    errs = verify_tree_text(prerelease)
    assert errs and "10.1.55-RC1" in errs[0], f"Prerelease version must fail, got {errs}"

    # Negative 3: patch suffix (3.7.19.1 instead of 3.7.19)
    patch_suffix = valid_tree.replace(":3.7.19:", ":3.7.19.1:")
    errs = verify_tree_text(patch_suffix)
    assert errs and "3.7.19.1" in errs[0], f"Patch suffix version must fail, got {errs}"

    # Negative 4: groupId prefix collision
    prefix_collision = valid_tree.replace(
        "org.apache.tomcat.embed:tomcat-embed-core:jar:10.1.55:compile",
        "fake.org.apache.tomcat.embed:tomcat-embed-core:jar:10.1.55:compile",
    )
    errs = verify_tree_text(prefix_collision)
    assert errs and "MISSING" in errs[0], f"GroupId prefix collision must fail, got {errs}"

    # Negative 5: missing artifact
    missing_one = "\n".join(
        line for line in valid_tree.splitlines() if "jackson-databind" not in line
    )
    errs = verify_tree_text(missing_one)
    assert errs and "MISSING" in errs[0], f"Missing artifact must fail, got {errs}"

    print("SELF_TEST_OK (1 positive + 5 negative GAV boundary cases passed)")


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Verify exact resolved Spring Boot 3.5.16 BOM versions in mvn dependency:tree output."
    )
    parser.add_argument(
        "tree_file",
        nargs="?",
        help="Path to mvn dependency:tree output file.",
    )
    parser.add_argument(
        "--self-test",
        action="store_true",
        help="Run built-in positive and negative GAV verification self-tests.",
    )
    args = parser.parse_args()

    if args.self_test:
        run_self_test()
        if not args.tree_file:
            return 0

    if not args.tree_file:
        parser.error("Provide tree_file or --self-test")

    path = Path(args.tree_file)
    if not path.is_file():
        print(f"ERROR: dependency tree file not found: {path}", file=sys.stderr)
        return 2

    errors = verify_tree_text(path.read_text(encoding="utf-8"))
    if errors:
        for err in errors:
            print(f"BOM_VERIFY_FAIL: {err}", file=sys.stderr)
        return 1

    print(
        f"BOM_VERIFY_OK ({path.name}): exact resolved versions verified for "
        f"{len(EXPECTED_BOOT_3516_VERSIONS)} Boot 3.5.16 core artifacts"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
