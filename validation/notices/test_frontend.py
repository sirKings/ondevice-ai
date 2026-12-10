import json
import io
import tarfile
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import warnings
import zipfile
import zlib

import frontend


class SourceMapTests(unittest.TestCase):
    def source_map(self, **updates):
        value = {"version": 3, "file": "main.js", "sources": ["webpack://search/./src/main/root.ts"],
                 "sourcesContent": ["x"], "names": [], "mappings": "AAAA", "sourceRoot": ""}
        value.update(updates)
        return value

    def test_only_referenced_source_indices_count_as_mapped(self):
        value = self.source_map(sources=["one", "two"], sourcesContent=["x", "x"])
        counts, segments = frontend.mapped_sources(value, b"x")
        self.assertEqual({0: 1}, counts)
        self.assertEqual(1, segments)

    def test_delta_source_indices_and_generated_columns(self):
        value = self.source_map(sources=["one", "two"], sourcesContent=["x", "x"], mappings="AAAA,CCAA")
        counts, _ = frontend.mapped_sources(value, b"xx")
        self.assertEqual({0: 1, 1: 1}, counts)

    def test_generated_only_segment_has_no_source_reference(self):
        counts, segments = frontend.mapped_sources(self.source_map(mappings="A"), b"x")
        self.assertEqual({}, counts)
        self.assertEqual(1, segments)

    def test_generated_columns_use_utf16_units(self):
        counts, _ = frontend.mapped_sources(self.source_map(mappings="EAAA"), "😀".encode())
        self.assertEqual({0: 1}, counts)

    def test_rejects_invalid_or_unterminated_vlq(self):
        for mapping in ["!", "g", "AA", "ggggggggggggggggA"]:
            with self.subTest(mapping=mapping), self.assertRaises(frontend.FrontendError):
                frontend.mapped_sources(self.source_map(mappings=mapping), b"x")

    def test_rejects_out_of_bounds_positions_and_name_indices(self):
        for mapping in ["ACAA", "AACA", "AAAE", "EAAA", "AAAAA", "CAAA,DAAA"]:
            with self.subTest(mapping=mapping), self.assertRaises(frontend.FrontendError):
                frontend.mapped_sources(self.source_map(mappings=mapping), b"x")

    def test_source_and_name_deltas_survive_new_generated_line(self):
        value = self.source_map(sources=["unused", "mapped"], names=["a", "b"],
                                sourcesContent=["x", "xx"], mappings="ACACC;AAADA")
        counts, segments = frontend.mapped_sources(value, b"x\nx")
        self.assertEqual({1: 2}, counts)
        self.assertEqual(2, segments)

    def test_rejects_missing_contents_indexed_maps_and_source_root(self):
        for updates in [{"sourcesContent": []}, {"sourcesContent": [None]}, {"sections": []}, {"sourceRoot": "/tmp"}]:
            with self.subTest(updates=updates), self.assertRaises(frontend.FrontendError):
                frontend.mapped_sources(self.source_map(**updates), b"x")

    def test_duplicate_and_nonfinite_json_rejected(self):
        for raw in [b'{"version":3,"version":3}', b'{"version":NaN}', b'{"version":1e999}']:
            with self.subTest(raw=raw), self.assertRaises(frontend.FrontendError):
                frontend.strict_json(raw)


