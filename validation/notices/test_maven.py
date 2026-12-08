import contextlib
import copy
import hashlib
import io
import json
from pathlib import Path
import stat
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile

import maven


def archive(entries, compression=zipfile.ZIP_STORED):
    buffer = io.BytesIO()
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", UserWarning)
        with zipfile.ZipFile(buffer, "w", compression=compression) as result:
            for name, raw in entries:
                result.writestr(name, raw)
    return buffer.getvalue()


class MavenNoticeTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.cache = self.root / "cache"
        self.cache.mkdir()
        pom = b"<project><licenses><license><name>Fixture declaration</name></license></licenses><developers><developer><name>Do not copy POM contacts</name></developer></developers></project>"
        sha = hashlib.sha256(pom).hexdigest()
        (self.root / "poms").mkdir()
        (self.root / "poms" / (sha + ".pom")).write_bytes(pom)
        self.component = {"id": "maven:example.library:engine:1.2.3", "kind": "external_module",
                          "group": "example.library", "name": "engine", "version": "1.2.3",
                          "pom": {"status": "RESOLVED", "relativePath": "poms/" + sha + ".pom",
                                  "sha256": sha, "sizeBytes": len(pom)}}
        project = {"id": "project::core", "kind": "project", "projectPath": ":core"}
        self.graph = {"id": ":core|android|runtime", "project": ":core", "target": "android",
                      "configuration": "androidRuntimeClasspath", "role": "runtime",
                      "rootComponentId": project["id"], "components": [project, self.component],
                      "edges": [{"from": project["id"], "to": self.component["id"], "constraint": False}],
                      "artifacts": []}
        self.inventory = {"schemaVersion": 1, "status": "RESOLVED", "failures": [],
                          "coverage": [{"project": ":core", "target": "android", "role": "runtime",
                                        "configuration": "androidRuntimeClasspath", "status": "SELECTED"}],
                          "project": {"name": "fixture", "version": "0.1.0"},
                          "graphs": [self.graph], "components": [self.component]}
        self.input = self.root / "inventory.json"
        self.output = self.root / "result"

    def selected(self, raw, artifact_type="aar"):
        directory = self.cache / "example.library" / "engine" / "1.2.3" / ("a" * 40)
        directory.mkdir(parents=True, exist_ok=True)
        path = directory / ("engine-1.2.3." + artifact_type)
        path.write_bytes(raw)
        self.graph["artifacts"] = [{"componentId": self.component["id"], "type": artifact_type,
                                    "sizeBytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()}]
        return path

    def run_collect(self, summary=None):
        self.input.write_text(json.dumps(self.inventory))
        return maven.collect(self.input, self.cache, summary)

    def cli(self, extra=()):
        self.input.write_text(json.dumps(self.inventory))
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            code = maven.main(["--inventory", str(self.input), "--cache-root", str(self.cache),
                               "--output", str(self.output), *extra])
        return code, stdout.getvalue(), stderr.getvalue()

    def second_graph(self):
        other = copy.deepcopy(self.graph)
        other.update(id=":core|jvm|runtime", target="jvm", configuration="jvmRuntimeClasspath")
        self.inventory["graphs"].append(other)
        self.inventory["coverage"].append({"project": ":core", "target": "jvm", "role": "runtime",
                                           "configuration": "jvmRuntimeClasspath", "status": "SELECTED"})
        return other

    def test_duplicate_occurrences_nested_members_and_exact_content_are_preserved(self):
        inner = archive([("META-INF/LICENSE", b"first\r\n"), ("META-INF/LICENSE", b"second\n")])
        self.selected(archive([("NOTICE", b"same\n"), ("NOTICE", b"same\n"),
                               ("classes.jar", inner), ("libs/helper.jar", archive([("LICENSE", b"\xff\x00")]))]))
        report, texts = self.run_collect()
        candidates = report["artifacts"][0]["candidates"]
        self.assertEqual(len(candidates), 5)
        self.assertEqual(len(texts), 4)
        self.assertEqual([item["memberIndexes"] for item in candidates], [[0], [1], [2, 0], [2, 1], [3, 0]])
        self.assertEqual(candidates[2]["memberPath"], ["classes.jar", "META-INF/LICENSE"])
        self.assertEqual(texts[candidates[2]["sha256"]], b"first\r\n")
        self.assertEqual(texts[candidates[-1]["sha256"]], b"\xff\x00")
        self.assertEqual(candidates[-1]["encoding"], "unverified-non-utf8")
        self.assertEqual(report["counts"]["duplicateMemberOccurrenceCount"], 2)
        self.assertEqual(report["counts"]["nestedArchiveCount"], 2)

    def test_statuses_distinguish_absence_empty_index_only_and_candidates(self):
        cases = [([], "NO_CANDIDATE"), ([("third_party_licenses.txt", b""),
                                          ("third_party_licenses.json", b"{}\n")], "EMPTY_BUNDLE"),
                 ([("third_party_licenses.json", b'{"fixture": [0, 7]}')], "INDEX_ONLY"),
                 ([("LICENSE-2.0.txt", b"fixture text")], "CANDIDATES_FOUND")]
        for entries, expected in cases:
            with self.subTest(status=expected):
                self.selected(archive(entries))
                report, _ = self.run_collect()
                self.assertEqual(report["artifacts"][0]["status"], expected)
                self.assertEqual(report["coordinates"][0]["status"], expected)
        self.graph["artifacts"] = []
        report, _ = self.run_collect()
        self.assertEqual(report["coordinates"][0]["status"], "METADATA_ONLY")

    def test_graph_membership_remains_distinct_while_matching_archive_once(self):
        self.selected(archive([("LICENSE", b"fixture")]))
        self.second_graph()
        report, _ = self.run_collect()
        self.assertEqual(report["counts"]["graphCount"], 2)
        self.assertEqual(report["counts"]["artifactGraphInstanceCount"], 2)
        self.assertEqual(report["counts"]["distinctArtifactCount"], 1)
        self.assertEqual(report["artifacts"][0]["graphIds"], [":core|android|runtime", ":core|jvm|runtime"])
        self.assertEqual(report["coordinates"][0]["directPomStatus"], "DECLARED_NOT_LEGALLY_REVIEWED")
        serialized = json.dumps(report)
        self.assertNotIn("Do not copy POM contacts", serialized)
        self.assertNotIn(str(self.cache), serialized)
        self.assertFalse(report["licenseReviewComplete"])
        self.assertFalse(report["securityComplete"])

    def test_inconsistent_repeated_artifact_size_is_rejected(self):
        self.selected(archive([]))
        self.second_graph()["artifacts"][0]["sizeBytes"] += 1
        with self.assertRaises(maven.NoticeError):
            self.run_collect()

    def test_missing_tampered_and_ambiguous_cache_bytes_fail_closed(self):
        raw = archive([("LICENSE", b"fixture")])
        path = self.selected(raw)
        path.unlink()
        with self.assertRaises(maven.NoticeError):
            self.run_collect()
        path.write_bytes(b"x" * len(raw))
        with self.assertRaises(maven.NoticeError):
            self.run_collect()
        path.write_bytes(raw)
        (path.parent / "same-bytes.aar").write_bytes(raw)
        with self.assertRaises(maven.NoticeError):
            self.run_collect()

    def test_empty_cache_buckets_are_bounded_before_sorting(self):
        self.selected(archive([]))
        directory = self.cache / "example.library" / "engine" / "1.2.3"
        for number in range(3):
            (directory / str(number)).mkdir()
        with patch.object(maven, "MAX_CACHE_FILES", 3), self.assertRaises(maven.NoticeError):
            self.run_collect()

    def test_cache_symlinks_are_rejected(self):
        path = self.selected(archive([]))
        raw = path.read_bytes()
        path.unlink()
        source = self.root / "outside.aar"
        source.write_bytes(raw)
        path.symlink_to(source)
        with self.assertRaises(maven.NoticeError):
            self.run_collect()
        path.unlink()
        path.write_bytes(raw)
        parent = path.parent.parent
        moved = parent.with_name("moved")
        parent.rename(moved)
        parent.symlink_to(moved, target_is_directory=True)
        with self.assertRaises(maven.NoticeError):
            self.run_collect()

    def test_pom_tampering_and_summary_disagreement_are_rejected(self):
        self.selected(archive([]))
        _, summary, _ = maven._SBOM.build(self.inventory, self.root)
        summary_path = self.root / "summary.json"
        summary_path.write_text(json.dumps(summary))
        self.run_collect(summary_path)
        summary["artifactGraphInstanceCount"] += 1
        summary_path.write_text(json.dumps(summary))
        with self.assertRaises(maven.NoticeError):
            self.run_collect(summary_path)
        (self.root / self.component["pom"]["relativePath"]).write_bytes(b"<project/>")
        with self.assertRaises(maven._SBOM.InventoryError):
            self.run_collect()

    def test_duplicate_inventory_keys_are_rejected(self):
        self.input.write_text('{"schemaVersion": 1, "schemaVersion": 1}')
        with self.assertRaises(maven._SBOM.InventoryError):
            maven.collect(self.input, self.cache)

    def test_unsafe_paths_are_rejected_even_when_not_notice_candidates(self):
        for name in ("../escape", "/absolute", "a/../escape", "a\\escape", "C:escape", "a//b", "./b", "line\nbreak"):
            with self.subTest(name=name):
                self.selected(archive([(name, b"fixture")]))
                with self.assertRaises(maven.NoticeError):
                    self.run_collect()
        raw = archive([("LICENXbad", b"fixture")]).replace(b"LICENXbad", b"LICEN\x00bad")
        self.selected(raw)
        with self.assertRaises(maven.NoticeError):
            self.run_collect()

    def test_archive_symlink_and_unsupported_compression_are_rejected(self):
        info = zipfile.ZipInfo("LICENSE")
        info.create_system = 3
        info.external_attr = (stat.S_IFLNK | 0o777) << 16
        self.selected(archive([(info, b"target")]))
        with self.assertRaises(maven.NoticeError):
            self.run_collect()
        self.selected(archive([("LICENSE", b"fixture")], zipfile.ZIP_BZIP2))
        with self.assertRaises(maven.NoticeError):
            self.run_collect()

    def test_slash_directory_with_regular_file_mode_is_supported_without_extracting_paths(self):
        info = zipfile.ZipInfo("fixture/")
        info.create_system = 3
        info.external_attr = (stat.S_IFREG | 0o666) << 16
        self.selected(archive([(info, b""), ("fixture/LICENSE", b"fixture")]))
        report, texts = self.run_collect()
        self.assertEqual(report["artifacts"][0]["status"], "CANDIDATES_FOUND")
        self.assertEqual(list(texts.values()), [b"fixture"])
        info.external_attr = 0xffff << 16
        self.selected(archive([(info, b""), ("fixture/LICENSE", b"fixture")]))
        self.assertEqual(self.run_collect()[0]["artifacts"][0]["status"], "CANDIDATES_FOUND")

    def test_expansion_candidate_and_member_count_bounds(self):
        cases = [("MAX_MEMBER", 20, archive([("plain", b"a" * 21)])),
                 ("MAX_RATIO", 2, archive([("plain", b"a" * 1000)], zipfile.ZIP_DEFLATED)),
                 ("MAX_EXPANDED_ARCHIVE", 15, archive([("a", b"a" * 8), ("b", b"b" * 8)])),
                 ("MAX_TEXT", 3, archive([("LICENSE", b"long")])),
                 ("MAX_MEMBERS", 1, archive([("a", b""), ("b", b"")])),
                 ("MAX_RETAINED", 3, archive([("LICENSE", b"long")])),
                 ("MAX_TEXT_TOTAL", 3, archive([("LICENSE", b"long")]))]
        for constant, maximum, raw in cases:
            with self.subTest(bound=constant), patch.object(maven, constant, maximum):
                self.selected(raw)
                with self.assertRaises(maven.NoticeError):
                    self.run_collect()

    def test_nested_archive_limits_and_uninspected_archives_are_explicit(self):
        inner = archive([("LICENSE", b"fixture")])
        self.selected(archive([("classes.jar", archive([("libs/deeper.jar", inner)]))]))
        with self.assertRaises(maven.NoticeError):
            self.run_collect()
        self.selected(archive([("classes.jar", inner), ("libs/helper.jar", inner)]))
        with patch.object(maven, "MAX_NESTED_ARCHIVES", 1), self.assertRaises(maven.NoticeError):
            self.run_collect()
        self.selected(archive([("other.jar", inner), ("META-INF/third_party.fixture.kotlin_module", b"data")]))
        report, texts = self.run_collect()
        self.assertEqual(report["counts"]["uninspectedNestedArchiveCount"], 1)
        self.assertEqual(report["artifacts"][0]["uninspectedNestedArchives"],
                         [{"memberPath": ["other.jar"], "memberIndexes": [0]}])
        self.assertEqual(report["artifacts"][0]["status"], "NO_CANDIDATE")
        self.assertEqual(texts, {})

    def test_candidate_crc_failure_does_not_create_output_or_leak_paths(self):
        raw = archive([("LICENSE", b"fixture-notice")]).replace(b"fixture-notice", b"fixture-broken")
        self.selected(raw)
        code, _, stderr = self.cli()
        self.assertEqual(code, 2)
        self.assertFalse(self.output.exists())
        self.assertNotIn(str(self.root), stderr)
        self.assertNotIn("fixture-broken", stderr)

    def test_output_receipt_verifies_every_retained_byte_and_report(self):
        self.selected(archive([("NOTICE", b"fixture\r\n"), ("LICENSE", b"")]))
        self.assertEqual(self.cli()[0], 0)
        report = json.loads((self.output / "report.json").read_text())
        receipt = json.loads((self.output / "receipt.json").read_text())
        for item in [receipt["report"], *receipt["files"]]:
            raw = (self.output / item["path"]).read_bytes()
            self.assertEqual(hashlib.sha256(raw).hexdigest(), item["sha256"])
            self.assertEqual(len(raw), item["sizeBytes"])
        self.assertEqual(receipt["counts"], report["counts"])
        self.assertEqual(self.cli()[0], 2)
        self.assertEqual(json.loads((self.output / "receipt.json").read_text()), receipt)

    def test_output_paths_and_content_integrity_are_checked_before_writing(self):
        self.selected(archive([("LICENSE", b"fixture")]))
        report, texts = self.run_collect()
        changed = dict(texts)
        changed[next(iter(changed))] = b"changed"
        with self.assertRaises(maven.NoticeError):
            maven.write_output(self.output, report, changed)
        self.assertFalse(self.output.exists())
        report["artifacts"][0]["candidates"][0]["textPath"] = "../escape"
        with self.assertRaises(maven.NoticeError):
            maven.write_output(self.output, report, texts)
        self.assertFalse(self.output.exists())
        self.output.symlink_to(self.root / "missing")
        self.assertEqual(self.cli()[0], 2)
        self.assertTrue(self.output.is_symlink())
        self.output.unlink()
        self.output = self.root / "missing-parent" / "result"
        self.assertEqual(self.cli()[0], 2)
        self.assertFalse(self.output.parent.exists())

    def test_output_symlink_ancestor_is_rejected(self):
        self.selected(archive([]))
        destination = self.root / "destination"
        (destination / "nested").mkdir(parents=True)
        link = self.root / "link"
        link.symlink_to(destination, target_is_directory=True)
        self.output = link / "nested" / "result"
        self.assertEqual(self.cli()[0], 2)
        self.assertFalse((destination / "nested" / "result").exists())


if __name__ == "__main__":
    unittest.main()
