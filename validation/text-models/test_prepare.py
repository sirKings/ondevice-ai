"""Offline larger-model preparer checks using tiny assets and the production lock schema."""

import contextlib
import copy
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock
import urllib.request


_SPEC = importlib.util.spec_from_file_location("larger_text_model_prepare", Path(__file__).with_name("prepare.py"))
prepare = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(prepare)


class Response(io.BytesIO):
    def __init__(self, data, url="https://cdn.example/model", code=200):
        super().__init__(data)
        self.url = url
        self.code = code

    def geturl(self):
        return self.url

    def getcode(self):
        return self.code


class LargerModelPreparationTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name).resolve()
        self.lock = copy.deepcopy(prepare.load_lock())
        self.payloads = {}
        for index, asset in enumerate(self.lock["assets"]):
            data = f"verified larger-model fixture {index}".encode()
            self.payloads[asset["path"]] = data
            asset["sizeBytes"] = len(data)
            asset["sha256"] = hashlib.sha256(data).hexdigest()
        self.lock_path = self.root / "fixture.lock.json"
        self.write_lock()
        self.output = self.root / "cache"
        self.source = self.root / "source"
        self.source.mkdir()
        for name, data in self.payloads.items():
            (self.source / name).write_bytes(data)

    def tearDown(self):
        self.temporary.cleanup()

    def write_lock(self):
        self.lock_path.write_text(json.dumps(self.lock), encoding="utf-8")

    def run_prepare(self, **kwargs):
        return prepare.prepare(lock_path=self.lock_path, output=self.output, **kwargs)

    def assert_clean(self):
        self.assertFalse(list(self.output.rglob(".verified-*")))

    def test_checked_lock_has_the_reviewed_identity_profile_and_digest(self):
        lock = prepare.load_lock()
        self.assertEqual(hashlib.sha256(prepare.LOCK.read_bytes()).hexdigest(), "cf599114d924655a4692272b5870fdf3706cb94a48697bcdac519bfd54f0c457")
        self.assertEqual(lock["parameterCount"], 1_540_000_000)
        self.assertEqual(lock["assets"][0]["sizeBytes"], 1_597_922_856)
        self.assertEqual(lock["assets"][0]["sha256"], "c4a9b7289365ab80fe599b844b77ad253eb3c53fb0e5d963d699146a6f01255e")
        self.assertEqual({asset["path"] for asset in lock["assets"]}, set(prepare.SOURCES))

    def test_offline_copy_publishes_only_verified_raw_files_without_a_zip(self):
        destination = self.run_prepare(source_dir=self.source)
        self.assertEqual(destination, self.output / prepare.MODEL_ID)
        self.assertEqual({p.name for p in destination.iterdir()}, set(self.payloads))
        for name, expected in self.payloads.items():
            self.assertEqual((destination / name).read_bytes(), expected)
        self.assertFalse(list(self.output.rglob("*.zip")))
        self.assert_clean()

    def test_valid_cache_is_reverified_without_network_or_rewriting(self):
        destination = self.run_prepare(source_dir=self.source)
        before = {p.name: p.stat().st_mtime_ns for p in destination.iterdir()}
        def no_network(*args, **kwargs):
            self.fail("Verified cache must not download")
        self.assertEqual(self.run_prepare(opener=no_network), destination)
        self.assertEqual(before, {p.name: p.stat().st_mtime_ns for p in destination.iterdir()})
        self.assert_clean()

    def test_network_uses_the_full_pinned_https_source_and_closes_responses(self):
        expected = {f"https://huggingface.co/{a['repository']}/resolve/{a['revision']}/{a['sourcePath']}": self.payloads[a["path"]] for a in self.lock["assets"]}
        responses = []
        calls = []
        def opener(url, timeout):
            self.assertEqual(timeout, 120)
            calls.append(url)
            response = Response(expected[url])
            responses.append(response)
            return response
        self.run_prepare(opener=opener)
        self.assertEqual(set(calls), set(expected))
        self.assertEqual(len(calls), 4)
        self.assertTrue(all(response.closed for response in responses))

    def test_same_size_corrupt_cache_is_replaced_after_reverification(self):
        destination = self.run_prepare(source_dir=self.source)
        asset = self.lock["assets"][0]
        path = destination / asset["path"]
        path.write_bytes(b"x" * asset["sizeBytes"])
        calls = []
        def opener(url, timeout):
            calls.append(url)
            return Response(self.payloads[asset["path"]])
        self.run_prepare(opener=opener)
        self.assertEqual(len(calls), 1)
        self.assertEqual(path.read_bytes(), self.payloads[asset["path"]])
        self.assert_clean()

    def test_truncated_oversized_and_digest_mismatched_downloads_never_publish(self):
        good = self.payloads["model.litertlm"]
        for data in [good[:-1], good + b"x", b"x" * len(good)]:
            with self.subTest(length=len(data)):
                response = Response(data)
                with self.assertRaises(prepare.PreparationError):
                    self.run_prepare(opener=lambda *args, **kwargs: response)
                self.assertTrue(response.closed)
                self.assertFalse((self.output / prepare.MODEL_ID / "model.litertlm").exists())
                self.assert_clean()

    def test_failed_replacement_keeps_previous_bytes_and_other_verified_assets(self):
        destination = self.run_prepare(source_dir=self.source)
        before = {p.name: p.read_bytes() for p in destination.iterdir()}
        self.lock["assets"][0]["sha256"] = hashlib.sha256(b"new expected bytes").hexdigest()
        self.write_lock()
        response = Response(b"invalid replacement")
        with self.assertRaises(prepare.PreparationError):
            self.run_prepare(opener=lambda *args, **kwargs: response)
        self.assertTrue(response.closed)
        self.assertEqual(before, {p.name: p.read_bytes() for p in destination.iterdir()})
        self.assert_clean()

    def test_fsync_failure_closes_temporary_output_and_keeps_previous_file(self):
        destination = self.run_prepare(source_dir=self.source)
        path = destination / "model.litertlm"
        previous = path.read_bytes()
        path.write_bytes(b"prior incomplete cache")
        retained = path.read_bytes()
        opened = []
        original = prepare.tempfile.NamedTemporaryFile
        def temporary(*args, **kwargs):
            result = original(*args, **kwargs)
            opened.append(result)
            return result
        response = Response(previous)
        with mock.patch.object(prepare.tempfile, "NamedTemporaryFile", side_effect=temporary), mock.patch.object(prepare.os, "fsync", side_effect=OSError("private path must not escape")):
            with self.assertRaisesRegex(prepare.PreparationError, "Could not prepare the pinned larger model"):
                self.run_prepare(opener=lambda *args, **kwargs: response)
        self.assertTrue(response.closed and all(target.closed for target in opened))
        self.assertEqual(path.read_bytes(), retained)
        self.assert_clean()

    def test_non_https_final_response_and_non_200_status_are_rejected(self):
        data = self.payloads["model.litertlm"]
        for response in [Response(data, url="http://cdn.example/model"), Response(data, code=206), Response(data, code=201)]:
            with self.subTest(code=response.code, url=response.url):
                with self.assertRaises(prepare.PreparationError):
                    self.run_prepare(opener=lambda *args, **kwargs: response)
                self.assertTrue(response.closed)
                self.assertFalse((self.output / prepare.MODEL_ID / "model.litertlm").exists())
                self.assert_clean()

    def test_https_redirect_and_initial_url_reject_downgrades(self):
        request = urllib.request.Request("https://huggingface.co/model")
        with self.assertRaises(prepare.PreparationError):
            prepare._HttpsRedirects().redirect_request(request, None, 302, "redirect", {}, "http://example.org/model")
        result = prepare._HttpsRedirects().redirect_request(request, None, 302, "redirect", {}, "https://cdn.example.org/model")
        self.assertEqual(result.full_url, "https://cdn.example.org/model")
        with self.assertRaises(prepare.PreparationError):
            prepare._open_https("http://example.org/model", timeout=1)

    def test_symlinked_source_file_parent_cache_and_destination_are_rejected(self):
        first = self.source / "model.litertlm"
        external = self.root / "original-model"
        first.replace(external)
        first.symlink_to(external)
        with self.assertRaises(prepare.PreparationError):
            self.run_prepare(source_dir=self.source)
        first.unlink()
        external.replace(first)
        linked_source = self.root / "linked-source"
        linked_source.symlink_to(self.source, target_is_directory=True)
        with self.assertRaises(prepare.PreparationError):
            self.run_prepare(source_dir=linked_source)
        outside = self.root / "outside"
        outside.mkdir()
        linked_output = self.root / "linked-output"
        linked_output.symlink_to(outside, target_is_directory=True)
        with self.assertRaises(prepare.PreparationError):
            prepare.prepare(lock_path=self.lock_path, output=linked_output, source_dir=self.source)
        destination = self.output / prepare.MODEL_ID
        destination.mkdir(parents=True, exist_ok=True)
        (destination / "model.litertlm").symlink_to(external)
        with self.assertRaises(prepare.PreparationError):
            self.run_prepare(source_dir=self.source)
        self.assertEqual(list(outside.iterdir()), [])
        self.assert_clean()

    def test_missing_offline_asset_and_directory_instead_of_file_are_safe_errors(self):
        candidate = self.source / "model.litertlm"
        candidate.unlink()
        for directory in [False, True]:
            if directory:
                candidate.mkdir()
            with self.assertRaisesRegex(prepare.PreparationError, "Source model asset must be a regular file"):
                self.run_prepare(source_dir=self.source)
            self.assert_clean()

    def test_profile_inventory_and_pinned_source_mutations_are_rejected(self):
        changes = [
            ("license", "other"), ("parameterCount", 1), ("schemaVersion", True),
            ("format", "gguf"), ("id", "../escape"), ("displayName", "arbitrary"),
        ]
        variants = []
        for key, value in changes:
            changed = copy.deepcopy(self.lock)
            changed[key] = value
            variants.append(changed)
        for key, value in [("backend", "GPU"), ("contextWindowTokens", 4096), ("maxOutputTokens", True), ("version", "other"), ("resourceBudgetBytes", 1)]:
            changed = copy.deepcopy(self.lock)
            changed["runtime"][key] = value
            variants.append(changed)
        for key, value in [("path", "../escape"), ("role", "other"), ("revision", "main"), ("repository", "other/model"), ("sourcePath", "../escape"), ("sizeBytes", True), ("sizeBytes", prepare.MAX_MODEL_BYTES + 1), ("sha256", "X" * 64)]:
            changed = copy.deepcopy(self.lock)
            changed["assets"][0][key] = value
            variants.append(changed)
        changed = copy.deepcopy(self.lock)
        changed["assets"][1] = changed["assets"][0]
        variants.append(changed)
        changed = copy.deepcopy(self.lock)
        changed["extra"] = 1
        variants.append(changed)
        for index, variant in enumerate(variants):
            with self.subTest(index=index):
                self.lock_path.write_text(json.dumps(variant))
                with self.assertRaises(prepare.PreparationError):
                    prepare.load_lock(self.lock_path)

    def test_duplicate_non_finite_oversized_and_symlinked_locks_are_rejected(self):
        good = json.dumps(self.lock)
        for raw in [good.replace('"schemaVersion": 1', '"schemaVersion": 1, "schemaVersion": 1'), good.replace('"schemaVersion": 1', '"schemaVersion": NaN'), " " * (prepare.MAX_LOCK_BYTES + 1), "{"]:
            self.lock_path.write_text(raw)
            with self.assertRaises(prepare.PreparationError):
                prepare.load_lock(self.lock_path)
        self.lock_path.unlink()
        self.lock_path.symlink_to(prepare.LOCK)
        with self.assertRaises(prepare.PreparationError):
            prepare.load_lock(self.lock_path)

    def test_verification_bounds_reads_and_rejects_extra_bytes(self):
        reads = []
        class Reader(io.BytesIO):
            def read(self, count=-1):
                reads.append(count)
                return super().read(count)
        asset = self.lock["assets"][0]
        with mock.patch.object(prepare, "CHUNK_BYTES", 7):
            prepare._verified(Reader(self.payloads[asset["path"]]), asset)
            with self.assertRaises(prepare.PreparationError):
                prepare._verified(Reader(self.payloads[asset["path"]] + b"x"), asset)
        self.assertTrue(reads and all(0 < count <= 7 for count in reads))

    def test_cli_has_no_arbitrary_lock_or_model_url_option(self):
        for option in ["--lock", "--url"]:
            with contextlib.redirect_stderr(io.StringIO()), mock.patch.object(prepare, "prepare") as operation:
                with self.assertRaises(SystemExit) as failure:
                    prepare.main([option, "untrusted-input"])
                self.assertEqual(failure.exception.code, 2)
                operation.assert_not_called()


if __name__ == "__main__":
    unittest.main()
