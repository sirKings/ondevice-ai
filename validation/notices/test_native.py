"""Offline contract and adversarial ZIP tests for native notice collection."""

import copy
from contextlib import redirect_stderr, redirect_stdout
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import stat
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile


SPEC = importlib.util.spec_from_file_location("native_notices", Path(__file__).with_name("native.py"))
native = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(native)
ROOT = Path(__file__).resolve().parents[2]


def zipped(entries, compression=zipfile.ZIP_STORED):
    output = io.BytesIO()
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", UserWarning)
        with zipfile.ZipFile(output, "w", compression=compression) as target:
            for name, data in entries:
                target.writestr(name, data)
    return output.getvalue()


def digest_record(data):
    return {"sizeBytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}


class NativeNoticesTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        self.output = self.root / "new-evidence"
        self.inventory = json.loads((ROOT / "validation/dependencies/native-components.json").read_text())
        self.lite = native.component(self.inventory, "litert-lm-apple")
        self.onnx = native.component(self.inventory, "onnxruntime-apple")
        self.lite_entries = []
        self.nested = {}
        for s in self.lite["slices"]:
            entries = [("duplicate.html", b"first exact notice\r\n"), ("duplicate.html", b"second exact notice\n")]
            entries += [("notice-%03d.html" % i, b"<html>retained notice</html>\n") for i in range(2, native.SLICE_COUNTS[s["id"]])]
            self.nested[s["id"]] = entries
            counts = {}
            s["noticeEntries"] = []
            for name, data in entries:
                counts[name] = counts.get(name, 0) + 1
                s["noticeEntries"].append({"name": name, "occurrence": counts[name], **digest_record(data)})
            s["uniqueEntryNameCount"] = len(counts)
            license_data = b"Apache and supplied copyright\r\n"
            s["license"].update(digest_record(license_data))
            self.lite_entries.append((self.prefix(s["id"]) + "LICENSE", license_data))
            self.set_nested(s["id"], entries)
        self.lite_entries.append(("CLiteRTLM.xcframework/SDK.bin", b"DO NOT COPY NATIVE SDK BINARY"))
        self.onnx_entries = [("LICENSE", b"MIT copyright\r\npermission notice\r\n"),
                             ("ThirdPartyNotices.txt", b"Complete supplied third-party terms\r\n"),
                             ("runtimes/ios/native/SDK.bin", b"DO NOT COPY ONNX SDK BINARY")]
        for expected in self.onnx["retainedNotices"]:
            expected.update(digest_record(dict(self.onnx_entries)[expected["outerArchiveMember"]]))

    @staticmethod
    def prefix(slice_id):
        return "CLiteRTLM.xcframework/" + slice_id + "/CLiteRTLM.framework/"

    def set_nested(self, slice_id, entries, compression=zipfile.ZIP_STORED):
        member = self.prefix(slice_id) + "third_party_licenses.bundle/oss_licenses.zip"
        data = zipped(entries, compression)
        self.lite_entries = [(name, value) for name, value in self.lite_entries if name != member]
        self.lite_entries.append((member, data))
        s = next(s for s in self.lite["slices"] if s["id"] == slice_id)
        s["noticesArchive"].update(digest_record(data))

    def inputs(self):
        lite_data, onnx_data = zipped(self.lite_entries), zipped(self.onnx_entries)
        self.lite_path, self.onnx_path = self.root / "lite.zip", self.root / "onnx.nupkg"
        self.lite_path.write_bytes(lite_data)
        self.onnx_path.write_bytes(onnx_data)
        lite_pin = (len(lite_data), native.sha256(lite_data))
        onnx_pin = (len(onnx_data), native.sha256(onnx_data))
        self.lite["archiveSha256Pin"], self.lite["compressedArchiveSizeBytes"] = lite_pin[1], lite_pin[0]
        self.onnx["outerArchive"].update(digest_record(onnx_data))
        self.inventory_path = self.root / "inventory.json"
        self.inventory_path.write_text(json.dumps(self.inventory))
        first, second = patch.object(native, "LITERT", lite_pin), patch.object(native, "ONNX", onnx_pin)
        first.start()
        second.start()
        self.addCleanup(first.stop)
        self.addCleanup(second.stop)

    def collect(self):
        return native.collect(self.lite_path, self.onnx_path, self.inventory_path, self.output)

    def assert_rejected(self, pattern):
        self.inputs()
        with self.assertRaisesRegex(native.NoticeError, pattern):
            self.collect()
        self.assertFalse(self.output.exists())

    def test_production_inventory_matches_frozen_pins(self):
        inventory = json.loads((ROOT / "validation/dependencies/native-components.json").read_text())
        lite, onnx = native.validate_inventory(inventory)
        self.assertEqual(lite["compressedArchiveSizeBytes"], 94534683)
        self.assertEqual(onnx["outerArchive"]["sizeBytes"], 125168387)

    def test_exact_notices_duplicate_occurrences_and_safe_content_addresses(self):
        self.inputs()
        result = self.collect()
        self.assertEqual(result["recordCount"], 361)
        self.assertEqual(result["nestedNoticeCount"], 355)
        self.assertFalse(result["legalClearance"])
        manifest = json.loads((self.output / "manifest.json").read_text())
        self.assertFalse(manifest["sourceMappingComplete"])
        self.assertFalse(manifest["finalDistributionVerified"])
        nested = [r for r in manifest["records"] if r.get("slice") == "ios-arm64" and r["sourceMember"] == "duplicate.html"]
        self.assertEqual([r["occurrence"] for r in nested], [1, 2])
        self.assertNotEqual(nested[0]["path"], nested[1]["path"])
        for record in manifest["records"]:
            data = (self.output / record["path"]).read_bytes()
            self.assertEqual(digest_record(data), {k: record[k] for k in ["sizeBytes", "sha256"]})
            self.assertEqual(Path(record["path"]).parts[0], "objects")
            self.assertNotIn(b"DO NOT COPY", data)
        self.assertNotIn(str(self.root), (self.output / "manifest.json").read_text())
        self.assertEqual((self.output / "index.md").read_text().count("]("), 362)

    def test_onnx_fulltexts_preserve_crlf(self):
        self.inputs()
        self.collect()
        manifest = json.loads((self.output / "manifest.json").read_text())
        for record in manifest["records"]:
            if record["component"] == "onnxruntime-apple":
                actual = (self.output / record["path"]).read_bytes()
                self.assertEqual(actual, dict(self.onnx_entries)[record["sourceMember"]])
                self.assertIn(b"\r\n", actual)

    def test_outer_hash_tampering_is_rejected(self):
        self.inputs()
        data = bytearray(self.lite_path.read_bytes())
        data[50] ^= 1
        self.lite_path.write_bytes(data)
        with self.assertRaisesRegex(native.NoticeError, "digest mismatch"):
            self.collect()
        self.assertFalse(self.output.exists())

    def test_missing_selected_member(self):
        self.onnx_entries = [x for x in self.onnx_entries if x[0] != "LICENSE"]
        self.assert_rejected("missing or ambiguous")

    def test_duplicate_outer_member(self):
        self.onnx_entries.append(("LICENSE", b"ambiguous"))
        self.assert_rejected("duplicate outer")

    def test_unselected_outer_traversal_member(self):
        self.onnx_entries.append(("../escape.txt", b"bad"))
        self.assert_rejected("unsafe ZIP member")

    def test_nested_traversal_member(self):
        self.set_nested("ios-arm64", [("../escape.html", b"bad")] + self.nested["ios-arm64"][1:])
        self.assert_rejected("unsafe ZIP member")

    def test_nested_mismatched_name(self):
        self.set_nested("ios-arm64", [("unexpected.html", b"first exact notice\r\n")] + self.nested["ios-arm64"][1:])
        self.assert_rejected("identity mismatch")

    def test_nested_hash_mismatch(self):
        self.set_nested("ios-arm64", [("duplicate.html", b"wrong exact notice\r\n")] + self.nested["ios-arm64"][1:])
        self.assert_rejected("digest mismatch")

    def test_nested_size_mismatch(self):
        self.set_nested("ios-arm64", [("duplicate.html", b"x")] + self.nested["ios-arm64"][1:])
        self.assert_rejected("size mismatch")

    def test_nested_ratio_bomb(self):
        self.set_nested("ios-arm64", [("duplicate.html", b"x" * 50000)] + self.nested["ios-arm64"][1:], zipfile.ZIP_DEFLATED)
        self.assert_rejected("ratio exceeds")

    def test_nested_member_size_bound(self):
        self.set_nested("ios-arm64", [("duplicate.html", b"x" * (native.MAX_TEXT + 1))] + self.nested["ios-arm64"][1:])
        self.assert_rejected("member exceeds size")

    def test_nested_total_expanded_size_bound(self):
        data = hashlib.shake_256(b"bounded fixture").digest(4096) * 15
        self.set_nested("ios-arm64", [(name, data) for name, _ in self.nested["ios-arm64"]], zipfile.ZIP_DEFLATED)
        self.assert_rejected("expanded size exceeds")

    def test_parser_normalized_nul_member_is_rejected(self):
        data = zipped([("valid.html", b"notice")]).replace(b"valid.html", b"v\x00lid.html")
        with zipfile.ZipFile(io.BytesIO(data)) as source:
            with self.assertRaisesRegex(native.NoticeError, "normalized by the parser"):
                native.zip_members(source, nested=True)

    def test_open_archive_descriptor_survives_path_replacement(self):
        self.inputs()
        original = self.lite_path.read_bytes()
        with native.pinned_archive(self.lite_path, native.LITERT) as source:
            replacement = self.root / "replacement.zip"
            replacement.write_bytes(b"different outer archive")
            replacement.replace(self.lite_path)
            self.assertEqual(source.read(), original)

    def test_outer_entry_count_bound(self):
        self.onnx_entries.extend(("extra-%d" % i, b"") for i in range(513))
        self.assert_rejected("member count")

    def test_nested_entry_count_bound(self):
        self.set_nested("ios-arm64", self.nested["ios-arm64"] + [("extra-%d.html" % i, b"x") for i in range(100)])
        self.assert_rejected("member count")

    def test_symlink_zip_member(self):
        info = zipfile.ZipInfo("link.html")
        info.create_system = 3
        info.external_attr = (stat.S_IFLNK | 0o777) << 16
        self.onnx_entries.append((info, b"../target"))
        self.assert_rejected("link or special")

    def test_unsupported_compression(self):
        info = zipfile.ZipInfo("bzip2.txt")
        info.compress_type = zipfile.ZIP_BZIP2
        self.onnx_entries.append((info, b"unsupported"))
        self.assert_rejected("unsupported ZIP compression")

    def test_unsafe_member_names(self):
        for name in ["/absolute", "../x", "a/../x", "a/./x", "a//x", "a\\x", "C:x", "x\x00y", "x\ny"]:
            with self.subTest(name=name), self.assertRaises(native.NoticeError):
                native.safe_member(name)

    def test_malformed_and_ambiguous_inventory(self):
        for mutate in [lambda p: p["components"].append(copy.deepcopy(native.component(p, "litert-lm-apple"))),
                       lambda p: native.component(p, "litert-lm-apple")["slices"].__setitem__(0, "bad"),
                       lambda p: native.component(p, "litert-lm-apple")["slices"][0]["noticeEntries"][0].update(occurrence=2),
                       lambda p: native.component(p, "onnxruntime-apple")["retainedNotices"].__setitem__(0, "bad")]:
            inventory = json.loads((ROOT / "validation/dependencies/native-components.json").read_text())
            mutate(inventory)
            with self.assertRaises(native.NoticeError):
                native.validate_inventory(inventory)

    def test_archive_symlink(self):
        self.inputs()
        link = self.root / "link.zip"
        link.symlink_to(self.lite_path)
        with self.assertRaisesRegex(native.NoticeError, "non-symlink"):
            native.collect(link, self.onnx_path, self.inventory_path, self.output)
        self.assertFalse(self.output.exists())

    def test_existing_output_is_never_overwritten(self):
        self.inputs()
        self.output.mkdir()
        marker = self.output / "keep"
        marker.write_text("unchanged")
        with self.assertRaisesRegex(native.NoticeError, "must be new"):
            self.collect()
        self.assertEqual(marker.read_text(), "unchanged")

    def test_symlink_output_parent(self):
        self.inputs()
        real, link = self.root / "real", self.root / "link"
        real.mkdir()
        link.symlink_to(real, target_is_directory=True)
        with self.assertRaisesRegex(native.NoticeError, "parent must not be a symlink"):
            native.collect(self.lite_path, self.onnx_path, self.inventory_path, link / "new")
        self.assertEqual(list(real.iterdir()), [])

    def test_oversized_inventory(self):
        self.inputs()
        self.inventory_path.write_bytes(b"x" * (native.MAX_INVENTORY + 1))
        with self.assertRaisesRegex(native.NoticeError, "bounded regular file"):
            self.collect()
        self.assertFalse(self.output.exists())

    def assert_cli_failure(self, expected, private_member="private-member.html"):
        argv = ["native.py", "--litert-archive", str(self.lite_path), "--onnx-archive", str(self.onnx_path),
                "--inventory", str(self.inventory_path), "--output", str(self.output)]
        stdout, stderr = io.StringIO(), io.StringIO()
        with patch.object(native.sys, "argv", argv), redirect_stdout(stdout), redirect_stderr(stderr):
            self.assertEqual(native.main(), 1)
        self.assertEqual(stdout.getvalue(), "")
        self.assertEqual(stderr.getvalue(), "Native notice collection failed: " + expected + "\n")
        self.assertNotIn(str(self.root), stderr.getvalue())
        self.assertNotIn(private_member, stderr.getvalue())
        self.assertFalse(self.output.exists())

    def test_cli_missing_input_does_not_print_private_path(self):
        self.inputs()
        self.lite_path.unlink()
        self.assert_cli_failure("archive must be a regular non-symlink file")

    def test_cli_output_permissions_do_not_print_private_path(self):
        self.inputs()
        error = PermissionError(13, "Permission denied", str(self.output))
        with patch.object(native.Path, "mkdir", side_effect=error):
            self.assert_cli_failure("input/output access failed")

    def test_cli_malformed_archive_is_sanitized(self):
        self.inputs()
        data = b"invalid archive with private-member.html"
        pin = (len(data), native.sha256(data))
        self.lite_path.write_bytes(data)
        self.lite["archiveSha256Pin"], self.lite["compressedArchiveSizeBytes"] = pin[1], pin[0]
        self.inventory_path.write_text(json.dumps(self.inventory))
        with patch.object(native, "LITERT", pin):
            self.assert_cli_failure("archive validation failed")

    def test_cli_zip_library_member_error_is_sanitized(self):
        self.inputs()
        error = zipfile.BadZipFile("Bad CRC-32 for file '/private/local/private-member.html'")
        with patch.object(native, "notice_plan", side_effect=error):
            self.assert_cli_failure("archive validation failed")


if __name__ == "__main__":
    unittest.main()