class AttributionTests(unittest.TestCase):
    def setUp(self):
        self.packages = {"node_modules/webpack": {"version": "5.94.0"},
                         "node_modules/style-loader": {"version": "4.0.0"},
                         "node_modules/@scope/ui/node_modules/style-loader": {"version": "3.3.4"}}

    def test_nested_package_resolves_longest_lock_path(self):
        row = frontend.classify("webpack://search/./node_modules/@scope/ui/node_modules/style-loader/dist/runtime.js", self.packages)
        self.assertEqual("style-loader", row["package"])
        self.assertEqual("3.3.4", row["version"])
        self.assertEqual("package/dist/runtime.js", row["originalMember"])

    def test_virtual_webpack_runtime_is_explicit_not_discarded(self):
        row = frontend.classify("webpack://search/webpack/runtime/global", self.packages)
        self.assertEqual("webpack-generated-runtime", row["kind"])
        self.assertEqual("webpack", row["package"])
        self.assertEqual("5.94.0", row["version"])
        self.assertIsNone(row["originalMember"])

    def test_unknown_source_remains_unclassified(self):
        row = frontend.classify("webpack://search/./node_modules/unknown/index.js", self.packages)
        self.assertEqual("unclassified-source", row["kind"])
        self.assertNotIn("package", row)

    def test_traversal_and_foreign_scope_rejected(self):
        for source in ["webpack://search/./node_modules/../private", "file:///tmp/private", "webpack://other/./src/main/root.ts"]:
            with self.subTest(source=source), self.assertRaises(frontend.FrontendError):
                frontend.classify(source, self.packages)

    def test_query_suffix_does_not_change_package_member(self):
        row = frontend.classify("webpack://search/./node_modules/style-loader/dist/runtime.js?1234", self.packages)
        self.assertEqual("package/dist/runtime.js", row["originalMember"])

    def test_mismatch_never_uses_source_map_or_original_lookup(self):
        def forbidden(_):
            self.fail("Original sources cannot justify a mismatched production bundle")
        row = frontend.analyze_asset("main.js", b"production", b"different", b"malformed map", {}, set(), forbidden)
        self.assertFalse(row["bytesMatch"])
        self.assertFalse(row["sourceMapAnalyzed"])
        self.assertNotIn("sources", row)

    def test_unmapped_rows_retained_and_transformed_content_reported(self):
        generated = b"x\n//# sourceMappingURL=main.js.map"
        source_map = {"version": 3, "file": "main.js", "sources": ["webpack://search/./node_modules/style-loader/dist/runtime.js",
                      "webpack://search/./src/main/unused.ts"], "sourcesContent": ["x", "unused"],
                      "names": [], "mappings": "AAAA"}
        row = frontend.analyze_asset("main.js", generated, generated, json.dumps(source_map).encode(), self.packages,
                                     set(), lambda _: b"original")
        self.assertEqual(1, row["mappedSourceCount"])
        self.assertEqual(1, row["unmappedSourceCount"])
        self.assertEqual(0, row["sources"][1]["mappedSegmentCount"])
        self.assertFalse(row["sources"][0]["sourceContentMatchesOriginalFile"])
        self.assertFalse(row["sources"][0]["retainedNoticeRecordFound"])

    def test_map_file_and_reference_are_bound(self):
        value = {"version": 3, "file": "other.js", "sources": [], "sourcesContent": [], "names": [], "mappings": ""}
        for generated in [b"x", b"x\n//# sourceMappingURL=main.js.map"]:
            with self.subTest(generated=generated), self.assertRaises(frontend.FrontendError):
                frontend.analyze_asset("main.js", generated, generated, json.dumps(value).encode(), {}, set(), lambda _: None)


