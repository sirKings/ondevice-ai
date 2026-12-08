"""Offline tests only: authored public-coordinate and OSV protocol fixtures."""

import base64
import copy
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
from urllib import error
from email.message import Message

import advisory as a

STAMP = "2026-12-08T01:02:03.000Z"
GAV = {"group": "org.example", "name": "library", "version": "1.2.3"}
OTHER = {"group": "org.example", "name": "other", "version": "2.0.0"}


def stub(identifier):
    return {"id": identifier, "modified": STAMP}


def record(identifier, aliases=()):
    return {"id": identifier, "modified": STAMP, "aliases": list(aliases),
            "affected": [{"package": {"ecosystem": "Maven", "name": "org.example:library"}}]}


class Response(io.BytesIO):
    def __init__(self, raw, url, code=200, headers=None):
        super().__init__(raw)
        self.url, self.code, self.headers = url, code, headers or {}

    def geturl(self):
        return self.url


class Opener:
    def __init__(self, *responses):
        self.responses, self.calls = list(responses), []

    def open(self, req, timeout):
        self.calls.append((req, timeout))
        if not self.responses:
            raise AssertionError("unexpected request")
        item = self.responses.pop(0)
        if isinstance(item, Exception):
            raise item
        if isinstance(item, dict):
            return Response(a.canonical_bytes(item), req.full_url)
        status, body, headers = item
        raw = a.canonical_bytes(body) if not isinstance(body, bytes) else body
        return Response(raw, req.full_url, status, headers)


def query(*responses, components=None, batch_size=a.DEFAULT_BATCH):
    opener = Opener(*responses)
    sleeps = []
    client = a.OsvClient(opener=opener, sleep=sleeps.append, now=lambda: STAMP)
    report, capture = a.query_components(components or [GAV], client, batch_size)
    return report, capture, opener, sleeps


class InventoryTests(unittest.TestCase):
    def test_sorted_deduplicated_public_fixed_gavs_and_purls(self):
        result = a.normalize_components([OTHER, GAV, "pkg:maven/org.example/library@1.2.3"])
        self.assertEqual([r["name"] for r in result], ["library", "other"])
        self.assertEqual(result[0]["purl"], "pkg:maven/org.example/library@1.2.3")

    def test_empty_and_unresolved_inventories_fail(self):
        for value in ([], {}, {"components": []}, {"components": [GAV], "unresolved": ["missing"]}):
            with self.subTest(value=value), self.assertRaises(a.AdvisoryError):
                a.normalize_components(value)

    def test_private_urls_paths_keys_and_other_ecosystems_rejected(self):
        inputs = ["pkg:npm/library@1.0", "https://private.invalid/library", "/Users/private/file",
                  "pkg:maven/org.example/library@1.0?repository_url=https://private.invalid",
                  {**GAV, "repository": "https://private.invalid"}, {**GAV, "name": "secret/key"},
                  {**GAV, "group": "local"}, {**GAV, "version": "latest.release"},
                  {**GAV, "version": "1.+"}, {**GAV, "version": "[1,2)"},
                  {**GAV, "version": "1-SNAPSHOT"}, "pkg:maven/org.example/lib%72ary@1.2.3"]
        for value in inputs:
            with self.subTest(value=value), self.assertRaises(a.AdvisoryError):
                a.normalize_components([value])

    def test_optional_resolved_envelope(self):
        self.assertEqual(a.normalize_components({"components": [GAV], "unresolved": []}), a.normalize_components([GAV]))

    def test_duplicate_json_and_nonfinite_values_fail(self):
        for raw in (b'{"x":1,"x":2}', b'{"x":NaN}', b'not json', b'\xff'):
            with self.subTest(raw=raw), self.assertRaises(a.AdvisoryError):
                a.decode_json(raw)


