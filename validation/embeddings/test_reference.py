"""Offline tests for the reference fixture's admission and comparison gates."""
import copy
import json
import math
from pathlib import Path
import tempfile
import unittest

import reference


class ReferenceTests(unittest.TestCase):
    def setUp(self):
        self.cases = [
            {"id": "doc", "role": "document", "text": "A synthetic document."},
            {"id": "query", "role": "query", "text": "A question?", "expectedDocumentId": "doc"},
        ]

    def read(self, cases, version=1):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "corpus.json"
            path.write_text(json.dumps({"schemaVersion": version, "cases": cases}))
            return reference.read_corpus(path)

    def test_committed_corpus_has_four_targets_and_exact_capacity_probe(self):
        cases = reference.read_corpus(Path(__file__).with_name("corpus.json"))
        self.assertEqual(14, len(cases))
        self.assertEqual(4, sum(case["role"] == "query" for case in cases))
        self.assertEqual(254, next(case for case in cases if case["id"] == "exact-capacity")["text"].count("hello"))

    def test_duplicate_ids_invalid_roles_and_dangling_targets_fail(self):
        for mutate in [lambda cases: cases[1].update(id="doc"),
                       lambda cases: cases[0].update(role="unknown"),
                       lambda cases: cases[1].update(expectedDocumentId="missing"),
                       lambda cases: cases[0].update(expectedDocumentId="doc")]:
            with self.subTest(mutate=mutate):
                cases = copy.deepcopy(self.cases)
                mutate(cases)
                with self.assertRaises(ValueError):
                    self.read(cases)

    def test_unicode_controls_added_tokens_and_oversized_text_are_outside_parity_scope(self):
        for text in ["caf\u00e9", "line\x00end", "line\x0cend", "[CLS] literal", "[UNK]", "x" * 8193, "\t\r\n "]:
            with self.subTest(text_length=len(text)):
                cases = copy.deepcopy(self.cases)
                cases[0]["text"] = text
                with self.assertRaises(ValueError):
                    self.read(cases)

    def test_schema_limits_identifiers_and_missing_retrieval_roles_fail(self):
        for cases, version in [([], 1), (self.cases, 2), (self.cases[:1], 1),
                               ([{**self.cases[0], "id": "../unsafe"}, self.cases[1]], 1),
                               (self.cases * 33, 1)]:
            with self.assertRaises(ValueError):
                self.read(cases, version)

    def test_ascii_case_punctuation_and_supported_whitespace_are_preserved(self):
        cases = copy.deepcopy(self.cases)
        cases[0]["text"] = "ASCII?\tMixed_CASE\r\n1.25!"
        self.assertEqual(cases, self.read(cases))

    def test_numeric_comparison_rejects_wrong_dimensions_nonfinite_zero_and_wrong_vectors(self):
        vector = [1.0] + [0.0] * 383
        self.assertEqual(0, reference.compare_vectors(vector, vector))
        for other in [vector[:-1], [math.nan] + vector[1:], [math.inf] + vector[1:],
                      [0.0] * 384, [-1.0] + vector[1:], [2.0] + vector[1:]]:
            with self.assertRaises(ValueError):
                reference.compare_vectors(vector, other)

    def test_retrieval_uses_the_declared_target_and_fails_an_inverted_ranking(self):
        docs = [{"id": "a", "role": "document", "embedding": [1, 0]},
                {"id": "b", "role": "document", "embedding": [0, 1]}]
        query = {"id": "q", "role": "query", "embedding": [0, 1], "expectedDocumentId": "b"}
        self.assertEqual(1, reference.validate_retrieval(docs + [query]))
        with self.assertRaises(ValueError):
            reference.validate_retrieval(docs + [{**query, "expectedDocumentId": "a"}])

    def test_fixture_comparison_checks_provenance_tokens_and_execution_profile(self):
        vector = [1.0] + [0.0] * 383
        fixture = {"schemaVersion": 1, "model": {"revision": "pinned"}, "corpusSha256": "corpus",
                   "reference": dict.fromkeys(["onnxRuntime", "tokenizers", "numpy", "pooling", "executionProvider", "intraOpThreads", "interOpThreads"], "pinned"),
                   "cases": [{"id": "case", "inputIds": [101, 102], "embedding": vector}]}
        self.assertEqual(0, reference.compare_reference(fixture, fixture))
        for mutate in [lambda item: item.update(schemaVersion=2),
                       lambda item: item.update(corpusSha256="changed"),
                       lambda item: item["model"].update(revision="changed"),
                       lambda item: item["reference"].update(pooling="changed"),
                       lambda item: item["cases"][0].update(inputIds=[101, 100, 102]),
                       lambda item: item.update(cases=[])]:
            changed = copy.deepcopy(fixture)
            mutate(changed)
            with self.assertRaises(ValueError):
                reference.compare_reference(fixture, changed)


if __name__ == "__main__":
    unittest.main()