class ArchiveTests(unittest.TestCase):
    def archive(self, rows):
        buffer = io.BytesIO()
        with tarfile.open(fileobj=buffer, mode="w:gz") as archive:
            for name, kind, raw in rows:
                member = tarfile.TarInfo(name)
                member.type = kind
                if kind == tarfile.REGTYPE:
                    member.size = len(raw)
                archive.addfile(member, io.BytesIO(raw) if kind == tarfile.REGTYPE else None)
        return buffer.getvalue()

    def test_original_package_file_bytes_returned_without_extraction(self):
        raw = self.archive([("package/LICENSE", tarfile.REGTYPE, b"original\r\n")])
        self.assertEqual(b"original\r\n", frontend.package_member(raw, "package/LICENSE"))
        self.assertIsNone(frontend.package_member(raw, "package/missing"))

    def test_duplicate_and_symlink_selected_members_rejected(self):
        for rows in [[("package/LICENSE", tarfile.SYMTYPE, b"")],
                     [("package/LICENSE", tarfile.REGTYPE, b"one"), ("package/LICENSE", tarfile.REGTYPE, b"two")]]:
            with self.subTest(rows=rows), self.assertRaises(frontend.FrontendError):
                frontend.package_member(self.archive(rows), "package/LICENSE")

    def test_member_traversal_rejected(self):
        with self.assertRaises(frontend.FrontendError):
            frontend.package_member(b"", "package/../private")

    def test_expanded_member_bound_applies_before_reading(self):
        raw = self.archive([("package/large", tarfile.REGTYPE, b"12345678")])
        with mock.patch.object(frontend, "MAX_INPUT", 4), self.assertRaises(frontend.FrontendError):
            frontend.package_member(raw, "package/large")

    def test_pax_metadata_expansion_is_bounded_before_tar_parsing(self):
        buffer = io.BytesIO()
        with tarfile.open(fileobj=buffer, mode="w:gz", format=tarfile.PAX_FORMAT) as archive:
            member = tarfile.TarInfo("package/LICENSE")
            member.pax_headers = {"comment": "x" * 40000}
            archive.addfile(member, io.BytesIO(b""))
        with mock.patch.object(frontend, "MAX_TAR_EXPANDED", 20000), self.assertRaisesRegex(frontend.FrontendError, "package_expansion_bound"):
            frontend.package_member(buffer.getvalue(), "package/LICENSE")

    def test_archive_package_identity_must_match_lock(self):
        for raw in [b'{"name":"other","version":"1.0.0"}', b'{"name":"expected","version":"2.0.0"}']:
            with self.subTest(raw=raw), self.assertRaises(frontend.FrontendError):
                frontend.package_identity(raw, "expected", "1.0.0")

    def test_duplicate_selected_zip_member_rejected(self):
        buffer = io.BytesIO()
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(buffer, "w") as archive:
                archive.writestr("file", b"one")
                archive.writestr("file", b"two")
        with zipfile.ZipFile(io.BytesIO(buffer.getvalue())) as archive, self.assertRaises(frontend.FrontendError):
            frontend.unique_zip_member(archive, "file")


