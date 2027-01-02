#!/usr/bin/env python3
"""Verify release JAR contents, META-INF/LICENSE, internal POM metadata, checksums, and conformance receipt."""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import shutil
import sys
import tempfile
import uuid
import xml.etree.ElementTree as ET
import zipfile
from contextlib import contextmanager
from pathlib import Path

EXPECTED_PACKAGE = "io/github/mcpmodern/boot35"
EXPECTED_GROUP_COUNT = 5
EXPECTED_PROPERTY_COUNT = 16


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def _tag_ns(root: ET.Element) -> str:
    return root.tag.split("}")[0] + "}" if root.tag.startswith("{") else ""


def _check_pom_xml(xml_bytes: bytes, label: str, group_id: str, artifact_id: str, version: str) -> list[str]:
    errs: list[str] = []
    try:
        root = ET.fromstring(xml_bytes)
    except ET.ParseError as exc:
        return [f"[{label}] invalid XML: {exc}"]
    ns = _tag_ns(root)

    actual_gid = root.findtext(f"{ns}groupId")
    actual_aid = root.findtext(f"{ns}artifactId")
    actual_ver = root.findtext(f"{ns}version")
    if actual_gid != group_id:
        errs.append(f"[{label}] groupId mismatch: expected={group_id} actual={actual_gid}")
    if actual_aid != artifact_id:
        errs.append(f"[{label}] artifactId mismatch: expected={artifact_id} actual={actual_aid}")
    if actual_ver != version:
        errs.append(f"[{label}] version mismatch: expected={version} actual={actual_ver}")

    url = (root.findtext(f"{ns}url") or "").strip()
    if not url.startswith("https://"):
        errs.append(f"[{label}] missing or non-https <url>: {url!r}")

    licenses = root.findall(f"{ns}licenses/{ns}license")
    if not any("Apache License, Version 2.0" in (lic.findtext(f"{ns}name") or "") for lic in licenses):
        errs.append(f"[{label}] missing Apache License, Version 2.0 entry in <licenses>")

    developers = root.findall(f"{ns}developers/{ns}developer")
    if not developers or not (developers[0].findtext(f"{ns}id") or "").strip():
        errs.append(f"[{label}] missing <developers><developer><id>")

    scm_url = (root.findtext(f"{ns}scm/{ns}url") or "").strip()
    scm_conn = (root.findtext(f"{ns}scm/{ns}connection") or "").strip()
    if not scm_url or not scm_conn:
        errs.append(f"[{label}] missing <scm> url or connection")

    return errs


