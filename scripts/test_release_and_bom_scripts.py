"""Regression tests for release packaging, documentation and resolved Boot dependencies."""

import json
import re
import shutil
import unittest
import zipfile
from contextlib import ExitStack
import xml.etree.ElementTree as ET
from pathlib import Path
from urllib.parse import unquote, urlsplit

from scripts import verify_bom_versions as bom
from scripts import verify_release_artifacts as release


ROOT = Path(__file__).resolve().parents[1]
STARTER = ROOT / "starter/mcp-modern-boot35-starter"


def markdown_prose(path):
    text = path.read_text(encoding="utf-8")
    return re.sub(r"^(```|~~~).*?^\1$", "", text, flags=re.M | re.S)


class DocumentationTest(unittest.TestCase):
    def test_local_markdown_links(self):
        sources = [ROOT / "README.md", ROOT / "CHANGELOG.md", *sorted((ROOT / "docs").glob("*.md"))]
        for source in sources:
            for href in re.findall(r"\]\(([^)\s]+)(?:\s+[^)]*)?\)", markdown_prose(source)):
                link = urlsplit(href)
                if link.scheme or link.netloc:
                    continue
                with self.subTest(source=source.relative_to(ROOT), href=href):
                    path = unquote(link.path)
                    target = (source.parent / path).resolve() if path else source
                    self.assertTrue(target.is_relative_to(ROOT), "Link escapes the repository")
                    self.assertTrue(target.exists(), f"Missing local target: {target}")
                    if link.fragment and target.suffix == ".md":
                        headings = re.findall(r"^#{1,6} +(.+)$", markdown_prose(target), re.M)
                        anchors = {re.sub(r"[^\w -]", "", h.lower()).replace(" ", "-") for h in headings}
                        self.assertIn(unquote(link.fragment), anchors)

    def test_operator_guides_cover_unreleased_contracts(self):
        for guide in ("TROUBLESHOOTING.md", "PRODUCTION_CHECKLIST.md"):
            prose = markdown_prose(ROOT / "docs" / guide)
            for term in ("400", "415", "405", "Allow: POST", "onStartAsync", "onComplete",
                         "TimeBoundHmacCodec", "exp > now + ttl"):
                with self.subTest(guide=guide, term=term):
                    self.assertIn(term, prose)

    def test_release_versions_match_starter(self):
        version = ET.parse(STARTER / "pom.xml").findtext("{*}version")
        self.assertEqual(version, "0.2.0")
        for module in ("starter/mcp-modern-boot35-consumer-smoke",
                       "examples/order-service-migration-demo",
                       "conformance/mcp-modern-boot35-conformance-fixture"):
            with self.subTest(module=module):
                pom = ET.parse(ROOT / module / "pom.xml")
                self.assertEqual(pom.findtext("{*}version"), version)
                dependencies = pom.findall("{*}dependencies/{*}dependency")
                self.assertEqual([dep.findtext("{*}version") for dep in dependencies
                                  if dep.findtext("{*}artifactId") == STARTER.name], [version])

        changelog = (ROOT / "CHANGELOG.md").read_text(encoding="utf-8")
        sections = re.findall(r"^## \[([^]]+)\]", changelog, re.M)
        self.assertEqual(sections[:2], ["Unreleased", version])
        readme = (ROOT / "README.md").read_text(encoding="utf-8")
        self.assertIn(f"[![Maven Central {version}]", readme)
        self.assertIn(f"Maven_Central-{version}-", readme)
        self.assertIn(f"central.sonatype.com/artifact/io.github.z1010223zero-pixel/{STARTER.name}/{version})", readme)
        self.assertIn(f"Version `{version}` is available on Maven Central", readme)
        self.assertRegex(readme, rf"<artifactId>{STARTER.name}</artifactId>\s*<version>{re.escape(version)}</version>")

    def test_advertised_server_version_is_independent_of_release(self):
        main = STARTER / "src/main"
        java = main / "java/io/github/mcpmodern/boot35/McpModernServerProperties.java"
        self.assertRegex(java.read_text(encoding="utf-8"), r'private String serverVersion\s*=\s*"0\.1\.0";')
        metadata = main / "resources/META-INF/spring-configuration-metadata.json"
        properties = json.loads(metadata.read_text(encoding="utf-8"))["properties"]
        self.assertEqual(len(properties), 16)
        self.assertEqual([p["defaultValue"] for p in properties
                          if p["name"] == "mcp.modern.server.server-version"], ["0.1.0"])


