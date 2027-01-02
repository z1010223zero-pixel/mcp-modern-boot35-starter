#!/usr/bin/env python3
"""
Strict Maven dependency:tree resolved-GAV verifier for the 5 core Spring Boot 3.5.16
managed artifacts (DOT-007).

Parses each resolved Maven tree line into exact colon-delimited GAV fields
(groupId:artifactId:packaging:[classifier:]version:scope) instead of substring matching:
- Requires each of the 5 core Boot 3.5.16 artifacts to be present as a regular unclassified
  JAR (packaging == "jar", classifier == "") on the production classpath (scope in
  {"compile", "runtime"}) with the exact expected version.
- Rejects adjacent versions (10.1.550), prerelease suffixes (10.1.55-RC1), patch suffixes
  (3.7.19.1), groupId/artifactId prefix collisions, test-only/classifier-only/non-jar-only
  substitutes, and conflicting versions on the same groupId:artifactId.
- Allows legal coexistence of the main unclassified production JAR alongside a same-version
  classified artifact (for example, `tests` or platform classifiers like `linux-x86_64`).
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

PRODUCTION_SCOPES = frozenset({"compile", "runtime"})
GROUP_VERSIONS = {"org.springframework.boot": "3.5.16", "io.modelcontextprotocol.sdk": "2.2.1"}
TREE_PREFIX_RE = re.compile(r"^(?:\[INFO\]\s*)?(?:\|\s+)*(?:[+\\]-\s+)?")
TREE_BRANCH_RE = re.compile(r"^(?:\[INFO\]\s*)?(?:\|\s+)*[+\\]-\s+")
ANNOTATIONS_RE = re.compile(r"(?: \((?:optional|(?:version|scope) managed from [^()]+)\))+$")
SCOPES = PRODUCTION_SCOPES | {"test", "provided", "system", "import"}


def _coordinate(line: str) -> str:
    return TREE_PREFIX_RE.sub("", line.removeprefix("\ufeff").strip()).strip()

ResolvedGav = Tuple[str, str, str, str, str, str]
# (group_id, artifact_id, packaging, classifier, version, scope)


def parse_resolved_gav(line: str) -> Optional[ResolvedGav]:
    """
    Parse a single `mvn dependency:tree` line into
    (groupId, artifactId, packaging, classifier, version, scope).
    Returns None for non-dependency lines or omitted/conflict annotations.
    """
    cleaned = _coordinate(line)
    if not cleaned:
        return None

    # Ignore Maven verbose omitted/conflict lines like "(group:art:jar:ver:scope - omitted for ...)"
    if cleaned.startswith("("):
        return None

    # Strip optional trailing whitespace annotations (e.g. " (optional)")
    coord = ANNOTATIONS_RE.sub("", cleaned)
    if re.search(r"\s", coord):
        return None
    parts = coord.split(":")
    if not all(parts) or (len(parts) > 4 and parts[-1] not in SCOPES):
        return None
    # Standard Maven dependency:tree formats:
    # - 4 parts (root): groupId:artifactId:packaging:version
    # - 5 parts:        groupId:artifactId:packaging:version:scope
    # - 6 parts:        groupId:artifactId:packaging:classifier:version:scope
    if len(parts) == 4:
        if TREE_BRANCH_RE.match(line.removeprefix("\ufeff").strip()):
            return None
        group_id, artifact_id, packaging, version = parts
        classifier = ""
        scope = ""
    elif len(parts) == 5:
        group_id, artifact_id, packaging, version, scope = parts
        classifier = ""
    elif len(parts) == 6:
        group_id, artifact_id, packaging, classifier, version, scope = parts
    else:
        return None

    return (group_id, artifact_id, packaging, classifier, version, scope)


def verify_tree_text(
    tree_text: str,
    expected: Dict[Tuple[str, str], str] = EXPECTED_BOOT_3516_VERSIONS,
) -> List[str]:
    """Return a list of violation messages (empty list means exact match)."""
    prod_jar_versions: Dict[Tuple[str, str], List[str]] = {}
    all_versions: Dict[Tuple[str, str], List[str]] = {}
    non_prod_entries: Dict[Tuple[str, str], List[str]] = {}

    errors: List[str] = []
    for number, line in enumerate(tree_text.splitlines(), 1):
        coord = _coordinate(line)
        if re.fullmatch(r"\([^()]+ - omitted for [^()]+\)", coord):
            continue
        parsed = parse_resolved_gav(line)
        if parsed is None:
            if TREE_BRANCH_RE.match(line.removeprefix("\ufeff").strip()) or re.match(r"^[\w.-]+:[^\s]*:", coord):
                errors.append(f"MALFORMED dependency coordinate at line {number}")
            continue
        group_id, artifact_id, packaging, classifier, version, scope = parsed
        key = (group_id, artifact_id)
        if key not in expected:
            pinned = GROUP_VERSIONS.get(group_id)
            if pinned and version != pinned:
                errors.append(f"CONFLICTING_VERSION {group_id}:{artifact_id}: expected {pinned}, found {version}")
            continue

        versions = all_versions.setdefault(key, [])
        if version not in versions:
            versions.append(version)

        if packaging == "jar" and classifier == "" and scope in PRODUCTION_SCOPES:
            prod_versions = prod_jar_versions.setdefault(key, [])
            if version not in prod_versions:
                prod_versions.append(version)
        else:
            desc = f"{packaging}:{classifier or '-'}:{version}:{scope or '-'}"
            entries = non_prod_entries.setdefault(key, [])
            if desc not in entries:
                entries.append(desc)

    for key, exp_ver in expected.items():
        gav_label = f"{key[0]}:{key[1]}"
        prod_found = prod_jar_versions.get(key, [])
        all_found = all_versions.get(key, [])
        other_found = non_prod_entries.get(key, [])

        if not prod_found:
            if other_found:
                errors.append(
                    f"MISSING_PROD_JAR {gav_label}: expected unclassified jar in compile/runtime "
                    f"scope at version {exp_ver}, found only {other_found}"
                )
            else:
                errors.append(
                    f"MISSING {gav_label}: expected exact version {exp_ver} "
                    f"(unclassified jar in compile/runtime scope)"
                )
        elif prod_found != [exp_ver]:
            errors.append(
                f"MISMATCH {gav_label}: expected exact production jar version [{exp_ver}], "
                f"found {prod_found}"
            )
        elif all_found != [exp_ver]:
            errors.append(
                f"CONFLICTING_VERSION {gav_label}: expected only version [{exp_ver}] across "
                f"resolved coordinates, found {all_found}"
            )
    return errors


def run_self_test() -> None:
    valid_tree = "\n".join(
        [
            "com.example.poc:demo:jar:0.0.1-SNAPSHOT",
            "+- org.apache.tomcat.embed:tomcat-embed-core:jar:10.1.55:compile",
            "|  +- org.springframework:spring-webmvc:jar:6.2.19:compile",
            "+- org.springframework.security:spring-security-core:jar:6.5.11:runtime",
            "+- io.projectreactor:reactor-core:jar:3.7.19:compile",
            "\\- com.fasterxml.jackson.core:jackson-databind:jar:2.21.4:compile",
        ]
    )
    assert verify_tree_text(valid_tree) == [], "Valid tree must pass"

    # Positive 2: legal coexistence of main unclassified production JAR + same-version classified artifact
    coexistence_tree = valid_tree + "\n" + "\n".join(
        [
            "+- org.apache.tomcat.embed:tomcat-embed-core:jar:tests:10.1.55:test",
            "\\- io.projectreactor:reactor-core:jar:linux-x86_64:3.7.19:compile",
        ]
    )
    assert verify_tree_text(coexistence_tree) == [], (
        "Main unclassified JAR + same-version classified artifact must pass"
    )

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

    # Negative 6: test-only scope cannot satisfy production classpath
    test_only = valid_tree.replace(
        "org.apache.tomcat.embed:tomcat-embed-core:jar:10.1.55:compile",
        "org.apache.tomcat.embed:tomcat-embed-core:jar:10.1.55:test",
    )
    errs = verify_tree_text(test_only)
    assert errs and "MISSING_PROD_JAR" in errs[0], f"Test-only scope must fail, got {errs}"

    # Negative 7: classifier-only artifact (sources/tests) cannot satisfy main unclassified JAR
    classifier_only = valid_tree.replace(
        "org.springframework:spring-webmvc:jar:6.2.19:compile",
        "org.springframework:spring-webmvc:jar:sources:6.2.19:compile",
    )
    errs = verify_tree_text(classifier_only)
    assert errs and "MISSING_PROD_JAR" in errs[0], f"Classifier-only must fail, got {errs}"

    # Negative 8: non-jar packaging (e.g., pom) cannot satisfy main JAR
    non_jar = valid_tree.replace(
        "io.projectreactor:reactor-core:jar:3.7.19:compile",
        "io.projectreactor:reactor-core:pom:3.7.19:compile",
    )
    errs = verify_tree_text(non_jar)
    assert errs and "MISSING_PROD_JAR" in errs[0], f"Non-jar packaging must fail, got {errs}"

    # Negative 9: conflicting version on same G/A even when main jar matches
    conflicting_classified = (
        valid_tree + "\n\\- org.apache.tomcat.embed:tomcat-embed-core:jar:tests:10.1.99:test"
    )
    errs = verify_tree_text(conflicting_classified)
    assert errs and "CONFLICTING_VERSION" in errs[0], (
        f"Conflicting version on same G/A must fail, got {errs}"
    )

    print("SELF_TEST_OK (2 positive + 9 negative GAV/scope/classifier/packaging cases passed)")


def main() -> int:
    parser = argparse.ArgumentParser(
        description=(
            "Verify exact resolved production-JAR versions for the 5 core Spring Boot 3.5.16 "
            "managed artifacts in mvn dependency:tree output."
        )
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
        f"BOM_VERIFY_OK ({path.name}): exact production-JAR versions verified for "
        f"{len(EXPECTED_BOOT_3516_VERSIONS)} core Boot 3.5.16 managed artifacts"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