def verify_release_artifacts(
    starter_dir: Path,
    license_file: Path,
    group_id: str,
    artifact_id: str,
    version: str,
    conformance_receipt: Path | None = None,
    *,
    require_signatures: bool = False,
    require_checksums: bool = False,
) -> tuple[bool, list[str], dict]:
    errors: list[str] = []
    if "SNAPSHOT" in version.upper():
        errors.append("SNAPSHOT versions cannot be released")

    if not license_file.is_file():
        return False, [f"missing license file: {license_file}"], {}
    license_bytes = license_file.read_bytes()
    expected_license_sha256 = sha256_bytes(license_bytes)

    target_dir = starter_dir / "target"
    main_jar = target_dir / f"{artifact_id}-{version}.jar"
    sources_jar = target_dir / f"{artifact_id}-{version}-sources.jar"
    javadoc_jar = target_dir / f"{artifact_id}-{version}-javadoc.jar"
    pom_file = starter_dir / "pom.xml"

    artifact_specs = [
        ("main", main_jar),
        ("sources", sources_jar),
        ("javadoc", javadoc_jar),
    ]
    artifacts_manifest: dict[str, dict] = {}

    staged_pom = target_dir / f"{artifact_id}-{version}.pom"
    jars = [path for _, path in artifact_specs]
    expected_files = [*jars, staged_pom]
    for path in target_dir.glob(f"{artifact_id}-*"):
        if path.suffix in {".jar", ".pom"} and path not in expected_files:
            errors.append(f"unexpected or duplicate release artifact: {path.name}")

    if require_signatures or staged_pom.exists():
        if not staged_pom.is_file() or not staged_pom.stat().st_size:
            errors.append(f"missing or empty staged POM: {staged_pom.name}")
        else:
            errors.extend(_check_pom_xml(staged_pom.read_bytes(), staged_pom.name, group_id, artifact_id, version))

    if require_signatures:
        for artifact in expected_files:
            signature = artifact.with_name(artifact.name + ".asc")
            if not signature.is_file() or not signature.read_bytes().strip():
                errors.append(f"missing or empty signature: {signature.name}")

    if not pom_file.is_file() or pom_file.stat().st_size == 0:
        errors.append(f"missing or empty pom.xml: {pom_file}")
    else:
        pom_bytes = pom_file.read_bytes()
        errors.extend(_check_pom_xml(pom_bytes, "pom.xml", group_id, artifact_id, version))
        artifacts_manifest[pom_file.name] = {
            "kind": "pom",
            "size_bytes": len(pom_bytes),
            "sha256": sha256_bytes(pom_bytes),
        }

    src_java_dir = starter_dir / "src" / "main" / "java" / EXPECTED_PACKAGE
    expected_stems = (
        sorted(p.stem for p in src_java_dir.glob("*.java"))
        if src_java_dir.is_dir()
        else []
    )

    main_jar_sha256: str | None = None
    for kind, jar_path in artifact_specs:
        if not jar_path.is_file() or jar_path.stat().st_size == 0:
            errors.append(f"[{kind}] missing or empty artifact: {jar_path}")
            continue
        jar_sha256 = sha256_file(jar_path)
        artifacts_manifest[jar_path.name] = {
            "kind": kind,
            "size_bytes": jar_path.stat().st_size,
            "sha256": jar_sha256,
        }
        if kind == "main":
            main_jar_sha256 = jar_sha256

        try:
            with zipfile.ZipFile(jar_path, "r") as zf:
                names = set(zf.namelist())
                if len(names) != len(zf.infolist()):
                    errors.append(f"[{kind}] duplicate ZIP entry in {jar_path.name}")
                    continue
                bad_entry = zf.testzip()
                if bad_entry is not None:
                    errors.append(f"[{kind}] corrupt ZIP entry '{bad_entry}' in {jar_path.name}")
                    continue

                if "META-INF/LICENSE" not in names:
                    errors.append(f"[{kind}] missing META-INF/LICENSE in {jar_path.name}")
                else:
                    actual_lic_sha = sha256_bytes(zf.read("META-INF/LICENSE"))
                    if actual_lic_sha != expected_license_sha256:
                        errors.append(
                            f"[{kind}] META-INF/LICENSE SHA-256 mismatch in {jar_path.name}: "
                            f"expected={expected_license_sha256} actual={actual_lic_sha}"
                        )

                if kind == "main":
                    imports_entry = "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports"
                    if imports_entry not in names or not zf.read(imports_entry).strip():
                        errors.append(f"[main] missing or empty {imports_entry}")

                    meta_entry = "META-INF/spring-configuration-metadata.json"
                    if meta_entry not in names:
                        errors.append(f"[main] missing {meta_entry}")
                    else:
                        try:
                            meta = json.loads(zf.read(meta_entry).decode("utf-8-sig"))
                            g_cnt = len(meta.get("groups", []))
                            p_cnt = len(meta.get("properties", []))
                            if g_cnt != EXPECTED_GROUP_COUNT or p_cnt != EXPECTED_PROPERTY_COUNT:
                                errors.append(
                                    f"[main] spring-configuration-metadata.json count mismatch: "
                                    f"groups={g_cnt} (expected {EXPECTED_GROUP_COUNT}), "
                                    f"properties={p_cnt} (expected {EXPECTED_PROPERTY_COUNT})"
                                )
                        except Exception as exc:
                            errors.append(f"[main] invalid {meta_entry}: {exc}")

                    if "META-INF/additional-spring-configuration-metadata.json" in names:
                        errors.append("[main] orphaned META-INF/additional-spring-configuration-metadata.json found")

                    if expected_stems:
                        missing_cls = [
                            s for s in expected_stems
                            if f"{EXPECTED_PACKAGE}/{s}.class" not in names
                        ]
                        if missing_cls:
                            errors.append(f"[main] missing compiled class(es): {', '.join(missing_cls)}")
                    else:
                        cls_count = sum(1 for n in names if n.startswith(f"{EXPECTED_PACKAGE}/") and n.endswith(".class"))
                        if cls_count < 15:
                            errors.append(f"[main] expected >= 15 classes under {EXPECTED_PACKAGE}/, found {cls_count}")

                    inner_pom = f"META-INF/maven/{group_id}/{artifact_id}/pom.xml"
                    if inner_pom not in names:
                        errors.append(f"[main] missing embedded {inner_pom}")
                    else:
                        errors.extend(_check_pom_xml(zf.read(inner_pom), inner_pom, group_id, artifact_id, version))

                elif kind == "sources":
                    if expected_stems:
                        missing_src = [
                            s for s in expected_stems
                            if f"{EXPECTED_PACKAGE}/{s}.java" not in names
                        ]
                        if missing_src:
                            errors.append(f"[sources] missing source file(s): {', '.join(missing_src)}")
                    else:
                        src_count = sum(1 for n in names if n.startswith(f"{EXPECTED_PACKAGE}/") and n.endswith(".java"))
                        if src_count < 15:
                            errors.append(f"[sources] expected >= 15 .java files under {EXPECTED_PACKAGE}/, found {src_count}")

                elif kind == "javadoc":
                    if "index.html" not in names:
                        errors.append("[javadoc] missing index.html")
                    if f"{EXPECTED_PACKAGE}/package-summary.html" not in names:
                        errors.append(f"[javadoc] missing {EXPECTED_PACKAGE}/package-summary.html")
        except zipfile.BadZipFile as exc:
            errors.append(f"[{kind}] invalid JAR/ZIP file {jar_path.name}: {exc}")

    # CI generates SHA256SUMS after verification. Check a supplied sidecar set as a unit.
    checksum_targets = [*jars, staged_pom if staged_pom.is_file() else pom_file]
    sidecars = {path: path.with_name(path.name + ".sha256") for path in checksum_targets}
    if require_checksums or any(path.exists() for path in sidecars.values()):
        for artifact, sidecar in sidecars.items():
            if not sidecar.is_file():
                errors.append(f"missing checksum: {sidecar.name}")
                continue
            digest = sidecar.read_text(encoding="utf-8-sig", errors="replace").strip()
            if (not re.fullmatch(r"[0-9a-fA-F]{64}", digest)
                    or not artifact.is_file() or digest.lower() != sha256_file(artifact)):
                errors.append(f"invalid or mismatched checksum: {sidecar.name}")

    conformance_verified = False
    if conformance_receipt is not None:
        if not conformance_receipt.is_file():
            errors.append(f"conformance-receipt not found: {conformance_receipt}")
        else:
            try:
                rec = json.loads(conformance_receipt.read_text(encoding="utf-8-sig"))
                if rec.get("verdict") != "PASS":
                    errors.append(f"[conformance-receipt] verdict must be PASS, got {rec.get('verdict')!r}")
                expected_jar_name = f"{artifact_id}-{version}.jar"
                if rec.get("starter_jar_name") != expected_jar_name:
                    errors.append(
                        f"[conformance-receipt] starter_jar_name mismatch: "
                        f"expected={expected_jar_name} actual={rec.get('starter_jar_name')!r}"
                    )
                if main_jar_sha256 is not None and rec.get("starter_jar_sha256") != main_jar_sha256:
                    errors.append(
                        f"[conformance-receipt] starter_jar_sha256 mismatch: "
                        f"jar={main_jar_sha256} receipt={rec.get('starter_jar_sha256')!r}"
                    )
                if main_jar_sha256 is not None and not any(e.startswith("[conformance-receipt]") for e in errors):
                    conformance_verified = True
            except Exception as exc:
                errors.append(f"[conformance-receipt] invalid JSON: {exc}")

    ok = len(errors) == 0
    manifest = {
        "group_id": group_id,
        "artifact_id": artifact_id,
        "version": version,
        "license_sha256": expected_license_sha256,
        "artifacts": artifacts_manifest,
        "conformance_receipt_verified": conformance_verified,
        "verdict": "PASS" if ok else "FAIL",
        "errors": errors,
    }
    return ok, errors, manifest


