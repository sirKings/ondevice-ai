from __future__ import annotations

import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import zipfile

import prepare_native_bridge as bridge


class NativeBridgeInputsTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.notice_texts = [b"MIT\r\nCopyright example\n", b'Third party $notice \\ "quoted"\n']
        self.entry = {
            "id": "onnxruntime-apple", "version": "1.24.3",
            "url": "https://example.invalid/official.nupkg",
            "outerArchive": {"sizeBytes": 1000, "sha256": "0" * 64},
            "innerArchive": {"member": "inner.zip", "sizeBytes": 8,
                             "sha256": hashlib.sha256(b"!<arch>\n").hexdigest()},
            "retainedNotices": [],
        }
        for name, raw in zip(("LICENSE", "ThirdPartyNotices.txt"), self.notice_texts):
            relative = "notices/" + name
            path = self.root / relative
            path.parent.mkdir(exist_ok=True)
            path.write_bytes(raw)
            self.entry["retainedNotices"].append({
                "retainedPath": relative, "sizeBytes": len(raw),
                "sha256": hashlib.sha256(raw).hexdigest(),
            })
        self.inventory = self.root / "validation/dependencies/native-components.json"
        self.inventory.parent.mkdir(parents=True)
        self.source_information = self.root / "validation/notices/native-source-information.md"
        self.source_information.parent.mkdir(parents=True)
        self.source_information.write_bytes(b"Original native $source information\r\n")
        self.write_inventory()

    def write_inventory(self):
        self.inventory.write_text(json.dumps({"components": [self.entry]}))

    def test_native_definition_carries_only_portable_producer_paths(self):
        for kind in ("apple", "onnx", "litert"):
            text = bridge.definition(kind, "build/ios-native-bridge/iosArm64")
            self.assertIn("libraryPaths = build/ios-native-bridge/iosArm64\n", text)
            self.assertNotIn(str(self.root), text)
            self.assertNotIn("-L/", text)
        self.assertIn("-weak_framework FoundationModels", bridge.definition("apple", "build/native"))

    def test_absolute_parent_or_whitespace_native_paths_are_rejected(self):
        for path in ("/Users/publisher/native", "../native", "build/../native", "build/new line", "build/a\nb"):
            with self.subTest(path=path), self.assertRaises(ValueError):
                bridge.definition("apple", path)

    def test_tampered_runtime_rejected_before_archive_extraction(self):
        path = self.root / "untrusted.zip"
        path.write_bytes(b"not the reviewed SDK")
        with self.assertRaisesRegex(ValueError, "pinned official"):
            bridge.onnx_inputs(self.root, path)

    def test_inner_archive_requires_both_pinned_size_and_sha(self):
        path = self.root / "runtime.zip"
        path.write_bytes(b"!<arch>\n")
        raw, metadata = bridge.onnx_inputs(self.root, path)
        self.assertEqual(raw, path.read_bytes())
        self.assertEqual(metadata["version"], "1.24.3")
        path.write_bytes(b"!<arcx>\n")
        with self.assertRaises(ValueError):
            bridge.onnx_inputs(self.root, path)

    def test_pinned_outer_does_not_bypass_inner_pin(self):
        path = self.root / "official.nupkg"
        with zipfile.ZipFile(path, "w") as package:
            package.writestr("inner.zip", b"tampered")
        self.entry["outerArchive"] = {"sizeBytes": path.stat().st_size, "sha256": bridge.digest(path)}
        self.write_inventory()
        with self.assertRaisesRegex(ValueError, "XCFramework archive checksum mismatch"):
            bridge.onnx_inputs(self.root, path)

    def test_changed_retained_notice_is_rejected(self):
        (self.root / "notices/LICENSE").write_bytes(b"Changed license")
        with self.assertRaisesRegex(ValueError, "pinned original bytes"):
            bridge.onnx_notices(self.root)

    def test_symlink_notice_is_rejected(self):
        original = self.root / "notices/LICENSE"
        original.rename(original.with_suffix(".original"))
        original.symlink_to(original.with_suffix(".original"))
        with self.assertRaisesRegex(ValueError, "regular, non-symlink"):
            bridge.onnx_notices(self.root)

    def test_generated_consumer_notice_strings_retain_exact_bytes(self):
        project = self.root / "adapter-onnx-ios"
        output = project / "build/generated/onnx-native-notices/iosMain"
        report = bridge.prepare_notices(self.root, project, output)
        source = (output / "dev/ondevice/ai/onnx/OnnxIosRuntimeNotices.kt").read_text()
        for name, raw in zip(("license", "thirdPartyNotices"), self.notice_texts):
            line = next(line for line in source.splitlines() if f"val {name}: String" in line)
            literal = line.split("get() = ", 1)[1].replace("\\$", "$")
            self.assertEqual(json.loads(literal).encode(), raw)
        self.assertIn("public object OnnxIosRuntimeNotices", source)
        self.assertEqual(report["licenseSha256"], hashlib.sha256(self.notice_texts[0]).hexdigest())
        line = next(line for line in source.splitlines() if "val nativeSourceInformation: String" in line)
        literal = line.split("get() = ", 1)[1].replace("\\$", "$")
        self.assertEqual(json.loads(literal).encode(), self.source_information.read_bytes())
        self.assertEqual(report["nativeSourceInformationSha256"], bridge.digest(self.source_information))
        self.assertNotIn(str(self.root), source)

    def test_native_output_cannot_replace_the_adapter_or_unrelated_directory(self):
        with mock.patch.object(bridge.subprocess, "check_output") as compiler:
            for output in (self.root / "adapter-apple-ios", self.root / "unrelated"):
                with self.subTest(output=output), self.assertRaises(ValueError):
                    bridge.prepare(self.root, self.root / "adapter-apple-ios", "apple", "iosArm64", output, None)
            compiler.assert_not_called()

    def test_extracts_only_selected_static_runtime_and_headers(self):
        prefix = "onnxruntime.xcframework/ios-arm64/onnxruntime.framework/"
        raw = io.BytesIO()
        with zipfile.ZipFile(raw, "w") as archive:
            archive.writestr(prefix + "onnxruntime", b"!<arch>\nfixture")
            archive.writestr(prefix + "Headers/onnxruntime_c_api.h", b"int version(void);\n")
            archive.writestr("../../unselected-file", b"do not extract")
        output = self.root / "extract"
        output.mkdir()
        result = bridge.extract_onnx(raw.getvalue(), "ios-arm64", output)
        self.assertEqual(result.read_bytes(), b"!<arch>\nfixture")
        self.assertEqual(sorted(path.relative_to(output).as_posix() for path in output.rglob("*") if path.is_file()),
                         ["include/onnxruntime/onnxruntime_c_api.h", "official-onnxruntime"])
        self.assertFalse((self.root.parent / "unselected-file").exists())

    def test_selected_archive_symlink_member_is_rejected(self):
        prefix = "onnxruntime.xcframework/ios-arm64/onnxruntime.framework/"
        raw = io.BytesIO()
        with zipfile.ZipFile(raw, "w") as archive:
            member = zipfile.ZipInfo(prefix + "onnxruntime")
            member.external_attr = 0o120777 << 16
            archive.writestr(member, b"/untrusted/path")
            archive.writestr(prefix + "Headers/onnxruntime_c_api.h", b"int version(void);\n")
        output = self.root / "extract"
        output.mkdir()
        with self.assertRaisesRegex(ValueError, "not a regular file"):
            bridge.extract_onnx(raw.getvalue(), "ios-arm64", output)

    def litert_bundle(self):
        directory = self.root / "static-bundle"
        directory.mkdir()
        def member(path, raw):
            output = directory / path
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_bytes(raw)
            return {"path": path, "sizeBytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()}
        headers = [member("include/" + name, b"void reviewed_api(void);\n")
                   for name in ("engine.h", "conversation.h", "error_reporter.h", "api_export.h")]
        value = {"schemaVersion": 1, "kind": "ondevice-ai-litert-static-bundle", "sdkVersion": "0.20.0",
                 "cApiVersion": "1.1.0", "sourceCommit": "95df4c2a932b4917ace66fcfef6c154e8d2a6699",
                 "headers": headers, "targets": {
                     target: {"minimumOs": "15.0", "linkerOpts": ["-lc++", "-framework", "Foundation"],
                              "archive": member(target + "/libLiteRTLMCPU.a", b"!<arch>\n")}
                     for target in bridge.TARGETS}}
        (directory / "manifest.json").write_text(json.dumps(value))
        return directory, value

    def test_local_static_bundle_binds_archive_headers_and_exact_sdk_identity(self):
        directory, _ = self.litert_bundle()
        result = bridge.litert_bundle(directory, "iosSimulatorArm64")
        self.assertEqual(result["archive"].name, "libLiteRTLMCPU.a")
        self.assertEqual(len(result["headers"]), 4)
        self.assertEqual(result["cApiVersion"], "1.1.0")
        self.assertEqual(result["manifestSha256"], bridge.digest(directory / "manifest.json"))

    def test_static_bundle_tampering_is_rejected(self):
        directory, _ = self.litert_bundle()
        (directory / "iosArm64/libLiteRTLMCPU.a").write_bytes(b"bad-data")
        with self.assertRaisesRegex(ValueError, "differs from its reviewed manifest"):
            bridge.litert_bundle(directory, "iosArm64")

    def test_static_bundle_cannot_embed_a_dynamic_binary(self):
        directory, value = self.litert_bundle()
        binary = directory / "iosArm64/libLiteRTLMCPU.a"
        binary.write_bytes(b"\xcf\xfa\xed\xfeDYLIB")
        value["targets"]["iosArm64"]["archive"].update(sizeBytes=binary.stat().st_size, sha256=bridge.digest(binary))
        (directory / "manifest.json").write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "dynamic fallback is disabled"):
            bridge.litert_bundle(directory, "iosArm64")

    def test_static_bundle_rejects_absolute_link_paths_or_unreviewed_source_versions(self):
        directory, value = self.litert_bundle()
        for options in (["-L/Users/publisher/lib"], ["-force_load", "native.a"], ["-framework", "VendorFramework"]):
            value["targets"]["iosArm64"]["linkerOpts"] = options
            (directory / "manifest.json").write_text(json.dumps(value))
            with self.assertRaises(ValueError):
                bridge.litert_bundle(directory, "iosArm64")
        value["sourceCommit"] = "0" * 40
        (directory / "manifest.json").write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "reviewed source SDK"):
            bridge.litert_bundle(directory, "iosArm64")

    def test_static_bundle_rejects_cross_target_archive_and_symlink_headers(self):
        directory, value = self.litert_bundle()
        original = dict(value["targets"]["iosArm64"]["archive"])
        value["targets"]["iosArm64"]["archive"] = value["targets"]["iosSimulatorArm64"]["archive"]
        (directory / "manifest.json").write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "Unexpected target LiteRT archive"):
            bridge.litert_bundle(directory, "iosArm64")
        value["targets"]["iosArm64"]["archive"] = original
        (directory / "manifest.json").write_text(json.dumps(value))
        header = directory / "include/engine.h"
        header.rename(header.with_suffix(".original"))
        header.symlink_to(header.with_suffix(".original"))
        with self.assertRaisesRegex(ValueError, "must not use symlinks"):
            bridge.litert_bundle(directory, "iosArm64")

    def litert_notices(self):
        directory = self.root / "build-support/ios-interop/litert-notices"
        (directory / "objects").mkdir(parents=True)
        texts = {"notices/manifest.json": b'{"originals": true}\r\n',
                 "source-information.md": b"Original $source \\ \"quoted\" \xe2\x82\xac\r\n",
                 "notices/duplicate.txt": b'{"originals": true}\r\n'}
        rows = []
        for name, raw in texts.items():
            checksum = hashlib.sha256(raw).hexdigest()
            relative = f"build-support/ios-interop/litert-notices/objects/{checksum}.txt"
            (self.root / relative).write_bytes(raw)
            rows.append({"path": name, "sourcePath": relative, "sizeBytes": len(raw), "sha256": checksum})
        value = {"schemaVersion": 1, "kind": "retained-source-built-litert-ios-notices",
                 "sdkVersion": "0.20.0", "cApiVersion": "1.1.0",
                 "sourceCommit": "95df4c2a932b4917ace66fcfef6c154e8d2a6699", "bundleManifestSha256": "a" * 64,
                 "noticeManifestPath": "notices/manifest.json", "sourceInformationPath": "source-information.md",
                 "files": rows}
        inventory = directory / "inventory.json"
        inventory.write_text(json.dumps(value))
        return inventory, value, texts

    def test_portable_litert_notice_generator_retains_every_original_utf8_byte_once(self):
        _, _, originals = self.litert_notices()
        project = self.root / "adapter-litert-ios"
        output = project / "build/generated/litert-native-notices/iosMain"
        with mock.patch.object(bridge.subprocess, "run") as compiler:
            result = bridge.prepare_litert_notices(self.root, project, output)
            compiler.assert_not_called()
        source = (output / "dev/ondevice/ai/litert/LiteRtIosRuntimeNotices.kt").read_text()
        self.assertEqual(result["fileCount"], 3)
        self.assertEqual(result["originalBytes"], sum(map(len, originals.values())))
        for raw in set(originals.values()):
            checksum = hashlib.sha256(raw).hexdigest()
            line = next(line for line in source.splitlines() if f'"{checksum}" -> ' in line)
            literal = line.split(" -> ", 1)[1].replace("\\$", "$")
            self.assertEqual(json.loads(literal).encode("utf-8"), raw)
            self.assertEqual(source.count(f'"{checksum}" -> '), 1)
        self.assertIn("public object LiteRtIosRuntimeNotices", source)
        self.assertNotIn(str(self.root), source)

    def test_retained_litert_notice_tampering_or_duplicate_logical_path_fails(self):
        inventory, value, _ = self.litert_notices()
        source = self.root / value["files"][0]["sourcePath"]
        source.write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "original bytes"):
            bridge.retained_litert_notices(self.root)
        source.write_bytes(b'{"originals": true}\r\n')
        value["files"].append(value["files"][0])
        inventory.write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "original bytes"):
            bridge.retained_litert_notices(self.root)

    def test_litert_notices_cannot_follow_symlinks_or_escape_retained_directory(self):
        inventory, value, _ = self.litert_notices()
        source = self.root / value["files"][0]["sourcePath"]
        source.rename(source.with_suffix(".original"))
        source.symlink_to(source.with_suffix(".original"))
        with self.assertRaisesRegex(ValueError, "must not use symlinks"):
            bridge.retained_litert_notices(self.root)
        source.unlink()
        source.with_suffix(".original").rename(source)
        value["files"][0]["sourcePath"] = "../unrelated.txt"
        inventory.write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "Unsafe retained"):
            bridge.retained_litert_notices(self.root)

    def test_litert_notice_output_cannot_replace_project_or_unrelated_files(self):
        self.litert_notices()
        project = self.root / "adapter-litert-ios"
        for output in (project, self.root / "unrelated"):
            with self.subTest(output=output), self.assertRaisesRegex(ValueError, "Unexpected LiteRT native notice output"):
                bridge.prepare_litert_notices(self.root, project, output)


if __name__ == "__main__":
    unittest.main()
