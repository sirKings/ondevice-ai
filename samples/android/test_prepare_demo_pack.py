"""Offline tests: no model weights or network access are required."""

import copy
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
import urllib.request
import zipfile

import prepare_demo_pack as pack


class Response(io.BytesIO):
    def __init__(self, data, url="https://cdn.example/model", code=200):
        super().__init__(data)
        self.url = url
        self.code = code

    def geturl(self):
        return self.url

    def getcode(self):
        return self.code


class PrepareDemoPackTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name).resolve()
        self.catalog = copy.deepcopy(pack.load_catalog())
        self.payloads = {}
        for index, asset in enumerate(self.catalog["assets"]):
            payload = f"verified payload {index}".encode()
            self.payloads[asset["entry"]] = payload
            asset["sizeBytes"] = len(payload)
            asset["sha256"] = hashlib.sha256(payload).hexdigest()
        self.catalog_path = self.root / "catalog.json"
        self.write_catalog()
        self.output = self.root / "build"
        self.source = self.root / "source"
        for name, payload in self.payloads.items():
            path = self.source / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(payload)

    def tearDown(self):
        self.temporary.cleanup()

    def write_catalog(self):
        self.catalog_path.write_text(json.dumps(self.catalog), encoding="utf-8")

    def prepare(self, **kwargs):
        return pack.prepare(catalog_path=self.catalog_path, output=self.output, **kwargs)

    def test_production_catalog_matches_existing_trained_embedding_pins(self):
        catalog = pack.load_catalog()
        lock = json.loads((pack.HERE.parents[1] / "validation/embeddings/assets.lock.json").read_text())
        files = {item["path"]: item for item in lock["files"]}
        for asset in catalog["assets"]:
            if asset["entry"].startswith("search/"):
                expected = files[asset["sourcePath"]]
                self.assertEqual(asset["repository"], lock["repository"])
                self.assertEqual(asset["revision"], lock["revision"])
                self.assertEqual(asset["sizeBytes"], expected["sizeBytes"])
                self.assertEqual(asset["sha256"], expected["sha256"])
        self.assertEqual(sum(item["sizeBytes"] for item in catalog["assets"]), 233467647)

    def test_offline_source_produces_sorted_stored_verified_zip(self):
        output = self.prepare(source_dir=self.source)
        with zipfile.ZipFile(output) as archive:
            self.assertEqual(archive.namelist(), sorted(self.payloads))
            for entry in archive.infolist():
                self.assertEqual(entry.compress_type, zipfile.ZIP_STORED)
                self.assertEqual(entry.date_time, (1980, 1, 1, 0, 0, 0))
                self.assertEqual(archive.read(entry), self.payloads[entry.filename])
                self.assertEqual(entry.external_attr >> 16, 0o100644)

    def test_zip_is_deterministic_and_verified_cache_requires_no_download(self):
        output = self.prepare(source_dir=self.source)
        first = output.read_bytes()
        for path in (self.output / "assets").rglob("*"):
            if path.is_file():
                path.touch()

        def no_network(*args, **kwargs):
            self.fail("A verified cache must not download")

        self.assertEqual(self.prepare(opener=no_network).read_bytes(), first)
        self.assertFalse(list(self.output.rglob(".verified-*")))
        self.assertFalse(list(self.output.glob(".pack-*")))

    def test_network_uses_full_revision_https_and_expected_source_path(self):
        expected = {
            f"https://huggingface.co/{item['repository']}/resolve/{item['revision']}/{item['sourcePath']}":
                self.payloads[item["entry"]]
            for item in self.catalog["assets"]
        }
        calls = []

        def opener(url, timeout):
            self.assertEqual(timeout, 120)
            calls.append(url)
            return Response(expected[url])

        self.prepare(opener=opener)
        self.assertEqual(set(calls), set(expected))
        self.assertEqual(len(calls), 5)

    def test_corrupt_cache_is_replaced_only_after_reverification(self):
        self.prepare(source_dir=self.source)
        asset = self.catalog["assets"][0]
        cached = self.output / "assets" / asset["entry"]
        cached.write_bytes(b"x" * asset["sizeBytes"])
        calls = []

        def opener(url, timeout):
            calls.append(url)
            return Response(self.payloads[asset["entry"]])

        self.prepare(opener=opener)
        self.assertEqual(len(calls), 1)
        self.assertEqual(cached.read_bytes(), self.payloads[asset["entry"]])

    def test_corrupt_download_does_not_publish_unverified_cache(self):
        for data in (b"short", b"x" * 100, b"x" * self.catalog["assets"][0]["sizeBytes"]):
            with self.subTest(data=data):
                with self.assertRaises(pack.PreparationError):
                    self.prepare(opener=lambda *args, **kwargs: Response(data))
                self.assertFalse((self.output / "assets" / self.catalog["assets"][0]["entry"]).exists())
                self.assertFalse(list(self.output.rglob(".verified-*")))
                self.assertFalse((self.output / "demo-models-v1.zip").exists())

    def test_failed_replacement_preserves_previous_zip_and_cache(self):
        archive = self.prepare(source_dir=self.source)
        previous = archive.read_bytes()
        cached = self.output / "assets" / self.catalog["assets"][0]["entry"]
        cached.write_bytes(b"broken")
        with self.assertRaises(pack.PreparationError):
            self.prepare(opener=lambda *args, **kwargs: Response(b"bad"))
        self.assertEqual(archive.read_bytes(), previous)
        self.assertEqual(cached.read_bytes(), b"broken")

    def test_non_https_final_url_and_partial_response_are_rejected(self):
        payload = self.payloads[self.catalog["assets"][0]["entry"]]
        for response in (Response(payload, url="http://cdn.example/model"), Response(payload, code=206)):
            with self.subTest(response=response):
                with self.assertRaises(pack.PreparationError):
                    self.prepare(opener=lambda *args, **kwargs: response)
                self.assertTrue(response.closed)
                self.assertFalse((self.output / "demo-models-v1.zip").exists())

    def test_https_redirect_handler_rejects_downgrade(self):
        request = urllib.request.Request("https://huggingface.co/model")
        with self.assertRaises(pack.PreparationError):
            pack._HttpsRedirects().redirect_request(request, None, 302, "redirect", {}, "http://example.org/model")
        redirected = pack._HttpsRedirects().redirect_request(request, None, 302, "redirect", {}, "https://cdn.example.org/model")
        self.assertEqual(redirected.full_url, "https://cdn.example.org/model")
        with self.assertRaises(pack.PreparationError):
            pack._open_https("http://example.org/model", timeout=1)

    def test_source_symlink_and_destination_symlink_are_rejected(self):
        first = self.catalog["assets"][0]["entry"]
        source_file = self.source / first
        target = self.root / "real-model"
        source_file.replace(target)
        source_file.symlink_to(target)
        with self.assertRaises(pack.PreparationError):
            self.prepare(source_dir=self.source)
        source_file.unlink()
        target.replace(source_file)
        outside = self.root / "outside"
        outside.mkdir()
        self.output = self.root / "linked-build"
        self.output.mkdir()
        (self.output / "assets").symlink_to(outside, target_is_directory=True)
        with self.assertRaises(pack.PreparationError):
            self.prepare(source_dir=self.source)
        self.assertEqual(list(outside.iterdir()), [])

    def test_missing_offline_asset_is_a_safe_error(self):
        (self.source / self.catalog["assets"][0]["entry"]).unlink()
        with self.assertRaisesRegex(pack.PreparationError, "Source model must be a regular file"):
            self.prepare(source_dir=self.source)

    def test_invalid_catalog_inventory_paths_sources_and_profiles_are_rejected(self):
        variants = []
        changed = copy.deepcopy(self.catalog)
        changed["assets"][0]["entry"] = "../escape"
        variants.append(changed)
        changed = copy.deepcopy(self.catalog)
        changed["assets"][0]["revision"] = "main"
        variants.append(changed)
        changed = copy.deepcopy(self.catalog)
        changed["assets"][1] = changed["assets"][0]
        variants.append(changed)
        changed = copy.deepcopy(self.catalog)
        changed["assets"][0]["sizeBytes"] = True
        variants.append(changed)
        changed = copy.deepcopy(self.catalog)
        changed["assets"][0]["sizeBytes"] = pack.MAX_FILE_BYTES + 1
        variants.append(changed)
        changed = copy.deepcopy(self.catalog)
        changed["assets"][0]["sha256"] = "X" * 64
        variants.append(changed)
        changed = copy.deepcopy(self.catalog)
        changed["search"]["maxTokens"] = 512
        variants.append(changed)
        changed = copy.deepcopy(self.catalog)
        changed["extra"] = "unexpected"
        variants.append(changed)
        for variant in variants:
            with self.subTest(variant=variant):
                self.catalog_path.write_text(json.dumps(variant))
                with self.assertRaises(pack.PreparationError):
                    pack.load_catalog(self.catalog_path)

    def test_duplicate_keys_and_oversized_catalog_are_rejected(self):
        self.catalog_path.write_text(json.dumps(self.catalog).replace('"formatVersion": 1', '"formatVersion": 1, "formatVersion": 1'))
        with self.assertRaises(pack.PreparationError):
            pack.load_catalog(self.catalog_path)
        self.catalog_path.write_bytes(b" " * 16_385)
        with self.assertRaises(pack.PreparationError):
            pack.load_catalog(self.catalog_path)

    def test_verifier_bounds_every_read(self):
        asset = self.catalog["assets"][0]
        calls = []

        class Reader(io.BytesIO):
            def read(self, count=-1):
                calls.append(count)
                return super().read(count)

        pack._verified(Reader(self.payloads[asset["entry"]]), asset)
        self.assertTrue(all(0 < count <= pack.CHUNK_BYTES for count in calls))
        with self.assertRaises(pack.PreparationError):
            pack._verified(Reader(self.payloads[asset["entry"]] + b"overflow"), asset)


if __name__ == "__main__":
    unittest.main()