def _write_synthetic_fixture(base: Path, license_text: bytes) -> tuple[Path, Path, Path]:
    gid = "io.github.example"
    aid = "demo-starter"
    ver = "1.0.0"
    lic_path = base / "LICENSE"
    lic_path.write_bytes(license_text)

    starter = base / "starter"
    target = starter / "target"
    src_dir = starter / "src" / "main" / "java" / EXPECTED_PACKAGE
    src_dir.mkdir(parents=True)
    target.mkdir(parents=True)
    (src_dir / "ExampleAutoConfig.java").write_text("class ExampleAutoConfig {}", encoding="utf-8")

    pom_xml = f"""<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>{gid}</groupId>
  <artifactId>{aid}</artifactId>
  <version>{ver}</version>
  <url>https://github.com/example/demo</url>
  <licenses><license><name>Apache License, Version 2.0</name><url>https://www.apache.org/licenses/LICENSE-2.0.txt</url></license></licenses>
  <developers><developer><id>example</id><name>example</name></developer></developers>
  <scm><connection>scm:git:https://github.com/example/demo.git</connection><url>https://github.com/example/demo</url></scm>
</project>
""".encode("utf-8")
    (starter / "pom.xml").write_bytes(pom_xml)

    meta_json = json.dumps({
        "groups": [{"name": f"g{i}"} for i in range(EXPECTED_GROUP_COUNT)],
        "properties": [{"name": f"p{i}"} for i in range(EXPECTED_PROPERTY_COUNT)],
    }).encode("utf-8")

    main_jar = target / f"{aid}-{ver}.jar"
    with zipfile.ZipFile(main_jar, "w") as zf:
        zf.writestr("META-INF/LICENSE", license_text)
        zf.writestr("META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports", "ExampleAutoConfig\n")
        zf.writestr("META-INF/spring-configuration-metadata.json", meta_json)
        zf.writestr(f"{EXPECTED_PACKAGE}/ExampleAutoConfig.class", b"\xca\xfe\xba\xbe")
        zf.writestr(f"META-INF/maven/{gid}/{aid}/pom.xml", pom_xml)

    sources_jar = target / f"{aid}-{ver}-sources.jar"
    with zipfile.ZipFile(sources_jar, "w") as zf:
        zf.writestr("META-INF/LICENSE", license_text)
        zf.writestr(f"{EXPECTED_PACKAGE}/ExampleAutoConfig.java", "class ExampleAutoConfig {}")

    javadoc_jar = target / f"{aid}-{ver}-javadoc.jar"
    with zipfile.ZipFile(javadoc_jar, "w") as zf:
        zf.writestr("META-INF/LICENSE", license_text)
        zf.writestr("index.html", "<html></html>")
        zf.writestr(f"{EXPECTED_PACKAGE}/package-summary.html", "<html></html>")

    receipt = base / "conformance-receipt.json"
    receipt.write_text(json.dumps({
        "verdict": "PASS",
        "starter_jar_name": f"{aid}-{ver}.jar",
        "starter_jar_sha256": sha256_file(main_jar),
    }), encoding="utf-8")
    return starter, lic_path, receipt


