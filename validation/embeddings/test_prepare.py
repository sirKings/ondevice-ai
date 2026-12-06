"""Offline tests for bounded, immutable model asset preparation."""

import copy
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
import urllib.error
import urllib.request

import prepare


class Response(io.BytesIO):
    def __init__(self, payload, url="https://huggingface.co/pinned-asset"):
        super().__init__(payload)
        self.url = url
        self.requests = []

    def geturl(self):
        return self.url

    def read(self, size=-1):
        self.requests.append(size)
        if size < 0:
            raise AssertionError("Unbounded read")
        return super().read(size)


class PreparationTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.output = self.root / "output"
        self.source = self.root / "source"
        self.source.mkdir()
        self.payloads = {name: ("fixture:" + name).encode() for name in sorted(prepare.REQUIRED_FILES)}
        self.lock = {
            "schemaVersion": 1,
            "repository": prepare.REPOSITORY,
            "revision": "1" * 40,
            "license": "Apache-2.0",
            "files": [
                {"path": name, "sizeBytes": len(payload), "sha256": hashlib.sha256(payload).hexdigest()}
                for name, payload in self.payloads.items()
            ],
        }
        self.lock_path = self.root / "lock.json"
        self.write_lock()
        for name, payload in self.payloads.items():
            path = self.source / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(payload)
        self.calls = []

    def write_lock(self, value=None):
        self.lock_path.write_text(json.dumps(value if value is not None else self.lock))

    def opener(self, url, timeout):
        self.assertEqual(timeout, 120)
        prefix = f"https://huggingface.co/{prepare.REPOSITORY}/resolve/{self.lock['revision']}/"
        self.assertTrue(url.startswith(prefix))
        name = url.removeprefix(prefix)
        self.calls.append(name)
        return Response(self.payloads[name])

    def test_committed_lock_pins_all_artifacts_and_official_repository(self):
        lock = prepare.load_lock()
        self.assertEqual(lock["revision"], "1110a243fdf4706b3f48f1d95db1a4f5529b4d41")
        self.assertEqual(lock["license"], "Apache-2.0")
        graph = next(item for item in lock["files"] if item["path"] == "onnx/model.onnx")
        self.assertEqual(graph["sizeBytes"], 90405214)
        self.assertEqual(graph["sha256"], "6fd5d72fe4589f189f8ebc006442dbb529bb7ce38f8082112682524616046452")
        self.assertEqual({item["path"] for item in lock["files"]}, prepare.REQUIRED_FILES)

    def test_offline_source_copy_installs_all_verified_files_without_network(self):
        def no_network(*args, **kwargs):
            self.fail("Offline source copy used the network")

        names = prepare.prepare(self.lock_path, self.output, self.source, opener=no_network)
        self.assertEqual(set(names), set(self.payloads))
        for name, payload in self.payloads.items():
            self.assertEqual((self.output / name).read_bytes(), payload)
        self.assertFalse(list(self.output.rglob(".verified-*")))

    def test_network_uses_only_full_commit_https_urls_and_returns_verified_files(self):
        prepare.prepare(self.lock_path, self.output, opener=self.opener)
        self.assertEqual(self.calls, list(self.payloads))
        self.assertEqual((self.output / "onnx/model.onnx").read_bytes(), self.payloads["onnx/model.onnx"])

    def test_matching_cache_is_reused_without_an_opener_call_or_file_replacement(self):
        prepare.prepare(self.lock_path, self.output, self.source)
        previous = {name: (self.output / name).stat().st_mtime_ns for name in self.payloads}

        def no_network(*args, **kwargs):
            self.fail("Matching cache caused a download")

        prepare.prepare(self.lock_path, self.output, opener=no_network)
        self.assertEqual(previous, {name: (self.output / name).stat().st_mtime_ns for name in self.payloads})

    def test_corrupt_cache_is_reverified_and_replaced_instead_of_trusted(self):
        prepare.prepare(self.lock_path, self.output, self.source)
        first = next(iter(self.payloads))
        target = self.output / first
        for corrupt in [b"x" * len(self.payloads[first]), self.payloads[first] + b"!"]:
            with self.subTest(size=len(corrupt)):
                target.write_bytes(corrupt)
                self.calls.clear()
                prepare.prepare(self.lock_path, self.output, opener=self.opener)
                self.assertEqual(self.calls, [first])
                self.assertEqual(target.read_bytes(), self.payloads[first])

    def test_bad_source_digest_preserves_existing_destination_and_cleans_temporary_file(self):
        first = next(iter(self.payloads))
        target = self.output / first
        target.parent.mkdir(parents=True)
        target.write_bytes(b"old-invalid-cache")
        (self.source / first).write_bytes(b"x" * len(self.payloads[first]))
        with self.assertRaisesRegex(prepare.PreparationError, "checksum"):
            prepare.prepare(self.lock_path, self.output, self.source)
        self.assertEqual(target.read_bytes(), b"old-invalid-cache")
        self.assertFalse(list(self.output.rglob(".verified-*")))

    def test_oversized_and_short_streams_fail_before_installation_with_bounded_reads(self):
        first = next(iter(self.payloads))
        for payload in [self.payloads[first] + b"!" * 100000, self.payloads[first][:-1]]:
            with self.subTest(size=len(payload)):
                response = Response(payload)
                with self.assertRaises(prepare.PreparationError):
                    prepare.prepare(self.lock_path, self.output, opener=lambda *args, **kwargs: response)
                self.assertTrue(response.requests)
                self.assertLessEqual(max(response.requests), len(self.payloads[first]) + 1)
                self.assertFalse((self.output / first).exists())
                self.assertFalse(list(self.output.rglob(".verified-*")))

    def test_read_failure_is_safe_and_does_not_install_partial_bytes(self):
        class BrokenResponse(Response):
            def read(self, size=-1):
                raise OSError("untrusted transport details")

        with self.assertRaisesRegex(prepare.PreparationError, "^Could not prepare pinned assets$"):
            prepare.prepare(self.lock_path, self.output, opener=lambda *args, **kwargs: BrokenResponse(b""))
        self.assertFalse(list(self.output.rglob(".verified-*")))
        self.assertFalse(any(path.is_file() for path in self.output.rglob("*")))

    def test_transport_error_does_not_expose_the_url_or_message(self):
        def unavailable(*args, **kwargs):
            raise urllib.error.URLError("secret transport query")

        with self.assertRaisesRegex(prepare.PreparationError, "^Could not prepare pinned assets$"):
            prepare.prepare(self.lock_path, self.output, opener=unavailable)

    def test_http_response_and_https_to_http_redirect_are_rejected(self):
        with self.assertRaisesRegex(prepare.PreparationError, "HTTPS"):
            prepare.prepare(self.lock_path, self.output, opener=lambda *args, **kwargs: Response(b"", "http://example.org/model"))
        handler = prepare._HttpsRedirects()
        with self.assertRaisesRegex(prepare.PreparationError, "HTTPS"):
            handler.redirect_request(urllib.request.Request("https://example.org/"), None, 302, "Found", {}, "http://example.org/model")

    def test_symlink_output_root_parent_and_destination_are_rejected_without_writes(self):
        outside = self.root / "outside"
        outside.mkdir()
        for position in ["root", "parent", "file"]:
            with self.subTest(position=position):
                output = self.root / position
                if position == "root":
                    output.symlink_to(outside, target_is_directory=True)
                elif position == "parent":
                    output.mkdir()
                    (output / "1_Pooling").symlink_to(outside, target_is_directory=True)
                else:
                    output.mkdir()
                    (output / "1_Pooling").mkdir()
                    (output / "1_Pooling/config.json").symlink_to(outside / "missing")
                with self.assertRaisesRegex(prepare.PreparationError, "symlink"):
                    prepare.prepare(self.lock_path, output, self.source)
                self.assertEqual(list(outside.iterdir()), [])

    def test_symlink_source_file_is_rejected_even_when_it_has_matching_bytes(self):
        first = next(iter(self.payloads))
        outside = self.root / "outside.txt"
        outside.write_bytes(self.payloads[first])
        (self.source / first).unlink()
        (self.source / first).symlink_to(outside)
        with self.assertRaisesRegex(prepare.PreparationError, "symlink"):
            prepare.prepare(self.lock_path, self.output, self.source)

    def test_symlink_source_root_and_regular_file_asset_roots_are_rejected(self):
        linked = self.root / "linked-source"
        linked.symlink_to(self.source, target_is_directory=True)
        with self.assertRaisesRegex(prepare.PreparationError, "symlink"):
            prepare.prepare(self.lock_path, self.output, linked)
        regular = self.root / "regular"
        regular.write_text("file")
        with self.assertRaises(prepare.PreparationError):
            prepare.prepare(self.lock_path, regular, self.source)
        with self.assertRaises(prepare.PreparationError):
            prepare.prepare(self.lock_path, self.output, regular)

    def test_directory_at_asset_destination_is_not_removed(self):
        target = self.output / next(iter(self.payloads))
        target.mkdir(parents=True)
        with self.assertRaisesRegex(prepare.PreparationError, "regular file"):
            prepare.prepare(self.lock_path, self.output, self.source)
        self.assertTrue(target.is_dir())

    def test_missing_offline_source_is_a_safe_failure(self):
        (self.source / next(iter(self.payloads))).unlink()
        with self.assertRaisesRegex(prepare.PreparationError, "^Source asset must be a regular file$"):
            prepare.prepare(self.lock_path, self.output, self.source)

    def test_closed_schema_and_typed_sizes_reject_invalid_lock_fields(self):
        invalid = []
        for key, value in [
            ("schemaVersion", True), ("schemaVersion", 2), ("repository", "other/model"),
            ("license", "unknown"), ("revision", "main"), ("revision", "A" * 40),
            ("files", []), ("files", {}), ("extra", "unsupported"),
        ]:
            item = copy.deepcopy(self.lock)
            item[key] = value
            invalid.append(item)
        for key, value in [
            ("sizeBytes", True), ("sizeBytes", 0), ("sizeBytes", -1),
            ("sizeBytes", 1.5), ("sizeBytes", prepare.MAX_FILE_BYTES + 1),
            ("sha256", "f" * 63), ("sha256", "F" * 64), ("extra", "unsupported"),
        ]:
            item = copy.deepcopy(self.lock)
            item["files"][0][key] = value
            invalid.append(item)
        for index, item in enumerate(invalid):
            with self.subTest(case=index):
                self.write_lock(item)
                with self.assertRaises(prepare.PreparationError):
                    prepare.load_lock(self.lock_path)

    def test_paths_duplicates_and_inventory_substitution_are_rejected(self):
        for path in ["../vocab.txt", "/vocab.txt", "onnx/../vocab.txt", "onnx//model.onnx", "onnx/./model.onnx", "onnx\\model.onnx", "vocab.txt?token=x", ".", "other.txt"]:
            with self.subTest(path=path):
                item = copy.deepcopy(self.lock)
                item["files"][0]["path"] = path
                self.write_lock(item)
                with self.assertRaises(prepare.PreparationError):
                    prepare.load_lock(self.lock_path)
        item = copy.deepcopy(self.lock)
        item["files"][0] = item["files"][1]
        self.write_lock(item)
        with self.assertRaisesRegex(prepare.PreparationError, "Duplicate"):
            prepare.load_lock(self.lock_path)

    def test_aggregate_asset_bound_is_checked_independently(self):
        item = copy.deepcopy(self.lock)
        for entry in item["files"]:
            entry["sizeBytes"] = 15 * 1024 * 1024
        self.write_lock(item)
        with self.assertRaisesRegex(prepare.PreparationError, "inventory"):
            prepare.load_lock(self.lock_path)

    def test_duplicate_json_keys_malformed_text_and_oversized_locks_fail(self):
        for content in [b'{"schemaVersion":1,"schemaVersion":1}', b'\xff', b'{', b' ' * 65537]:
            with self.subTest(content=content[:50]):
                self.lock_path.write_bytes(content)
                with self.assertRaises(prepare.PreparationError):
                    prepare.load_lock(self.lock_path)


if __name__ == "__main__":
    unittest.main()
