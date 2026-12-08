#!/usr/bin/env python3
"""Bounded public-Maven OSV queries and offline transcript normalization.

Network is opt-in (--query); no endpoint override, credentials, redirects or
ambient proxies. Only resolved public Maven GAVs belong in the input. Syntactic
validation cannot establish whether a coordinate is public: the inventory owner
must establish that before opting in. Raw captures contain untrusted public API
responses; normalized reports omit descriptions, reference URLs and source text.

Protocol references, checked 2026-12-08:
https://google.github.io/osv.dev/post-v1-querybatch/ (ordering and pagination)
https://google.github.io/osv.dev/get-v1-vulns/ (full records)
https://github.com/google/osv.dev/blob/master/bindings/go/osvdev/osvdev.go
  (MaxQueriesPerQueryBatchRequest = 1000)
https://ossf.github.io/osv-schema/ (aliases, database-specific severity)
"""

import argparse
import base64
import binascii
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import re
import socket
import ssl
import time
from urllib import error, parse, request

BASE_URL = "https://api.osv.dev"
MAX_BATCH = 1000
DEFAULT_BATCH = 100
MAX_COMPONENTS = 10000
MAX_RECORDS = 2000
MAX_PAGES = 20
MAX_RESPONSE_BYTES = 4 * 1024 * 1024
MAX_CAPTURE_BYTES = 64 * 1024 * 1024
MAX_TOTAL_RESPONSE_BYTES = 32 * 1024 * 1024
MAX_ATTEMPTS = 3
REQUEST_TIMEOUT = 20
OVERALL_TIMEOUT = 600
RETRY_STATUSES = {429, 500, 502, 503, 504}
_PART = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]{0,199}\Z")
_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9:_.-]{0,199}\Z")
_UTC = re.compile(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z\Z")


class AdvisoryError(Exception):
    """Fixed, content-free failure category suitable for public receipts."""


def _require(condition, code):
    if not condition:
        raise AdvisoryError(code)


def canonical_bytes(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")


def sha256(value):
    return hashlib.sha256(value).hexdigest()


def utc_now():
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def _timestamp(value):
    _require(isinstance(value, str) and _UTC.fullmatch(value), "invalid_timestamp")
    try:
        return datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        raise AdvisoryError("invalid_timestamp") from None


def _same_modified_revision(left, right):
    """Compare at OSV batch precision, keeping original strings in evidence.

    Batch stubs can truncate a full record's nanoseconds to microseconds.
    datetime parsing truncates beyond six fractional digits (never rounds).
    Distinct updates inside that same UTC microsecond cannot be distinguished;
    this is a precision-limited consistency check, not exact revision identity.
    """
    return _timestamp(left) == _timestamp(right)


def _id(value):
    _require(isinstance(value, str) and _ID.fullmatch(value), "invalid_advisory_id")
    return value


def _object_pairs(pairs):
    result = {}
    for key, value in pairs:
        _require(key not in result, "duplicate_json_key")
        result[key] = value
    return result


def decode_json(raw):
    try:
        return json.loads(raw, object_pairs_hook=_object_pairs,
                          parse_constant=lambda _: (_ for _ in ()).throw(AdvisoryError("invalid_json")))
    except (ValueError, UnicodeError, RecursionError):
        raise AdvisoryError("invalid_json") from None


def normalize_components(value):
    """Accept nonempty GAV/PURL list, or {components: [...], unresolved: []}."""
    if isinstance(value, dict):
        _require(set(value) <= {"components", "unresolved"} and "components" in value,
                 "invalid_inventory")
        _require(value.get("unresolved", []) == [], "unresolved_inventory")
        value = value["components"]
    _require(isinstance(value, list) and 0 < len(value) <= MAX_COMPONENTS, "empty_or_unbounded_inventory")
    result = {}
    for item in value:
        if isinstance(item, str):
            match = re.fullmatch(r"pkg:maven/([^/@?#]+)/([^/@?#]+)@([^/@?#]+)", item)
            _require(match is not None, "unsupported_purl")
            group, name, version = (parse.unquote(p) for p in match.groups())
        else:
            _require(isinstance(item, dict) and set(item) == {"group", "name", "version"},
                     "invalid_component")
            group, name, version = (item[k] for k in ("group", "name", "version"))
        _require(all(isinstance(p, str) and _PART.fullmatch(p) for p in (group, name, version)),
                 "nonpublic_or_unresolved_coordinate")
        _require("." in group and not group.startswith(".") and not group.endswith(".")
                 and ".." not in group, "invalid_maven_group")
        _require("SNAPSHOT" not in version.upper() and not version.lower().startswith("latest.")
                 and version.lower() not in {"latest", "release", "unspecified"},
                 "unresolved_version")
        purl = f"pkg:maven/{group}/{name}@{version}"
        if isinstance(item, str):
            _require(item == purl, "noncanonical_purl")
        result[purl] = {"group": group, "name": name, "version": version, "purl": purl}
    return [result[k] for k in sorted(result)]


def _query(component):
    # Package/version is explicit; never combine version with a versioned PURL.
    return {"package": {"ecosystem": "Maven", "name": component["group"] + ":" + component["name"]},
            "version": component["version"]}


def _body(raw):
    _require(isinstance(raw, bytes) and len(raw) <= MAX_RESPONSE_BYTES, "response_size_limit")
    return decode_json(raw)


class _NoRedirect(request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise AdvisoryError("redirect_rejected")


class OsvClient:
    """Fixed HTTPS transport. Constructing this object does not make requests."""

    def __init__(self, opener=None, sleep=time.sleep, monotonic=time.monotonic, now=utc_now):
        self.opener = opener or request.build_opener(
            request.ProxyHandler({}), _NoRedirect(),
            request.HTTPSHandler(context=ssl.create_default_context()))
        self.sleep, self.monotonic, self.now = sleep, monotonic, now
        self.deadline = monotonic() + OVERALL_TIMEOUT
        self.exchanges = []
        self.total_response_bytes = 0

    def fetch(self, method, path, payload=None):
        _require((method == "POST" and path == "/v1/querybatch") or
                 (method == "GET" and re.fullmatch(r"/v1/vulns/[A-Za-z0-9:_.-]+", path)),
                 "invalid_endpoint")
        data = canonical_bytes(payload) if payload is not None else b""
        exchange = {"method": method, "path": path, "requestBodyBase64": base64.b64encode(data).decode(),
                    "requestSha256": sha256(data), "attempts": []}
        self.exchanges.append(exchange)
        for attempt in range(MAX_ATTEMPTS):
            remaining = self.deadline - self.monotonic()
            _require(remaining > 0, "overall_timeout")
            start = self.now()
            request_deadline = min(self.deadline, self.monotonic() + REQUEST_TIMEOUT)
            req = request.Request(BASE_URL + path, data=data if method == "POST" else None,
                                  method=method, headers={"Accept": "application/json", "Content-Type": "application/json",
                                                          "User-Agent": "OnDeviceAI-local-Maven-review/1"})
            status, raw, headers = None, b"", {}
            try:
                try:
                    response = self.opener.open(req, timeout=min(REQUEST_TIMEOUT, remaining))
                except error.HTTPError as exc:
                    response = exc
                with response:
                    status = response.code
                    headers = response.headers
                    _require(response.geturl() == BASE_URL + path, "redirect_rejected")
                    _require(headers.get("Content-Encoding", "identity").lower() in {"identity", ""},
                             "unsupported_content_encoding")
                    chunks, received = [], 0
                    reader = getattr(response, "read1", response.read)
                    while True:
                        _require(self.monotonic() < request_deadline, "request_timeout")
                        chunk = reader(min(65536, MAX_RESPONSE_BYTES + 1 - received))
                        if not chunk:
                            break
                        received += len(chunk)
                        self.total_response_bytes += len(chunk)
                        _require(received <= MAX_RESPONSE_BYTES, "response_size_limit")
                        _require(self.total_response_bytes <= MAX_TOTAL_RESPONSE_BYTES, "total_response_size_limit")
                        chunks.append(chunk)
                    raw = b"".join(chunks)
            except (error.URLError, TimeoutError, socket.timeout, OSError):
                exchange["attempts"].append({"startedAt": start, "finishedAt": self.now(), "status": "transport_error"})
                raise AdvisoryError("transport_failed") from None
            entry = {"startedAt": start, "finishedAt": self.now(), "status": status,
                     "responseSha256": sha256(raw), "responseBytes": len(raw)}
            exchange["attempts"].append(entry)
            if status == 200:
                _require(self.monotonic() <= self.deadline, "overall_timeout")
                exchange["responseBodyBase64"] = base64.b64encode(raw).decode()
                return _body(raw)
            _require(status in RETRY_STATUSES and attempt + 1 < MAX_ATTEMPTS, "http_request_failed")
            retry_after = headers.get("Retry-After", "")
            delay = min(int(retry_after), 5) if re.fullmatch(r"\d{1,5}", retry_after) else min(2 ** attempt, 5)
            _require(self.monotonic() + delay < self.deadline, "overall_timeout")
            self.sleep(delay)
        raise AdvisoryError("http_request_failed")


class _ReplayClient:
    def __init__(self, exchanges):
        _require(isinstance(exchanges, list) and len(exchanges) <= MAX_COMPONENTS + MAX_RECORDS,
                 "invalid_exchanges")
        self.exchanges, self.position = exchanges, 0
        self.validated_receipts = []

    def fetch(self, method, path, payload=None):
        _require(self.position < len(self.exchanges), "missing_exchange")
        item = self.exchanges[self.position]
        self.position += 1
        _require(isinstance(item, dict) and set(item) <= {
            "method", "path", "requestBodyBase64", "requestSha256", "attempts", "responseBodyBase64"},
            "invalid_exchange")
        data = canonical_bytes(payload) if payload is not None else b""
        _require(item.get("method") == method and item.get("path") == path and
                 item.get("requestSha256") == sha256(data) and
                 item.get("requestBodyBase64") == base64.b64encode(data).decode(), "request_binding_mismatch")
        attempts = item.get("attempts")
        _require(isinstance(attempts, list) and 0 < len(attempts) <= MAX_ATTEMPTS, "invalid_attempts")
        previous_end = None
        for i, attempt in enumerate(attempts):
            _require(isinstance(attempt, dict) and set(attempt) <= {
                "startedAt", "finishedAt", "status", "responseSha256", "responseBytes"}, "invalid_attempt")
            start, end = _timestamp(attempt.get("startedAt")), _timestamp(attempt.get("finishedAt"))
            _require(start <= end and (previous_end is None or start >= previous_end), "invalid_attempt_order")
            previous_end = end
            status = attempt.get("status")
            if i < len(attempts) - 1:
                _require(type(status) is int and status in RETRY_STATUSES, "invalid_retry_status")
            if status != "transport_error":
                _require(type(status) is int and 100 <= status <= 599 and
                         isinstance(attempt.get("responseSha256"), str) and
                         re.fullmatch(r"[a-f0-9]{64}", attempt["responseSha256"]) and
                         type(attempt.get("responseBytes")) is int and
                         0 <= attempt["responseBytes"] <= MAX_RESPONSE_BYTES, "invalid_response_receipt")
            else:
                _require(set(attempt) == {"startedAt", "finishedAt", "status"}, "invalid_transport_receipt")
        if attempts[-1]["status"] != 200:
            self.validated_receipts.append({k: item[k] for k in ("method", "path", "requestSha256", "attempts")})
        _require(attempts[-1]["status"] == 200, "unsuccessful_exchange")
        try:
            raw = base64.b64decode(item.get("responseBodyBase64", ""), validate=True)
        except (ValueError, binascii.Error):
            raise AdvisoryError("invalid_response_encoding") from None
        _require(sha256(raw) == attempts[-1]["responseSha256"] and
                 len(raw) == attempts[-1]["responseBytes"], "response_binding_mismatch")
        self.validated_receipts.append({k: item[k] for k in ("method", "path", "requestSha256", "attempts")})
        return _body(raw)


def _severity(record):
    severity, database = [], []
    locations = [("record", record)]
    affected = record.get("affected", [])
    _require(isinstance(affected, list) and len(affected) <= 2000, "invalid_affected")
    for index, item in enumerate(affected):
        _require(isinstance(item, dict), "invalid_affected")
        locations.append((f"affected[{index}]", item))
    for location, obj in locations:
        entries = obj.get("severity", [])
        _require(isinstance(entries, list) and len(entries) <= 20, "invalid_severity")
        for entry in entries:
            _require(isinstance(entry, dict) and set(entry) <= {"type", "score", "source"}
                     and {"type", "score"} <= set(entry), "invalid_severity")
            _require(all(isinstance(v, str) and 0 < len(v) <= 512 and
                         re.fullmatch(r"[A-Za-z0-9:./_-]+", v) for v in entry.values()), "invalid_severity")
            severity.append({"location": location, **entry})
        for field in ("database_specific", "ecosystem_specific"):
            specific = obj.get(field, {})
            _require(isinstance(specific, dict), "invalid_database_metadata")
            if "severity" in specific:
                value = specific["severity"]
                _require(isinstance(value, str) and 0 < len(value) <= 80 and
                         re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9 _.:-]*", value), "invalid_database_severity")
                database.append({"location": location + "." + field, "value": value})
    return severity, database


def _record(value, expected_id):
    _require(isinstance(value, dict) and value.get("id") == expected_id, "advisory_id_mismatch")
    _timestamp(value.get("modified"))
    aliases = value.get("aliases", [])
    _require(isinstance(aliases, list) and len(aliases) <= 1000, "invalid_aliases")
    aliases = sorted({_id(alias) for alias in aliases})
    severity, database = _severity(value)
    result = {"id": expected_id, "modified": value["modified"], "aliases": aliases,
              "severity": severity, "databaseSeverity": database}
    for key in ("published", "withdrawn"):
        if key in value:
            _timestamp(value[key])
            result[key] = value[key]
    return result


def _groups(records, matches):
    # An edge joins only an ID and its explicitly declared aliases. Do not join
    # every record in a package, related/upstream links, or all CVEs in a scan.
    parents = {}

    def find(item):
        parents.setdefault(item, item)
        root = item
        while parents[root] != root:
            root = parents[root]
        while parents[item] != item:
            parent = parents[item]
            parents[item] = root
            item = parent
        return root

    for record in records:
        root = find(record["id"])
        for alias in record["aliases"]:
            parents[find(alias)] = root
    groups = {}
    for identifier in parents:
        groups.setdefault(find(identifier), []).append(identifier)
    result = []
    for identifiers in groups.values():
        ids = sorted(identifiers)
        returned = sorted(r["id"] for r in records if r["id"] in identifiers)
        result.append({"identifiers": ids, "returnedIds": returned,
                       "cveAliases": [v for v in ids if re.fullmatch(r"CVE-\d{4}-\d{4,}", v)],
                       "ghsaAliases": [v for v in ids if v.startswith("GHSA-")],
                       "matchedPurls": sorted(p for p, found in matches.items() if set(found) & set(returned))})
    return sorted(result, key=lambda group: group["identifiers"])


def _scan(components, client, batch_size, matches, records):
    _require(type(batch_size) is int and 1 <= batch_size <= MAX_BATCH, "invalid_batch_size")
    all_ids = set()
    for start in range(0, len(components), batch_size):
        pending = [(c, None) for c in components[start:start + batch_size]]
        seen_tokens = {c["purl"]: set() for c, _ in pending}
        for page in range(MAX_PAGES):
            queries = []
            for component, token in pending:
                query = _query(component)
                if token is not None:
                    query["page_token"] = token
                queries.append(query)
            response = client.fetch("POST", "/v1/querybatch", {"queries": queries})
            _require(isinstance(response, dict) and set(response) == {"results"} and
                     isinstance(response["results"], list) and len(response["results"]) == len(pending),
                     "batch_result_count_mismatch")
            following = []
            for (component, _), result in zip(pending, response["results"]):
                _require(isinstance(result, dict) and set(result) <= {"vulns", "next_page_token"},
                         "invalid_batch_result")
                vulns = result.get("vulns", [])
                _require(isinstance(vulns, list) and len(vulns) <= MAX_RECORDS, "invalid_batch_vulnerabilities")
                for vuln in vulns:
                    _require(isinstance(vuln, dict) and set(vuln) == {"id", "modified"}, "invalid_batch_stub")
                    identifier = _id(vuln["id"])
                    _timestamp(vuln["modified"])
                    previous = matches[component["purl"]].get(identifier)
                    _require(previous is None or _same_modified_revision(previous, vuln["modified"]),
                             "advisory_changed_during_pagination")
                    if previous is None:
                        # Keep the original batch spelling. Later page spellings
                        # are also retained, byte for byte, in the capture.
                        matches[component["purl"]][identifier] = vuln["modified"]
                    all_ids.add(identifier)
                    _require(len(all_ids) <= MAX_RECORDS, "advisory_count_limit")
                token = result.get("next_page_token")
                if token is not None:
                    _require(isinstance(token, str) and 0 < len(token) <= 4096 and token.isascii()
                             and not any(ord(c) < 32 for c in token), "invalid_page_token")
                    _require(token not in seen_tokens[component["purl"]], "repeated_page_token")
                    seen_tokens[component["purl"]].add(token)
                    following.append((component, token))
            pending = following
            if not pending:
                break
        _require(not pending, "pagination_limit")
    identifiers = sorted({identifier for found in matches.values() for identifier in found})
    _require(len(identifiers) <= MAX_RECORDS, "advisory_count_limit")
    for identifier in identifiers:
        record = _record(client.fetch("GET", "/v1/vulns/" + identifier), identifier)
        records.append(record)
        # Preserve the fetched record even on a consistency failure. Changes
        # distinguishable at the batch's microsecond precision remain incomplete.
        _require(all(_same_modified_revision(found.get(identifier, record["modified"]), record["modified"])
                     for found in matches.values()), "advisory_changed_during_hydration")


def _report(components, client, batch_size):
    report = {"schemaVersion": 1, "status": "incomplete", "securityComplete": False,
              "source": "OSV.dev", "ecosystem": "Maven", "components": components,
              "componentCount": len(components), "componentSetSha256": sha256(canonical_bytes(components)),
              "notCovered": ["npm", "Swift_packages", "OS_frameworks", "model_weights", "unresolved_components",
                             "native_components_without_Maven_coordinates", "license_compatibility", "unknown_vulnerabilities"],
              "severityInterpretation": "database_values_preserved_no_local_CVSS_evaluation",
              "modifiedTimestampComparison": {
                  "precision": "UTC_microsecond_truncation",
                  "subMicrosecondChangesDistinguished": False,
                  "originalTimestampStringsRetainedInCapture": True,
              },
              "queryMeaning": "OSV_reported_matches_for_exact_versions_not_independent_range_evaluation"}
    matches = {c["purl"]: {} for c in components}
    records = []
    try:
        _scan(components, client, batch_size, matches, records)
        if isinstance(client, _ReplayClient):
            _require(client.position == len(client.exchanges), "extra_exchange")
        report.update(status="complete_with_advisories" if records else "complete_no_known_advisories",
                      returnedAdvisoryIds=sorted(r["id"] for r in records), records=records,
                      matchedComponents=[{"purl": p, "advisories": [{"id": i, "modified": values[i]}
                                                                  for i in sorted(values)]} for p, values in matches.items()],
                      advisoryGroups=_groups(records, matches), withdrawnRecordCount=sum("withdrawn" in r for r in records))
    except AdvisoryError as exc:
        report["failureReason"] = str(exc)
    report.setdefault("returnedAdvisoryIds", sorted({identifier for found in matches.values() for identifier in found}))
    report.setdefault("records", records)
    report["advisoryRecordCount"] = len(records)
    report.setdefault("matchedComponents", [{"purl": p, "advisories": [{"id": i, "modified": values[i]}
                                                                       for i in sorted(values)]} for p, values in matches.items()])
    report["exchanges"] = [{"method": e.get("method"), "path": e.get("path"),
                            "requestSha256": e.get("requestSha256"), "attempts": e.get("attempts", [])}
                           for e in client.exchanges] if not isinstance(client, _ReplayClient) else client.validated_receipts
    return report


def query_components(value, client=None, batch_size=DEFAULT_BATCH):
    """Explicit network entry point; inject a fixture client for offline tests."""
    components = normalize_components(value)
    client = client or OsvClient()
    report = _report(components, client, batch_size)
    capture = {"schemaVersion": 1, "components": components, "batchSize": batch_size,
               "exchanges": client.exchanges}
    # Reparse through the same offline evidence checks before success is emitted.
    checked = normalize_evidence(value, capture)
    if report["status"] == "incomplete":
        checked["failureReason"] = report["failureReason"]
        checked["status"] = "incomplete"
    return checked, capture


def normalize_evidence(value, capture):
    components = normalize_components(value)
    _require(isinstance(capture, dict) and set(capture) == {"schemaVersion", "components", "batchSize", "exchanges"}
             and type(capture["schemaVersion"]) is int and capture["schemaVersion"] == 1, "invalid_capture")
    _require(capture["components"] == components, "inventory_binding_mismatch")
    _require(len(canonical_bytes(capture)) <= MAX_CAPTURE_BYTES, "capture_size_limit")
    client = _ReplayClient(capture["exchanges"])
    result = _report(components, client, capture["batchSize"])
    # Only validated metadata is copied out. Invalid exchanges cannot inject
    # arbitrary fields or private strings into the normalized public report.
    result["captureSha256"] = sha256(canonical_bytes(capture))
    return result


def _load(path, limit=MAX_CAPTURE_BYTES):
    with Path(path).open("rb") as source:
        raw = source.read(limit + 1)
    _require(len(raw) <= limit, "input_size_limit")
    return decode_json(raw), sha256(raw)


def _write_new(path, value):
    with Path(path).open("x", encoding="utf-8") as destination:
        json.dump(value, destination, indent=2, allow_nan=False)
        destination.write("\n")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--components", required=True)
    parser.add_argument("--output", required=True)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--query", action="store_true", help="Opt in to public Maven GAV queries to fixed OSV HTTPS endpoints")
    mode.add_argument("--evidence", help="Offline replay of a local raw API capture")
    parser.add_argument("--capture-output", help="Required for --query; new local file for exact raw public API evidence")
    parser.add_argument("--batch-size", type=int, default=DEFAULT_BATCH)
    args = parser.parse_args(argv)
    try:
        _require(not Path(args.output).exists(), "output_exists")
        _require(bool(args.capture_output) == bool(args.query), "capture_output_required_only_for_query")
        if args.capture_output:
            _require(not Path(args.capture_output).exists() and
                     Path(args.capture_output).resolve() != Path(args.output).resolve(), "capture_output_exists")
        components, inventory_sha = _load(args.components, 4 * 1024 * 1024)
        if args.query:
            report, capture = query_components(components, batch_size=args.batch_size)
            _write_new(args.capture_output, capture)
        else:
            capture, _ = _load(args.evidence)
            report = normalize_evidence(components, capture)
        report["inventoryFileSha256"] = inventory_sha
        _write_new(args.output, report)
        print(json.dumps({"status": report["status"], "componentCount": report["componentCount"]}))
        return 2 if report["status"] == "incomplete" else (1 if report["records"] else 0)
    except (AdvisoryError, OSError, ValueError, TypeError, RecursionError):
        print('{"status":"incomplete","failureReason":"invalid_input_or_output"}')
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