class QueryTests(unittest.TestCase):
    def test_explicit_zero_matches_is_scoped_not_security_clearance(self):
        report, capture, opener, _ = query({"results": [{}]})
        self.assertEqual(report["status"], "complete_no_known_advisories")
        self.assertFalse(report["securityComplete"])
        self.assertIn("model_weights", report["notCovered"])
        req, timeout = opener.calls[0]
        self.assertEqual(req.full_url, "https://api.osv.dev/v1/querybatch")
        self.assertLessEqual(timeout, a.REQUEST_TIMEOUT)
        self.assertEqual(a.decode_json(req.data), {"queries": [{"package": {"ecosystem": "Maven", "name": "org.example:library"}, "version": "1.2.3"}]})
        self.assertEqual(report, a.normalize_evidence([GAV], capture))

    def test_hydration_preserves_ids_aliases_vectors_and_database_severity(self):
        full = record("GHSA-test-a", ["CVE-2026-12345"])
        full.update(summary="Untrusted text omitted", details="not published by normalized reports",
                    references=[{"url": "https://private.invalid/not-copied"}],
                    severity=[{"type": "CVSS_V3", "score": "CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:U/C:H/I:H/A:H", "source": "NVD"}],
                    database_specific={"severity": "HIGH"})
        full["affected"][0]["ecosystem_specific"] = {"severity": "MODERATE"}
        report, capture, opener, _ = query({"results": [{"vulns": [stub(full["id"])]}]}, full)
        self.assertEqual(report["status"], "complete_with_advisories")
        self.assertEqual(len(opener.calls), 2)
        self.assertEqual(report["returnedAdvisoryIds"], ["GHSA-test-a"])
        self.assertEqual(report["advisoryGroups"][0]["cveAliases"], ["CVE-2026-12345"])
        self.assertEqual(report["records"][0]["databaseSeverity"], [
            {"location": "record.database_specific", "value": "HIGH"},
            {"location": "affected[0].ecosystem_specific", "value": "MODERATE"}])
        self.assertEqual(report["records"][0]["severity"][0]["score"], full["severity"][0]["score"])
        text = json.dumps(report)
        self.assertNotIn("private.invalid", text)
        self.assertNotIn("Untrusted text", text)
        self.assertNotIn("cvssScore", text)
        self.assertEqual(report["exchanges"][1]["requestSha256"], a.sha256(b""))
        self.assertIn("responseBodyBase64", capture["exchanges"][1])

    def test_alias_union_keeps_disconnected_groups_on_same_package(self):
        one = record("GHSA-one", ["CVE-2026-11111"])
        two = record("GHSA-two", ["CVE-2026-22222"])
        one["related"] = ["GHSA-two"]
        one["upstream"] = ["GHSA-two"]
        report, _, _, _ = query({"results": [{"vulns": [stub("GHSA-one"), stub("GHSA-two")]}]}, one, two)
        self.assertEqual(len(report["advisoryGroups"]), 2)
        self.assertEqual([g["cveAliases"] for g in report["advisoryGroups"]], [["CVE-2026-11111"], ["CVE-2026-22222"]])

    def test_alias_union_is_transitive_across_components_only_when_explicit(self):
        report, _, _, _ = query({"results": [{"vulns": [stub("GHSA-one")]}, {"vulns": [stub("OSV-two")]}]},
                               record("GHSA-one", ["CVE-2026-11111"]), record("OSV-two", ["CVE-2026-11111"]),
                               components=[GAV, OTHER])
        self.assertEqual(len(report["advisoryGroups"]), 1)
        self.assertEqual(len(report["advisoryGroups"][0]["matchedPurls"]), 2)
        self.assertEqual(report["returnedAdvisoryIds"], ["GHSA-one", "OSV-two"])

    def test_per_query_pagination_only_requeries_remaining_component(self):
        report, _, opener, _ = query({"results": [{"next_page_token": "token-1"}, {}]},
                                    {"results": [{"vulns": [stub("GHSA-page")]}]}, record("GHSA-page"), components=[GAV, OTHER])
        self.assertEqual(report["status"], "complete_with_advisories")
        second = a.decode_json(opener.calls[1][0].data)["queries"]
        self.assertEqual(len(second), 1)
        self.assertEqual(second[0]["page_token"], "token-1")
        self.assertEqual(second[0]["package"]["name"], "org.example:library")

    def test_chunking_and_batch_limit(self):
        report, _, opener, _ = query({"results": [{}]}, {"results": [{}]}, components=[GAV, OTHER], batch_size=1)
        self.assertEqual(report["status"], "complete_no_known_advisories")
        self.assertEqual(len(opener.calls), 2)
        for size in (0, 1001, True):
            report, _, opener, _ = query(batch_size=size)
            self.assertEqual(report["status"], "incomplete")
            self.assertEqual(opener.calls, [])

    def test_missing_and_wrong_count_never_clean(self):
        for response in ({}, {"results": []}, {"results": [{}, {}]}, {"results": [None]}, {"results": [{"error": "bad"}]}):
            with self.subTest(response=response):
                report, _, _, _ = query(response)
                self.assertEqual(report["status"], "incomplete")

    def test_pagination_cycle_fails_not_clean(self):
        report, _, _, _ = query({"results": [{"next_page_token": "same"}]}, {"results": [{"next_page_token": "same"}]})
        self.assertEqual(report["failureReason"], "repeated_page_token")

    def test_page_bound_fails_if_more_pages_remain(self):
        with patch.object(a, "MAX_PAGES", 2):
            report, _, _, _ = query({"results": [{"next_page_token": "one"}]}, {"results": [{"next_page_token": "two"}]})
        self.assertEqual(report["failureReason"], "pagination_limit")

    def test_changed_advisory_revision_is_incomplete(self):
        full = record("GHSA-one")
        full["modified"] = "2026-12-08T01:02:04Z"
        report, _, _, _ = query({"results": [{"vulns": [stub("GHSA-one")]}]}, full)
        self.assertEqual(report["failureReason"], "advisory_changed_during_hydration")
        self.assertEqual(report["returnedAdvisoryIds"], ["GHSA-one"])
        self.assertEqual(report["records"][0]["modified"], full["modified"])

    def test_observed_microsecond_batch_nanosecond_record_preserves_both(self):
        batch_modified = "2026-09-10T03:49:26.651391Z"
        detail_modified = "2026-09-10T03:49:26.651391253Z"
        identifier = "GHSA-5mg8-w23w-74h3"
        full = record(identifier)
        full["modified"] = detail_modified
        batch = {"results": [{"vulns": [{"id": identifier, "modified": batch_modified}]}]}
        report, capture, _, _ = query(batch, full)
        self.assertEqual(report["status"], "complete_with_advisories")
        self.assertEqual(report["matchedComponents"][0]["advisories"][0]["modified"], batch_modified)
        self.assertEqual(report["records"][0]["modified"], detail_modified)
        self.assertEqual(report["exchanges"][0]["attempts"][0]["responseSha256"], a.sha256(a.canonical_bytes(batch)))
        self.assertEqual(report["exchanges"][1]["attempts"][0]["responseSha256"], a.sha256(a.canonical_bytes(full)))
        self.assertEqual(report["modifiedTimestampComparison"], {
            "precision": "UTC_microsecond_truncation",
            "subMicrosecondChangesDistinguished": False,
            "originalTimestampStringsRetainedInCapture": True,
        })
        self.assertEqual(a.normalize_evidence([GAV], capture), report)

    def test_genuine_one_microsecond_revision_change_stays_incomplete(self):
        for detail_modified in ("2026-09-10T03:49:26.651392Z", "2026-09-10T03:49:26.651392001Z"):
            with self.subTest(detail_modified=detail_modified):
                full = record("GHSA-one")
                full["modified"] = detail_modified
                report, _, _, _ = query({"results": [{"vulns": [{"id": "GHSA-one", "modified": "2026-09-10T03:49:26.651391Z"}]}]}, full)
                self.assertEqual(report["status"], "incomplete")
                self.assertEqual(report["failureReason"], "advisory_changed_during_hydration")
                self.assertEqual(report["returnedAdvisoryIds"], ["GHSA-one"])
                self.assertEqual(report["records"][0]["modified"], detail_modified)

    def test_pagination_extra_trailing_zeros_preserves_first_batch_spelling(self):
        original = "2026-09-10T03:49:26.651391Z"
        repeated = "2026-09-10T03:49:26.651391000Z"
        full = record("GHSA-one")
        full["modified"] = repeated
        report, capture, _, _ = query(
            {"results": [{"vulns": [{"id": "GHSA-one", "modified": original}], "next_page_token": "next"}]},
            {"results": [{"vulns": [{"id": "GHSA-one", "modified": repeated}]}]}, full)
        self.assertEqual(report["status"], "complete_with_advisories")
        self.assertEqual(report["matchedComponents"][0]["advisories"], [{"id": "GHSA-one", "modified": original}])
        second_page = a.decode_json(base64.b64decode(capture["exchanges"][1]["responseBodyBase64"]))
        self.assertEqual(second_page["results"][0]["vulns"][0]["modified"], repeated)

    def test_genuine_microsecond_pagination_change_is_incomplete(self):
        report, _, opener, _ = query(
            {"results": [{"vulns": [{"id": "GHSA-one", "modified": "2026-09-10T03:49:26.651391Z"}], "next_page_token": "next"}]},
            {"results": [{"vulns": [{"id": "GHSA-one", "modified": "2026-09-10T03:49:26.651392Z"}]}]})
        self.assertEqual(report["status"], "incomplete")
        self.assertEqual(report["failureReason"], "advisory_changed_during_pagination")
        self.assertEqual(report["returnedAdvisoryIds"], ["GHSA-one"])
        self.assertEqual(len(opener.calls), 2)

    def test_submicrosecond_difference_is_explicitly_not_distinguished(self):
        self.assertTrue(a._same_modified_revision("2026-09-10T03:49:26.651391001Z",
                                                  "2026-09-10T03:49:26.651391999Z"))

    def test_precision_fixed_partial_capture_cannot_become_complete(self):
        full = record("GHSA-one")
        full["modified"] = "2026-09-10T03:49:26.651391253Z"
        report, capture, _, _ = query({"results": [{"vulns": [
            {"id": "GHSA-one", "modified": "2026-09-10T03:49:26.651391Z"}, stub("GHSA-two")]}]}, full,
                                     (404, {}, {}))
        capture["exchanges"].pop()
        replayed = a.normalize_evidence([GAV], capture)
        self.assertEqual(replayed["status"], "incomplete")
        self.assertEqual(replayed["failureReason"], "missing_exchange")
        self.assertEqual(replayed["returnedAdvisoryIds"], ["GHSA-one", "GHSA-two"])
        self.assertEqual(replayed["records"][0]["modified"], full["modified"])

    def test_missing_detail_is_incomplete_and_returned_id_retained(self):
        report, capture, _, _ = query({"results": [{"vulns": [stub("GHSA-one")]}]}, (404, {}, {}))
        self.assertEqual(report["status"], "incomplete")
        self.assertEqual(report["returnedAdvisoryIds"], ["GHSA-one"])
        self.assertEqual(len(capture["exchanges"]), 2)
        self.assertEqual(len(report["exchanges"]), 2)

    def test_wrong_detail_id_fails(self):
        report, _, _, _ = query({"results": [{"vulns": [stub("GHSA-one")]}]}, record("GHSA-wrong"))
        self.assertEqual(report["failureReason"], "advisory_id_mismatch")

    def test_invalid_advisory_ids_or_timestamps_fail(self):
        for value in ({"id": "../private", "modified": STAMP}, {"id": "GHSA-one", "modified": "today"}):
            report, _, opener, _ = query({"results": [{"vulns": [value]}]})
            self.assertEqual(report["status"], "incomplete")
            self.assertEqual(len(opener.calls), 1)

    def test_withdrawn_not_silently_removed(self):
        full = record("GHSA-one")
        full["withdrawn"] = STAMP
        report, _, _, _ = query({"results": [{"vulns": [stub("GHSA-one")]}]}, full)
        self.assertEqual(report["status"], "complete_with_advisories")
        self.assertEqual(report["withdrawnRecordCount"], 1)

    def test_429_and_503_retries_are_bounded_and_hashed(self):
        report, _, opener, sleeps = query((429, {"error": "rate"}, {"Retry-After": "99999"}),
                                         (503, {}, {}), {"results": [{}]})
        self.assertEqual(report["status"], "complete_no_known_advisories")
        self.assertEqual(sleeps, [5, 2])
        attempts = report["exchanges"][0]["attempts"]
        self.assertEqual([v["status"] for v in attempts], [429, 503, 200])
        self.assertEqual(len(opener.calls), 3)
        self.assertTrue(all(len(v["responseSha256"]) == 64 for v in attempts))

    def test_real_urllib_http_error_shape_is_read_closed_and_retried(self):
        headers = Message()
        headers["Retry-After"] = "0"
        raw = io.BytesIO(b'{"error":"temporary"}')
        failure = error.HTTPError(a.BASE_URL + "/v1/querybatch", 429, "rate", headers, raw)
        report, _, _, sleeps = query(failure, {"results": [{}]})
        self.assertEqual(report["status"], "complete_no_known_advisories")
        self.assertEqual(sleeps, [0])
        self.assertTrue(raw.closed)

    def test_retry_exhaustion_is_incomplete(self):
        report, _, opener, _ = query(*[(503, {}, {})] * 3)
        self.assertEqual(report["status"], "incomplete")
        self.assertEqual(len(opener.calls), 3)

    def test_client_errors_not_retried(self):
        report, _, opener, sleeps = query((400, {"error": "not echoed"}, {}))
        self.assertEqual(report["status"], "incomplete")
        self.assertEqual(len(opener.calls), 1)
        self.assertEqual(sleeps, [])
        self.assertNotIn("not echoed", json.dumps(report))

    def test_transport_failure_omits_exception_text(self):
        report, _, _, _ = query(error.URLError("private path or token must never appear"))
        self.assertEqual(report["failureReason"], "transport_failed")
        self.assertNotIn("private path", json.dumps(report))

    def test_response_and_total_size_bounds(self):
        with patch.object(a, "MAX_RESPONSE_BYTES", 10):
            report, _, _, _ = query((200, b" " * 11, {}))
        self.assertEqual(report["status"], "incomplete")
        self.assertEqual(report["failureReason"], "response_size_limit")
        with patch.object(a, "MAX_TOTAL_RESPONSE_BYTES", 10):
            report, _, _, _ = query({"results": [{}]})
        self.assertEqual(report["failureReason"], "total_response_size_limit")

    def test_redirects_and_compression_fail_closed(self):
        client = a.OsvClient(opener=Opener((200, {"results": [{}]}, {"Content-Encoding": "gzip"})), now=lambda: STAMP)
        report, _ = a.query_components([GAV], client)
        self.assertEqual(report["failureReason"], "unsupported_content_encoding")
        handler = a._NoRedirect()
        with self.assertRaises(a.AdvisoryError):
            handler.redirect_request(None, None, 302, "", {}, "http://private.invalid")

    def test_endpoint_override_and_expired_deadline_rejected(self):
        client = a.OsvClient(opener=Opener(), monotonic=lambda: 0)
        with self.assertRaises(a.AdvisoryError):
            client.fetch("GET", "https://private.invalid")
        client.deadline = -1
        with self.assertRaises(a.AdvisoryError):
            client.fetch("POST", "/v1/querybatch", {"queries": []})

    def test_slow_stream_deadline_stops_before_completing_response(self):
        clock = [0]

        class SlowResponse(Response):
            def read1(self, size):
                clock[0] += a.REQUEST_TIMEOUT + 1
                return self.read(1)

        class SlowOpener:
            def open(self, req, timeout):
                return SlowResponse(b'{"results":[{}]}', req.full_url)

        client = a.OsvClient(opener=SlowOpener(), monotonic=lambda: clock[0], now=lambda: STAMP)
        report, _ = a.query_components([GAV], client)
        self.assertEqual(report["failureReason"], "request_timeout")

    def test_same_returned_id_for_two_components_is_hydrated_once(self):
        report, _, opener, _ = query({"results": [{"vulns": [stub("GHSA-one")]},
                                                  {"vulns": [stub("GHSA-one")]}]},
                                    record("GHSA-one"), components=[GAV, OTHER])
        self.assertEqual(len(opener.calls), 2)
        self.assertEqual(len(report["matchedComponents"]), 2)
        self.assertEqual(report["advisoryRecordCount"], 1)

    def test_unknown_database_severity_is_preserved_without_computed_rating(self):
        full = record("GHSA-one")
        full["database_specific"] = {"severity": "UNKNOWN"}
        report, _, _, _ = query({"results": [{"vulns": [stub("GHSA-one")]}]}, full)
        self.assertEqual(report["records"][0]["databaseSeverity"][0]["value"], "UNKNOWN")
        self.assertEqual(report["records"][0]["severity"], [])
        self.assertFalse(report["securityComplete"])