@contextmanager
def _fixture_directory():
    # Inherit the temp root ACL on restricted Windows runners.
    path = Path(tempfile.gettempdir()) / f"release-{uuid.uuid4().hex}"
    path.mkdir()
    try:
        yield path
    finally:
        shutil.rmtree(path)


def run_self_test() -> int:
    gid, aid, ver = "io.github.example", "demo-starter", "1.0.0"
    lic = b"Apache License Version 2.0 synthetic test fixture\n"

    # 1. Positive control
    with _fixture_directory() as tmp:
        starter, lic_path, receipt = _write_synthetic_fixture(Path(tmp), lic)
        ok, errs, manifest = verify_release_artifacts(starter, lic_path, gid, aid, ver, receipt)
        assert ok and not errs and manifest["conformance_receipt_verified"], f"positive failed: {errs}"

    # 2. Negative 1: missing META-INF/LICENSE in -javadoc.jar
    with _fixture_directory() as tmp:
        starter, lic_path, receipt = _write_synthetic_fixture(Path(tmp), lic)
        jd = starter / "target" / f"{aid}-{ver}-javadoc.jar"
        with zipfile.ZipFile(jd, "w") as zf:
            zf.writestr("index.html", "<html></html>")
            zf.writestr(f"{EXPECTED_PACKAGE}/package-summary.html", "<html></html>")
        ok, errs, _ = verify_release_artifacts(starter, lic_path, gid, aid, ver, receipt)
        assert not ok and any("missing META-INF/LICENSE" in e and "javadoc" in e for e in errs), f"neg1 failed: {errs}"

    # 3. Negative 2: tampered META-INF/LICENSE in -sources.jar
    with _fixture_directory() as tmp:
        starter, lic_path, receipt = _write_synthetic_fixture(Path(tmp), lic)
        src = starter / "target" / f"{aid}-{ver}-sources.jar"
        with zipfile.ZipFile(src, "w") as zf:
            zf.writestr("META-INF/LICENSE", b"TAMPERED LICENSE")
            zf.writestr(f"{EXPECTED_PACKAGE}/ExampleAutoConfig.java", "class ExampleAutoConfig {}")
        ok, errs, _ = verify_release_artifacts(starter, lic_path, gid, aid, ver, receipt)
        assert not ok and any("SHA-256 mismatch" in e and "sources" in e for e in errs), f"neg2 failed: {errs}"

    # 4. Negative 3: missing AutoConfiguration.imports in main JAR
    with _fixture_directory() as tmp:
        starter, lic_path, _ = _write_synthetic_fixture(Path(tmp), lic)
        mj = starter / "target" / f"{aid}-{ver}.jar"
        pom_bytes = (starter / "pom.xml").read_bytes()
        with zipfile.ZipFile(mj, "w") as zf:
            zf.writestr("META-INF/LICENSE", lic)
            zf.writestr("META-INF/spring-configuration-metadata.json", json.dumps({
                "groups": [{"name": f"g{i}"} for i in range(EXPECTED_GROUP_COUNT)],
                "properties": [{"name": f"p{i}"} for i in range(EXPECTED_PROPERTY_COUNT)],
            }))
            zf.writestr(f"{EXPECTED_PACKAGE}/ExampleAutoConfig.class", b"\xca\xfe\xba\xbe")
            zf.writestr(f"META-INF/maven/{gid}/{aid}/pom.xml", pom_bytes)
        ok, errs, _ = verify_release_artifacts(starter, lic_path, gid, aid, ver, None)
        assert not ok and any("AutoConfiguration.imports" in e for e in errs), f"neg3 failed: {errs}"

    # 5. Negative 4: mismatched starter_jar_sha256 in conformance-receipt.json
    with _fixture_directory() as tmp:
        starter, lic_path, receipt = _write_synthetic_fixture(Path(tmp), lic)
        receipt.write_text(json.dumps({
            "verdict": "PASS",
            "starter_jar_name": f"{aid}-{ver}.jar",
            "starter_jar_sha256": "0" * 64,
        }), encoding="utf-8")
        ok, errs, _ = verify_release_artifacts(starter, lic_path, gid, aid, ver, receipt)
        assert not ok and any("starter_jar_sha256 mismatch" in e for e in errs), f"neg4 failed: {errs}"

    print("RELEASE_ARTIFACT_SELF_TEST_OK (1 positive + 4 negative cases passed)")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify MCP Modern Boot 3.5 Starter release artifacts.")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--starter-dir", type=Path)
    parser.add_argument("--license-file", type=Path)
    parser.add_argument("--group-id")
    parser.add_argument("--artifact-id")
    parser.add_argument("--version")
    parser.add_argument("--conformance-receipt", type=Path)
    parser.add_argument("--require-signatures", action="store_true",
                        help="Require nonempty Maven .asc sidecars for all JARs and the POM (presence only)")
    parser.add_argument("--manifest-out", type=Path)
    parser.add_argument("--require-checksums", action="store_true",
                        help="Require SHA-256 hex digest sidecars (.sha256) for all JARs and the POM")
    parser.add_argument("--sha256sums-out", type=Path)
    args = parser.parse_args()

    if args.self_test:
        return run_self_test()

    for required in ("starter_dir", "license_file", "group_id", "artifact_id", "version"):
        if getattr(args, required) is None:
            parser.error(f"--{required.replace('_', '-')} is required unless --self-test is passed")

    ok, errors, manifest = verify_release_artifacts(
        starter_dir=args.starter_dir,
        license_file=args.license_file,
        group_id=args.group_id,
        artifact_id=args.artifact_id,
        version=args.version,
        conformance_receipt=args.conformance_receipt,
        require_signatures=args.require_signatures,
        require_checksums=args.require_checksums,
    )

    if args.manifest_out is not None:
        args.manifest_out.parent.mkdir(parents=True, exist_ok=True)
        args.manifest_out.write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")

    if ok and args.sha256sums_out is not None:
        args.sha256sums_out.parent.mkdir(parents=True, exist_ok=True)
        lines = [
            f"{meta['sha256']}  {name}"
            for name, meta in sorted(manifest["artifacts"].items())
        ]
        args.sha256sums_out.write_text("\n".join(lines) + "\n", encoding="utf-8")

    if not ok:
        for err in errors:
            print(f"RELEASE_ARTIFACTS_VERIFY_FAIL: {err}", file=sys.stderr)
        return 1

    main_jar_name = f"{args.artifact_id}-{args.version}.jar"
    main_sha = manifest["artifacts"][main_jar_name]["sha256"][:16]
    print(
        f"RELEASE_ARTIFACTS_VERIFY_OK: {args.group_id}:{args.artifact_id}:{args.version} "
        f"artifacts={len(manifest['artifacts'])} main_sha256={main_sha}... "
        f"conformance_receipt_verified={manifest['conformance_receipt_verified']}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
