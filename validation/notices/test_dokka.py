import hashlib
import json
from pathlib import Path
import stat
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import dokka


def digest(data):
    return hashlib.sha256(data).hexdigest()


class DocumentationNoticeTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.bundle = self.root / "notices"
        self.docs = self.root / "docs"
        self.bundle.mkdir()
        self.docs.mkdir()
        self.assets = {"styles/main.css": b"body { color: black; }", "scripts/main.js": b"/* authored fixture */"}
        self.resources = {"index.md": b"Candidate notice evidence\n", "licenses/component.txt": b"Authored notice fixture\n"}
        self.components = [{"id": "fixture", "noticePaths": ["licenses/component.txt"]}]
        self.resources["third-party-notices.html"] = dokka.render_notice_page(self.components, self.resources)
        for name, data in self.resources.items():
            p = self.bundle / name
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(data)
        for name, data in {**self.assets, "scripts/pages.json": b'[{"name":"Example"}]',
                           "scripts/sourceset_dependencies.js": b"sourceset_dependencies='{\":core/commonMain\":[]}'",
                           "index.html": b"<html>API reference</html>"}.items():
            p = self.docs / name
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_bytes(data)
        self.manifest = {
            "schemaVersion": 1, "dokkaVersion": "2.3.0", "baseArchiveSha256": dokka.BASE_SHA256,
            "controls": {"legalClearance": False, "sourceMappingComplete": False,
                         "completeDependencyAttribution": False, "publicationAuthorized": False},
            "components": self.components,
            "assets": [{"path": n, "sizeBytes": len(b), "sha256": digest(b), "componentIds": ["fixture"]}
                       for n, b in self.assets.items()],
            "files": [{"path": n, "sizeBytes": len(b), "sha256": digest(b)} for n, b in self.resources.items()],
        }
        self.save_manifest()

    def save_manifest(self):
        (self.bundle / "manifest.json").write_text(json.dumps(self.manifest))

    def archive(self, overrides=None, excluded=(), extra=None):
        p = self.root / "docs.jar"
        files = {q.relative_to(self.docs).as_posix(): q.read_bytes() for q in self.docs.rglob("*") if q.is_file()}
        files.update({dokka.PREFIX + q.relative_to(self.bundle).as_posix(): q.read_bytes()
                      for q in self.bundle.rglob("*") if q.is_file()})
        files["third-party-notices.html"] = self.resources["third-party-notices.html"]
        files.update(overrides or {})
        files.update(extra or {})
        with zipfile.ZipFile(p, "w") as target:
            for name, data in files.items():
                if name not in excluded:
                    target.writestr(name, data)
        return p

    def test_directory_and_delivered_jar_verify_original_resources(self):
        directory = dokka.verify_directory(self.docs, "core", self.bundle)
        archive = dokka.verify_archive(self.archive(), "core", self.bundle)
        self.assertEqual(archive["pinnedStaticAssetCount"], 2)
        self.assertEqual(archive["noticeResourceCount"], 4)
        self.assertEqual(directory["noticeManifestSha256"], archive["noticeManifestSha256"])
        self.assertTrue(all(value is False for value in archive["controls"].values()))

    def test_readable_page_escapes_notice_text_and_has_no_remote_dependencies(self):
        resources = {"licenses/test.txt": b'<script src="https://invalid.example/test.js"></script> & notice'}
        page = dokka.render_notice_page([{"id": "fixture", "noticePaths": list(resources)}], resources)
        self.assertNotIn(b"<script", page)
        self.assertIn(b"&lt;script", page)
        self.assertIn(b"&amp; notice", page)

    def test_missing_or_changed_asset_is_rejected(self):
        for mutation in ["missing", "different"]:
            with self.subTest(mutation=mutation):
                p = self.docs / "scripts/main.js"
                p.unlink()
                if mutation == "different":
                    p.write_bytes(b"changed")
                with self.assertRaises(dokka.NoticeError):
                    dokka.verify_directory(self.docs, "core", self.bundle)
                p.write_bytes(self.assets["scripts/main.js"])

    def test_new_unmapped_static_asset_is_rejected(self):
        (self.docs / "scripts/extra.js").write_bytes(b"new asset")
        with self.assertRaises(dokka.NoticeError):
            dokka.verify_directory(self.docs, "core", self.bundle)

    def test_unmapped_script_outside_standard_resource_roots_is_rejected(self):
        (self.docs / "extra").mkdir()
        (self.docs / "extra/runtime.js").write_bytes(b"unmapped asset")
        with self.assertRaises(dokka.NoticeError):
            dokka.verify_directory(self.docs, "core", self.bundle)

    def test_generated_script_cannot_hide_executable_suffix(self):
        p = self.docs / "scripts/sourceset_dependencies.js"
        p.write_bytes(p.read_bytes() + b"; unexpected()")
        with self.assertRaises(dokka.NoticeError):
            dokka.verify_directory(self.docs, "core", self.bundle)

    def test_generated_script_rejects_json_whitespace_that_breaks_javascript_strings(self):
        p = self.docs / "scripts/sourceset_dependencies.js"
        for terminator in [b"\n", b"\r"]:
            with self.subTest(terminator=terminator):
                p.write_bytes(b"sourceset_dependencies='{" + terminator + b'":core/commonMain":[]' + terminator + b"}'")
                with self.assertRaises(dokka.NoticeError):
                    dokka.verify_directory(self.docs, "core", self.bundle)

    def test_generated_sourcesets_must_match_module_and_known_graph(self):
        p = self.docs / "scripts/sourceset_dependencies.js"
        for data in [b"sourceset_dependencies='{\":other/commonMain\":[]}'",
                     b"sourceset_dependencies='{\":core/commonMain\":[\":core/missingMain\"]}'"]:
            with self.subTest(data=data):
                p.write_bytes(data)
                with self.assertRaises(dokka.NoticeError):
                    dokka.verify_directory(self.docs, "core", self.bundle)

    def test_search_metadata_must_be_bounded_json_object_rows(self):
        p = self.docs / "scripts/pages.json"
        for data in [b"{}", b"[]", b"[NaN]", b'[{"value":1e999}]', b'[{"name":"one","name":"two"}]', b"[1]"]:
            with self.subTest(data=data):
                p.write_bytes(data)
                with self.assertRaises((ValueError, dokka.NoticeError)):
                    dokka.verify_directory(self.docs, "core", self.bundle)

    def test_manifest_duplicate_keys_and_clearance_claims_are_rejected(self):
        raw = (self.bundle / "manifest.json").read_text()
        (self.bundle / "manifest.json").write_text(raw.replace('"schemaVersion": 1', '"schemaVersion": 1,"schemaVersion": 1'))
        with self.assertRaises(dokka.NoticeError):
            dokka.load_bundle(self.bundle)
        self.manifest["controls"]["legalClearance"] = True
        self.save_manifest()
        with self.assertRaises(dokka.NoticeError):
            dokka.load_bundle(self.bundle)

    def test_notice_tampering_or_extra_resource_is_rejected(self):
        p = self.bundle / "licenses/component.txt"
        p.write_bytes(b"tampered")
        with self.assertRaises(dokka.NoticeError):
            dokka.load_bundle(self.bundle)
        p.write_bytes(self.resources["licenses/component.txt"])
        (self.bundle / "unselected.txt").write_bytes(b"extra")
        with self.assertRaises(dokka.NoticeError):
            dokka.load_bundle(self.bundle)

    def test_missing_component_notice_or_unmapped_component_is_rejected(self):
        self.manifest["components"][0]["noticePaths"] = ["licenses/missing.txt"]
        self.save_manifest()
        with self.assertRaises(dokka.NoticeError):
            dokka.load_bundle(self.bundle)
        self.manifest["components"][0]["noticePaths"] = ["licenses/component.txt"]
        self.manifest["assets"][0]["componentIds"] = ["unknown"]
        self.save_manifest()
        with self.assertRaises(dokka.NoticeError):
            dokka.load_bundle(self.bundle)

    def test_resource_path_traversal_and_symlinks_are_rejected(self):
        self.manifest["files"][0]["path"] = "../outside.txt"
        self.save_manifest()
        with self.assertRaises(dokka.NoticeError):
            dokka.load_bundle(self.bundle)
        self.manifest["files"][0]["path"] = "index.md"
        self.save_manifest()
        p = self.bundle / "licenses/component.txt"
        p.unlink()
        p.symlink_to(self.docs / "index.html")
        with self.assertRaises(dokka.NoticeError):
            dokka.load_bundle(self.bundle)

    def test_archive_must_deliver_identical_notice_bytes(self):
        for kwargs in [{"excluded": [dokka.PREFIX + "licenses/component.txt"]},
                       {"overrides": {dokka.PREFIX + "licenses/component.txt": b"rewritten"}},
                       {"extra": {dokka.PREFIX + "extra.txt": b"extra"}}]:
            with self.subTest(kwargs=kwargs):
                with self.assertRaises(dokka.NoticeError):
                    dokka.verify_archive(self.archive(**kwargs), "core", self.bundle)

    def test_archive_must_have_the_readable_notice_page_at_its_documentation_root(self):
        for kwargs in [{"excluded": ["third-party-notices.html"]},
                       {"overrides": {"third-party-notices.html": b"changed page"}}]:
            with self.subTest(kwargs=kwargs):
                with self.assertRaises(dokka.NoticeError):
                    dokka.verify_archive(self.archive(**kwargs), "core", self.bundle)

    def test_archive_rejects_traversal_symlinks_duplicates_and_bounds(self):
        p = self.archive(extra={"../outside": b"x"})
        with self.assertRaises(dokka.NoticeError):
            dokka.verify_archive(p, "core", self.bundle)
        p = self.archive()
        with zipfile.ZipFile(p, "a") as target:
            info = zipfile.ZipInfo("linked")
            info.create_system = 3
            info.external_attr = (stat.S_IFLNK | 0o777) << 16
            target.writestr(info, "index.html")
        with self.assertRaises(dokka.NoticeError):
            dokka.verify_archive(p, "core", self.bundle)
        p = self.archive()
        with zipfile.ZipFile(p, "a") as target:
            with self.assertWarns(UserWarning):
                target.writestr("index.html", b"duplicate")
        with self.assertRaises(dokka.NoticeError):
            dokka.verify_archive(p, "core", self.bundle)
        with patch.object(dokka, "MAX_TOTAL", 16):
            with self.assertRaises(dokka.NoticeError):
                dokka.verify_archive(self.archive(), "core", self.bundle)


if __name__ == "__main__":
    unittest.main()