class EvidenceTests(unittest.TestCase):
    def setUp(self):
        self.report, self.capture, _, _ = query({"results": [{}]})

    def test_missing_extra_or_reordered_transcripts_are_not_clean(self):
        for changes in ([], self.capture["exchanges"] * 2):
            cap = copy.deepcopy(self.capture)
            cap["exchanges"] = changes
            self.assertEqual(a.normalize_evidence([GAV], cap)["status"], "incomplete")
        report, cap, _, _ = query({"results": [{"vulns": [stub("GHSA-one")]}]}, record("GHSA-one"))
        cap["exchanges"].reverse()
        self.assertEqual(a.normalize_evidence([GAV], cap)["status"], "incomplete")

    def test_raw_byte_tamper_and_wrong_request_hash_fail(self):
        for key, value in (("responseBodyBase64", base64.b64encode(b'{"results": []}').decode()),
                           ("requestSha256", "0" * 64), ("requestBodyBase64", "")):
            cap = copy.deepcopy(self.capture)
            cap["exchanges"][0][key] = value
            self.assertEqual(a.normalize_evidence([GAV], cap)["status"], "incomplete")

    def test_invalid_receipt_timestamp_and_injected_metadata_not_echoed(self):
        cap = copy.deepcopy(self.capture)
        cap["exchanges"][0]["attempts"][0]["startedAt"] = "/Users/private"
        result = a.normalize_evidence([GAV], cap)
        self.assertEqual(result["status"], "incomplete")
        self.assertNotIn("/Users/private", json.dumps(result))
        cap = copy.deepcopy(self.capture)
        cap["exchanges"][0]["secret"] = "never echo"
        result = a.normalize_evidence([GAV], cap)
        self.assertNotIn("never echo", json.dumps(result))

    def test_wrong_inventory_and_capture_version_rejected(self):
        with self.assertRaises(a.AdvisoryError):
            a.normalize_evidence([OTHER], self.capture)
        cap = copy.deepcopy(self.capture)
        cap["schemaVersion"] = 2
        with self.assertRaises(a.AdvisoryError):
            a.normalize_evidence([GAV], cap)
        cap["schemaVersion"] = True
        with self.assertRaises(a.AdvisoryError):
            a.normalize_evidence([GAV], cap)

    def test_retry_history_cannot_contain_prior_success(self):
        cap = copy.deepcopy(self.capture)
        cap["exchanges"][0]["attempts"] *= 2
        result = a.normalize_evidence([GAV], cap)
        self.assertEqual(result["failureReason"], "invalid_retry_status")

    def test_cli_offline_does_not_construct_network_client_and_wont_overwrite(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            components, evidence, output = root / "components.json", root / "capture.json", root / "report.json"
            components.write_text(json.dumps([GAV]))
            evidence.write_text(json.dumps(self.capture))
            args = ["--components", str(components), "--evidence", str(evidence), "--output", str(output)]
            with patch.object(a, "OsvClient", side_effect=AssertionError("network forbidden")):
                self.assertEqual(a.main(args), 0)
                self.assertEqual(a.main(args), 2)
            self.assertEqual(json.loads(output.read_text())["inventoryFileSha256"], a.sha256(components.read_bytes()))

    def test_cli_query_requires_explicit_capture_output_before_any_network(self):
        with tempfile.TemporaryDirectory() as tmp:
            with patch.object(a, "OsvClient", side_effect=AssertionError("network forbidden")):
                self.assertEqual(a.main(["--query", "--components", str(Path(tmp) / "missing"),
                                         "--output", str(Path(tmp) / "out")]), 2)


if __name__ == "__main__":
    unittest.main()