class ProvenanceTests(unittest.TestCase):
    def original(self):
        return {"lockfileVersion": 3, "packages": {"": {"name": "search"},
                "node_modules/runtime": {"version": "1.0.0", "resolved": "https://registry.npmjs.org/runtime/-/runtime-1.0.0.tgz",
                                         "integrity": "sha512-original"},
                "node_modules/loader": {"version": "2.0.0", "dependencies": {"runtime": "^1"}}}}

    def supplemented(self):
        value = self.original()
        value["packages"]["node_modules/loader"].update(resolved="https://registry.npmjs.org/loader/-/loader-2.0.0.tgz",
                                                      integrity="sha512-" + "A" * 86 + "==")
        return value

    def test_overlay_can_only_fill_originally_absent_integrity_fields(self):
        self.assertEqual(["node_modules/loader"], frontend.validate_lock(self.original(), self.supplemented()))

    def test_lock_version_graph_existing_pins_and_extra_fields_cannot_change(self):
        for mutation in [lambda x: x["packages"]["node_modules/loader"].update(version="3.0.0"),
                         lambda x: x["packages"]["node_modules/runtime"].update(integrity="changed"),
                         lambda x: x["packages"]["node_modules/loader"].update(extra="unexpected"),
                         lambda x: x["packages"].pop("node_modules/runtime")]:
            value = self.supplemented();mutation(value)
            with self.subTest(value=value), self.assertRaises(frontend.FrontendError):
                frontend.validate_lock(self.original(), value)

    def proof(self):
        return {"schemaVersion": 1, "kind": "operator-recorded-dokka-frontend-reconstruction", "status": "passed",
                "independentBuildAttestation": False, "inputs": {"lock": "bound"}, "assets": {"main.js": "map digest"},
                "supplementedOriginalLockPaths": ["loader"],
                "toolVersions": {"nodeObserved": "v20.10.0", "npmObserved": "10.2.3", "webpack": "5.94.0",
                                 "dokkaSourceExpectedNode": "20.16.0"}}

    def test_build_proof_digest_and_map_binding_required(self):
        raw = json.dumps(self.proof()).encode()
        frontend.build_proof(raw, frontend.sha256(raw), {"lock": "bound"}, {"main.js": "map digest"}, ["loader"])
        for expected, assets in [("0" * 64, {"main.js": "map digest"}),
                                 (frontend.sha256(raw), {"main.js": "different map digest"})]:
            with self.subTest(expected=expected, assets=assets), self.assertRaises(frontend.FrontendError):
                frontend.build_proof(raw, expected, {"lock": "bound"}, assets, ["loader"])

    def arguments(self, output):
        result = []
        for name in ["archive", "source-archive", "rebuilt-directory", "lock", "notice-manifest", "package-cache", "build-proof"]:
            result += ["--" + name, "unused"]
        return result + ["--output", str(output), "--expected-build-proof-sha256", "0" * 64]

    def test_cli_error_is_closed_and_does_not_print_private_paths(self):
        for error in [OSError("private path detail"), EOFError("truncated gzip detail"), zlib.error("invalid gzip detail")]:
            with self.subTest(error=type(error).__name__), tempfile.TemporaryDirectory() as temporary:
                with mock.patch.object(frontend, "review", side_effect=error):
                    output = io.StringIO()
                    with mock.patch("sys.stdout", output):
                        self.assertEqual(2, frontend.main(self.arguments(Path(temporary).resolve() / "report.json")))
                    self.assertEqual({"status": "rejected", "classification": "invalid-or-unavailable-evidence"}, json.loads(output.getvalue()))

    def test_symlink_output_ancestor_rejected_before_review(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary).resolve();(root / "real").mkdir();(root / "link").symlink_to(root / "real", target_is_directory=True)
            with mock.patch.object(frontend, "review") as review, mock.patch("sys.stdout", io.StringIO()):
                self.assertEqual(2, frontend.main(self.arguments(root / "link/report.json")))
                review.assert_not_called()

    def test_cli_reports_nonzero_for_notice_or_classification_gaps(self):
        for missing, unknown in [([{"package": "missing", "version": "1"}], 0), ([], 1)]:
            result = {"status": "byte-matched-source-maps-reviewed", "mappedComponentCount": 1,
                      "mappedComponentsWithoutRetainedNoticeRecord": missing, "unclassifiedMappedSourceCount": unknown}
            with self.subTest(missing=missing, unknown=unknown), tempfile.TemporaryDirectory() as temporary:
                with mock.patch.object(frontend, "review", return_value=result), mock.patch("sys.stdout", io.StringIO()):
                    self.assertEqual(1, frontend.main(self.arguments(Path(temporary).resolve() / "report.json")))

    def test_cli_does_not_overwrite_existing_output(self):
        result = {"status": "byte-matched-source-maps-reviewed", "mappedComponentCount": 1,
                  "mappedComponentsWithoutRetainedNoticeRecord": [], "unclassifiedMappedSourceCount": 0}
        with tempfile.TemporaryDirectory() as temporary:
            output = Path(temporary).resolve() / "report.json";output.write_text("keep")
            with mock.patch.object(frontend, "review", return_value=result), mock.patch("sys.stdout", io.StringIO()):
                self.assertEqual(2, frontend.main(self.arguments(output)))
            self.assertEqual("keep", output.read_text())


if __name__ == "__main__":
    unittest.main()
