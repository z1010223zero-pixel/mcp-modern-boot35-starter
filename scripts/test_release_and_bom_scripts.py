"""Regression tests for release packaging and resolved Boot dependencies."""

import json
import shutil
import tempfile
import uuid
import unittest
from pathlib import Path

from scripts import verify_bom_versions as bom
from scripts import verify_release_artifacts as release


class ReleaseArtifactsTest(unittest.TestCase):
    def setUp(self):
        # Inherit the temp root ACL so restricted Windows runners can access fixtures.
        tmp = Path(tempfile.gettempdir()) / f"release-{uuid.uuid4().hex}"
        tmp.mkdir()
        self.addCleanup(shutil.rmtree, tmp)
        self.starter, self.license, self.receipt = release._write_synthetic_fixture(
            tmp, b"fixture license\n"
        )
        self.target = self.starter / "target"
        self.jar = self.target / "demo-starter-1.0.0.jar"

    def verify(self, signed=False):
        return release.verify_release_artifacts(
            self.starter, self.license, "io.github.example", "demo-starter", "1.0.0",
            self.receipt, require_signatures=signed,
        )

    def test_unsigned_ci_fixture(self):
        ok, errors, manifest = self.verify()
        self.assertTrue(ok, errors)
        self.assertTrue(manifest["conformance_receipt_verified"])
        self.assertEqual(len(manifest["artifacts"]), 4)

    def test_tampered_but_readable_jar_breaks_receipt(self):
        with self.jar.open("ab") as stream:
            stream.write(b"changed")
        ok, errors, manifest = self.verify()
        self.assertFalse(ok)
        self.assertIn("starter_jar_sha256 mismatch", errors[0])
        self.assertFalse(manifest["conformance_receipt_verified"])

    def test_missing_main_jar_never_verifies_receipt(self):
        self.jar.unlink()
        ok, errors, manifest = self.verify()
        self.assertFalse(ok)
        self.assertIn("[main] missing", errors[0])
        self.assertFalse(manifest["conformance_receipt_verified"])

    def test_wrong_receipt_name_verdict_or_missing_digest(self):
        original = json.loads(self.receipt.read_text(encoding="utf-8"))
        for field, value in (("starter_jar_name", "other.jar"), ("verdict", "FAIL"),
                             ("starter_jar_sha256", None)):
            with self.subTest(field=field):
                data = original.copy()
                if value is None:
                    del data[field]
                else:
                    data[field] = value
                self.receipt.write_text(json.dumps(data), encoding="utf-8")
                ok, errors, manifest = self.verify()
                self.assertFalse(ok)
                self.assertIn(field, errors[0])
                self.assertFalse(manifest["conformance_receipt_verified"])

    def test_wrong_pom_version(self):
        pom = self.starter / "pom.xml"
        pom.write_bytes(pom.read_bytes().replace(b"1.0.0", b"1.0.1"))
        ok, errors, _ = self.verify()
        self.assertFalse(ok)
        self.assertIn("[pom.xml] version mismatch", errors[0])

    def test_license_mismatch_in_all_three_jars(self):
        self.license.write_bytes(b"different")
        ok, errors, _ = self.verify()
        self.assertFalse(ok)
        for kind in ("main", "sources", "javadoc"):
            self.assertTrue(any(f"[{kind}] META-INF/LICENSE SHA-256 mismatch" in e for e in errors))

    def test_signed_release_requires_each_nonempty_sidecar(self):
        signatures = [self.target / f"demo-starter-1.0.0{suffix}.asc"
                      for suffix in (".jar", "-sources.jar", "-javadoc.jar", ".pom")]
        for path in signatures:
            path.write_bytes(b"fixture")
        ok, errors, _ = self.verify(signed=True)
        self.assertTrue(ok, errors)
        for path in signatures:
            with self.subTest(signature=path.name):
                path.unlink()
                for content in (None, b"", b" \n"):
                    if content is not None:
                        path.write_bytes(content)
                    ok, errors, _ = self.verify(signed=True)
                    self.assertFalse(ok)
                    self.assertEqual(errors, [f"missing or empty signature: {path.name}"])
                path.write_bytes(b"fixture")


class BomVersionsTest(unittest.TestCase):
    tree = """[INFO] +- org.apache.tomcat.embed:tomcat-embed-core:jar:10.1.55:compile
[INFO] |  +- org.springframework:spring-webmvc:jar:6.2.19:compile
[INFO] +- org.springframework.security:spring-security-core:jar:6.5.11:runtime
[INFO] +- io.projectreactor:reactor-core:jar:3.7.19:compile
[INFO] \\- com.fasterxml.jackson.core:jackson-databind:jar:2.21.4:compile
"""

    def test_production_tree_ignores_omitted_conflicts(self):
        omitted = "+- (io.projectreactor:reactor-core:jar:3.6.0:compile - omitted for conflict with 3.7.19)"
        self.assertEqual(bom.verify_tree_text(self.tree + omitted), [])

    def test_each_managed_version_override_is_rejected(self):
        for version in ("10.1.55", "6.2.19", "6.5.11", "3.7.19", "2.21.4"):
            with self.subTest(version=version):
                errors = bom.verify_tree_text(self.tree.replace(version, version + "-RC1"))
                self.assertEqual(len(errors), 1)
                self.assertIn("MISMATCH", errors[0])
                self.assertIn(version + "-RC1", errors[0])

    def test_non_production_substitutes_rejected(self):
        for replacement in ("jar:3.7.19:test", "jar:tests:3.7.19:compile", "pom:3.7.19:compile"):
            with self.subTest(replacement=replacement):
                errors = bom.verify_tree_text(self.tree.replace("jar:3.7.19:compile", replacement))
                self.assertIn("MISSING_PROD_JAR io.projectreactor:reactor-core", errors[0])

    def test_resolved_classifier_conflict_rejected(self):
        extra = "+- io.projectreactor:reactor-core:jar:tests:3.7.18:test"
        errors = bom.verify_tree_text(self.tree + extra)
        self.assertIn("CONFLICTING_VERSION io.projectreactor:reactor-core", errors[0])
