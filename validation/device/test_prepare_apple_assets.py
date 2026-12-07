"""Tiny offline fixtures; no model download, native runtime, SDK or device is used."""

import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import prepare_apple_assets as assets


class AppleAssetPreparationTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.text = self.root / "text-cache"
        self.embeddings = self.root / "embedding-cache"
        self.output = self.root / "output"
        self.text.mkdir()
        self.embeddings.mkdir()
        self.embedding_payloads = {name: ("embedding-fixture:" + name).encode()
                                   for name in sorted(assets.EMBEDDINGS.REQUIRED_FILES)}
        self.text_payloads = {"text/model.litertlm": b"text model fixture", "text/MODEL_CARD.md": b"text license fixture",
                              "search/model.onnx": self.embedding_payloads["onnx/model.onnx"],
                              "search/vocab.txt": self.embedding_payloads["vocab.txt"],
                              "search/MODEL_CARD.md": self.embedding_payloads["README.md"]}
        for directory, payloads in ((self.text, self.text_payloads), (self.embeddings, self.embedding_payloads)):
            for name, raw in payloads.items():
                path = directory / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(raw)
        self.catalog = {"formatVersion": 1, "text": copy.deepcopy(assets.SAMPLE.TEXT_PROFILE),
                        "search": copy.deepcopy(assets.SAMPLE.SEARCH_PROFILE), "assets": []}
        for name, raw in self.text_payloads.items():
            repository, revision, source = assets.SAMPLE.EXPECTED_SOURCES[name]
            self.catalog["assets"].append({"entry": name, **assets._pin(raw), "repository": repository,
                                           "revision": revision, "sourcePath": source})
        self.lock = {"schemaVersion": 1, "repository": assets.EMBEDDINGS.REPOSITORY,
                     "revision": assets.SAMPLE.EXPECTED_SOURCES["search/model.onnx"][1], "license": "Apache-2.0",
                     "files": [{"path": name, **assets._pin(raw)} for name, raw in self.embedding_payloads.items()]}
        self.catalog_path = self.root / "catalog.json"
        self.lock_path = self.root / "lock.json"
        self.corpus_path = self.root / "corpus.json"
        self.reference_path = self.root / "reference.json"
        self.catalog_path.write_text(json.dumps(self.catalog))
        self.lock_path.write_text(json.dumps(self.lock))
        self.corpus_path.write_text(json.dumps({"schemaVersion": 1, "cases": []}))
        self.reference = {"schemaVersion": 1,
                          "corpusSha256": hashlib.sha256(self.corpus_path.read_bytes()).hexdigest(),
                          "model": {"repository": self.lock["repository"], "revision": self.lock["revision"],
                                    "graphSha256": assets._pin(self.embedding_payloads["onnx/model.onnx"])["sha256"],
                                    "vocabularySha256": assets._pin(self.embedding_payloads["vocab.txt"])["sha256"],
                                    "dimensions": 384, "maxSequenceTokens": 256}}
        self.reference_path.write_text(json.dumps(self.reference))
        self.no_network = mock.patch("urllib.request.OpenerDirector.open", side_effect=AssertionError("Network is forbidden"))
        self.no_network.start()
        self.addCleanup(self.no_network.stop)

    def prepare(self, **changes):
        arguments = dict(text_source=self.text, embedding_source=self.embeddings, output=self.output,
                         catalog_path=self.catalog_path, lock_path=self.lock_path,
                         corpus_path=self.corpus_path, reference_path=self.reference_path)
        arguments.update(changes)
        return assets.prepare(**arguments)

    def snapshot(self):
        return {path.relative_to(self.output).as_posix(): path.read_bytes()
                for path in self.output.rglob("*") if path.is_file()}

    def assert_no_staging(self):
        self.assertFalse(list(self.root.glob(".apple-assets-*")))

    def test_reverified_local_copy_preserves_required_layout_and_metadata_bytes(self):
        names = self.prepare()
        expected = {"text/model.litertlm", "text/MODEL_CARD.md", *self.embedding_payloads,
                    "model-catalog.json", "assets.lock.json", "corpus.json", "reference.json"}
        self.assertEqual(expected, set(names))
        self.assertEqual(15, len(names))
        for name in ("text/model.litertlm", "text/MODEL_CARD.md"):
            self.assertEqual(self.text_payloads[name], (self.output / name).read_bytes())
        for name, raw in self.embedding_payloads.items():
            self.assertEqual(raw, (self.output / name).read_bytes())
        for name, path in (("model-catalog.json", self.catalog_path), ("assets.lock.json", self.lock_path),
                           ("corpus.json", self.corpus_path), ("reference.json", self.reference_path)):
            self.assertEqual(path.read_bytes(), (self.output / name).read_bytes())
        self.assert_no_staging()

    def test_changed_text_or_late_embedding_digest_preserves_entire_previous_output(self):
        self.prepare()
        previous = self.snapshot()
        for path in (self.text / "text/model.litertlm", self.embeddings / "vocab.txt"):
            with self.subTest(name=path.name):
                original = path.read_bytes()
                path.write_bytes(b"x" * len(original))
                try:
                    with self.assertRaisesRegex(assets.PreparationError, "checksum"):
                        self.prepare()
                    self.assertEqual(previous, self.snapshot())
                    self.assert_no_staging()
                finally:
                    path.write_bytes(original)

    def test_missing_cache_asset_preserves_previous_output_and_downloads_nothing(self):
        self.prepare()
        previous = self.snapshot()
        (self.embeddings / "tokenizer.json").unlink()
        with self.assertRaisesRegex(assets.PreparationError, "regular file"):
            self.prepare()
        self.assertEqual(previous, self.snapshot())
        self.assert_no_staging()

    def test_missing_cache_root_is_content_free_and_does_not_create_output(self):
        with self.assertRaises(assets.PreparationError) as caught:
            self.prepare(text_source=self.root / "private-missing-root")
        self.assertNotIn("private-missing-root", str(caught.exception))
        self.assertFalse(self.output.exists())

    def test_matching_symlinked_source_file_or_root_is_rejected(self):
        self.prepare()
        previous = self.snapshot()
        target = self.text / "text/model.litertlm"
        raw = target.read_bytes()
        outside = self.root / "outside-model"
        outside.write_bytes(raw)
        target.unlink()
        target.symlink_to(outside)
        with self.assertRaisesRegex(assets.PreparationError, "symlink"):
            self.prepare()
        self.assertEqual(previous, self.snapshot())
        target.unlink()
        target.write_bytes(raw)
        linked_root = self.root / "linked-cache"
        linked_root.symlink_to(self.embeddings, target_is_directory=True)
        with self.assertRaisesRegex(assets.PreparationError, "symlink"):
            self.prepare(embedding_source=linked_root)
        self.assertEqual(previous, self.snapshot())
        self.assert_no_staging()

    def test_symlinked_metadata_or_output_parent_is_rejected_without_writing_through_it(self):
        linked_metadata = self.root / "linked-catalog.json"
        linked_metadata.symlink_to(self.catalog_path)
        with self.assertRaisesRegex(assets.PreparationError, "symlink"):
            self.prepare(catalog_path=linked_metadata)
        outside = self.root / "outside"
        outside.mkdir()
        linked_output = self.root / "linked-output"
        linked_output.symlink_to(outside, target_is_directory=True)
        with self.assertRaisesRegex(assets.PreparationError, "symlink"):
            self.prepare(output=linked_output / "Assets")
        self.assertEqual([], list(outside.iterdir()))

    def test_changed_corpus_or_reference_identity_preserves_verified_output(self):
        self.prepare()
        previous = self.snapshot()
        original = self.corpus_path.read_bytes()
        self.corpus_path.write_text('{"schemaVersion":1,"cases":["changed"]}')
        with self.assertRaisesRegex(assets.PreparationError, "identities"):
            self.prepare()
        self.assertEqual(previous, self.snapshot())
        self.corpus_path.write_bytes(original)
        reference = copy.deepcopy(self.reference)
        reference["model"]["graphSha256"] = "0" * 64
        self.reference_path.write_text(json.dumps(reference))
        with self.assertRaisesRegex(assets.PreparationError, "identities"):
            self.prepare()
        self.assertEqual(previous, self.snapshot())
        self.assert_no_staging()

    def test_invalid_metadata_and_read_failures_have_safe_errors(self):
        self.prepare()
        previous = self.snapshot()
        self.reference_path.write_bytes(b"{invalid-json")
        with self.assertRaisesRegex(assets.PreparationError, "^Could not prepare local Apple acceptance assets$"):
            self.prepare()
        self.assertEqual(previous, self.snapshot())
        with mock.patch.object(assets, "_metadata", side_effect=OSError("private file diagnostics")):
            with self.assertRaisesRegex(assets.PreparationError, "^Could not prepare local Apple acceptance assets$"):
                self.prepare()
        self.assertEqual(previous, self.snapshot())


if __name__ == "__main__":
    unittest.main()