class ReleaseArtifactsTest(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        tmp = stack.enter_context(release._fixture_directory())
        self.starter, self.license, self.receipt = release._write_synthetic_fixture(
            tmp, b"fixture license\n"
        )
        self.target = self.starter / "target"
        self.jar = self.target / "demo-starter-1.0.0.jar"

    def verify(self, signed=False, checksums=False):
        return release.verify_release_artifacts(
            self.starter, self.license, "io.github.example", "demo-starter", "1.0.0",
            self.receipt, require_signatures=signed, require_checksums=checksums,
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
        staged = self.jar.with_suffix(".pom")
        shutil.copyfile(self.starter / "pom.xml", staged)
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
        staged.unlink()
        self.assertIn("missing or empty staged POM", self.verify(signed=True)[1][0])

    def test_missing_project_and_embedded_poms(self):
        (self.starter / "pom.xml").unlink()
        with zipfile.ZipFile(self.jar) as archive:
            entries = {n: archive.read(n) for n in archive.namelist() if not n.endswith("/pom.xml")}
        with zipfile.ZipFile(self.jar, "w") as archive:
            for name, data in entries.items():
                archive.writestr(name, data)
        ok, errors, _ = self.verify()
        self.assertFalse(ok)
        self.assertIn("missing or empty pom.xml", errors[0])
        self.assertIn("missing embedded", errors[1])

    def test_snapshot_and_extra_release_files(self):
        ok, errors, _ = release.verify_release_artifacts(
            self.starter, self.license, "io.github.example", "demo-starter", "1.0.0-SNAPSHOT")
        self.assertFalse(ok)
        self.assertIn("SNAPSHOT versions", errors[0])
        for suffix in ("1.0.0-copy.jar", "1.0.0-SNAPSHOT.jar", "0.9.0.pom"):
            with self.subTest(suffix=suffix):
                extra = self.target / ("demo-starter-" + suffix)
                shutil.copyfile(self.jar, extra)
                self.assertIn("duplicate release artifact", self.verify()[1][0])
                extra.unlink()

    def test_duplicate_zip_entry_is_not_hidden_by_last_copy(self):
        with zipfile.ZipFile(self.jar, "a") as archive, self.assertWarns(UserWarning):
            archive.writestr("META-INF/LICENSE", self.license.read_bytes())
        self.assertIn("duplicate ZIP entry", self.verify()[1][0])

    def test_checksum_set_is_complete_and_matches_bytes(self):
        self.assertEqual(len(self.verify(checksums=True)[1]), 4)
        for artifact in [*self.target.glob("*.jar"), self.starter / "pom.xml"]:
            sidecar = artifact.with_name(artifact.name + ".sha256")
            sidecar.write_bytes(("\ufeff" + release.sha256_file(artifact) + "\r\n").encode())
        self.assertEqual(self.verify(checksums=True)[1], [])
        sidecar.unlink()
        self.assertEqual(self.verify()[1], ["missing checksum: pom.xml.sha256"])
        for bad in ("", "garbage", "0" * 64):
            with self.subTest(length=len(bad)):
                sidecar.write_text(bad, encoding="utf-8")
                self.assertIn("mismatched checksum", self.verify()[1][0])

    def test_bom_crlf_receipt_and_pom(self):
        for path in (self.receipt, self.starter / "pom.xml"):
            data = path.read_text(encoding="utf-8").replace("\n", "\r\n")
            path.write_bytes(("\ufeff" + data + "\r\n").encode())
        self.assertEqual(self.verify()[1], [])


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

    def test_bom_crlf_and_optional(self):
        tree = self.tree.replace(":compile", ":compile (optional)")
        self.assertEqual(bom.verify_tree_text("\ufeff" + tree.replace("\n", "\r\n")), [])

    def test_root_and_verbose_version_management(self):
        header = "[INFO] --- dependency:3.8.1:tree (default-cli) @ demo ---\n[INFO] g:demo:jar:1\n"
        tree = self.tree.replace("3.7.19:compile", "3.7.19:compile (version managed from 3.6.0)")
        self.assertEqual(bom.verify_tree_text(header + tree), [])
        self.assertIsNone(bom.parse_resolved_gav("+- g:demo:jar:1"))

    def test_malformed_extra_coordinates_fail_even_with_valid_tree(self):
        for coord in ("broken", "g:a:jar:1", "g:a:jar::1:compile", "g:a:jar:1:invalid",
                      "g:a:jar:1:compile:extra", "g:a:jar:1:compile trailing",
                      "io.projectreactor:reactor-core:jar:3.6.0:compile - omitted fake"):
            with self.subTest(coord=coord):
                line = "[INFO] |  +- " + coord
                self.assertIn("MALFORMED", bom.verify_tree_text(self.tree + line)[0])

    def test_transitive_boot_and_sdk_versions(self):
        for ga, version in (("org.springframework.boot:spring-boot", "3.5.16"),
                            ("org.springframework.boot:spring-boot-autoconfigure", "3.5.16"),
                            ("io.modelcontextprotocol.sdk:mcp-core", "2.2.1"),
                            ("io.modelcontextprotocol.sdk:mcp-json-jackson2", "2.2.1")):
            with self.subTest(ga=ga):
                tree = self.tree + f"|  +- {ga}:jar:{version}:compile\n"
                self.assertEqual(bom.verify_tree_text(tree), [])
                extra = f"|  |  \\- {ga}:jar:tests:0.1.0:test"
                self.assertIn("CONFLICTING_VERSION " + ga, bom.verify_tree_text(tree + extra)[0])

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
