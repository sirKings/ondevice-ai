#!/usr/bin/env python3
"""Bounded, local-only audit of metadata-selected Maven snapshot publications.

Never extracts or executes archive contents, contacts repositories, or prints
matched credential/path values. This is not legal clearance, an SBOM, or a full
credential/vulnerability audit.
"""

import argparse
from collections import Counter
import hashlib
import io
import ipaddress
import json
from pathlib import Path, PurePosixPath
import re
import stat
import urllib.parse
import xml.etree.ElementTree as ET
import zipfile


LIBRARIES = (
    "core", "routing", "runtime", "testkit", "adapter-apple", "adapter-gemini", "adapter-gemini-firebase",
    "adapter-mlkit", "model-management", "local-resources", "adapter-litert", "apple-bindings", "structured-output",
    "sessions", "session-storage-sqldelight", "retrieval", "retrieval-storage-sqldelight", "embedding-tokenizer", "adapter-onnx",
)
ANDROID_ONLY = {"adapter-gemini-firebase", "adapter-mlkit"}
MAX_METADATA_BYTES = 262144
MAX_ARTIFACT_BYTES = 134217728
MAX_ENTRY_BYTES = 16777216
MAX_TOTAL_BYTES = 536870912
MAX_ARCHIVE_ENTRIES = 10000
MAX_ARCHIVE_DEPTH = 2
MAX_LICENSE_BYTES = 16384
SDK_LICENSE_SHA256 = "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"
NS = {"m": "http://maven.apache.org/POM/4.0.0"}
RECOGNIZERS = {
    "private_key_material": re.compile(rb"-----BEGIN (?:RSA |EC |OPENSSH |ENCRYPTED |DSA )?PRIVATE KEY-----"),
    "service_account_configuration": re.compile(rb'"type"\s*:\s*"service_account"'),
    "cloud_credential_candidate": re.compile(
        rb"(?:AIza[0-9A-Za-z_-]{35}|(?:AKIA|ASIA)[A-Z0-9]{16}|gh[pousr]_[A-Za-z0-9]{20,}|"
        rb"github_pat_[A-Za-z0-9_]{30,}|sk-(?:proj-|ant-)?[A-Za-z0-9_-]{24,})"
    ),
    "refresh_token_literal": re.compile(rb'"refresh_token"\s*:\s*"[^"\r\n]{20,}"'),
    "absolute_home_or_workspace_path": re.compile(rb"(?:/Users/[^/\x00\r\n\t ]+/|/home/[^/\x00\r\n\t ]+/|[A-Za-z]:\\Users\\[^\\\x00\r\n]+\\)"),
}
SENSITIVE_NAMES = re.compile(
    r"(?i)(?:google-services[^/]*\.json$|GoogleService-Info\.plist$|\.(?:apk|aab|ipa|litertlm|onnx|tflite|gguf|safetensors|p8|p12|jks|keystore|key)$|"
    r"(?:^|/)(?:\.env(?:\.[^/]*)?|test-results|sample-validation|device-results|benchmark-assets)(?:/|$)|"
    r"(?:^|/)TEST-[^/]+\.xml$|\.xcresult(?:/|$)|(?:^|/)dev/ondevice/ai/sample/)")


class AuditError(ValueError):
    pass


def expected_publications():
    result = {}
    for library in LIBRARIES:
        targets = [""]
        if library != "apple-bindings":
            targets.append("-android")
        if library not in ANDROID_ONLY:
            targets.extend(("-jvm", "-iosarm64", "-iossimulatorarm64"))
        for target in targets:
            result[library + target] = library
    return result


def _xml(raw):
    if b"<!DOCTYPE" in raw.upper() or b"<!ENTITY" in raw.upper():
        raise AuditError("XML entities are outside the audit format")
    return ET.fromstring(raw)


def _safe_label(value):
    encoded = str(value).encode("utf-8", "replace")
    if (len(encoded) > 1024 or b"://" in encoded
            or any(part.startswith(("/", "\\")) for part in str(value).split("!"))
            or any(pattern.search(encoded) for pattern in RECOGNIZERS.values())):
        return "[redacted-path]"
    return str(value)


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise AuditError("Duplicate JSON metadata key")
        result[key] = value
    return result


def _authored_fixture_hashes():
    directory = Path(__file__).resolve().parents[2] / "native-test-fixtures/onnx"
    return {hashlib.sha256(path.read_bytes()).hexdigest() for path in directory.glob("*.onnx") if path.stat().st_size <= 65536}


class Auditor:
    def __init__(self, repository, group="dev.ondevice.ai", version="0.1.0-SNAPSHOT"):
        self.root = Path(repository).resolve()
        self.group, self.version = group, version
        if (not re.fullmatch(r"[A-Za-z0-9]+(?:\.[A-Za-z0-9]+)+", group)
                or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,100}", version)):
            raise AuditError("Unsupported coordinate format")
        self.findings = []
        self.counts = Counter()
        self.selected = {}
        self.sources = []
        self.variants = {}
        self.poms = []
        self.digests = {}
        self.top_archives_with_license = 0
        self.metadata_digests = {}
        self.authored_fixtures = _authored_fixture_hashes()

    def finding(self, location, kind, severity="error", **extra):
        self.findings.append({"path": _safe_label(location), "classification": kind, "severity": severity, **extra})

    def label(self, path):
        try:
            return _safe_label(Path(path).relative_to(self.root).as_posix())
        except ValueError:
            return "[outside-staging]"

    def read(self, path, maximum):
        if not path.resolve().is_relative_to(self.root) or any(p.is_symlink() for p in (path, *path.parents)):
            raise AuditError("An audit input is not an owned regular staging path")
        if not path.is_file() or path.stat().st_size > maximum:
            raise AuditError("An audit input exceeds its regular-file bound")
        with path.open("rb") as source:
            raw = source.read(maximum + 1)
        if len(raw) > maximum:
            raise AuditError("An audit input changed beyond its bound")
        return raw

    def scan(self, raw, location, textual=False):
        for kind, pattern in RECOGNIZERS.items():
            if pattern.search(raw):
                self.finding(location, kind, "review" if kind == "absolute_home_or_workspace_path" else "error", textual=textual)

    def inventory(self):
        for metadata in sorted(self.root.rglob("maven-metadata.xml")):
            try:
                raw_metadata = self.read(metadata, MAX_METADATA_BYTES)
                tree = _xml(raw_metadata)
                if tree.findtext("version") != self.version:
                    continue  # Artifact-level version lists and other versions are not selected.
                artifact = tree.findtext("artifactId") or ""
                if tree.findtext("groupId") != self.group or artifact not in expected_publications():
                    self.finding(self.label(metadata), "unexpected_publication_coordinate")
                    continue
                expected_parent = self.root.joinpath(*self.group.split("."), artifact, self.version)
                if metadata.parent != expected_parent or artifact in self.selected:
                    raise AuditError("Publication metadata directory differs from its coordinate")
                files = {}
                values = set()
                for row in tree.findall("versioning/snapshotVersions/snapshotVersion"):
                    extension, classifier, value = row.findtext("extension"), row.findtext("classifier") or "", row.findtext("value") or ""
                    ordinary_target = (extension in {"pom", "module", "json", "jar", "aar", "klib"}
                                       and classifier in {"", "sources", "metadata", "kotlin-tooling-metadata", "javadoc"})
                    license_target = extension == "txt" and classifier == "license"
                    if (not (ordinary_target or license_target)
                            or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,150}", value)):
                        raise AuditError("Unsupported snapshot metadata target")
                    suffix = ("-" + classifier if classifier else "") + "." + extension
                    alias = artifact + "-" + self.version + suffix
                    path = metadata.parent / (artifact + "-" + value + suffix)
                    if alias in files:
                        raise AuditError("Duplicate metadata-selected file")
                    if not path.is_file():
                        self.finding(self.label(path), "missing_selected_snapshot_file")
                    files[alias] = (path, extension, classifier)
                    values.add(value)
                if not files:
                    raise AuditError("No snapshot files selected")
                if len(values) != 1:
                    self.finding(self.label(metadata), "mixed_snapshot_values_within_publication")
                self.selected[artifact] = {"files": files, "snapshotValues": sorted(values)}
                self.metadata_digests[metadata] = hashlib.sha256(raw_metadata).hexdigest()
            except (AuditError, OSError, ET.ParseError):
                self.finding(self.label(metadata), "invalid_or_unbounded_maven_metadata")
        for artifact in sorted(set(expected_publications()) - set(self.selected)):
            self.finding(artifact, "missing_expected_publication")

    def archive(self, raw, location, depth=0):
        try:
            with zipfile.ZipFile(io.BytesIO(raw)) as archive:
                entries = archive.infolist()
                if len(entries) > MAX_ARCHIVE_ENTRIES or len({e.filename for e in entries}) != len(entries):
                    raise AuditError("Archive entry inventory exceeds its bound or contains duplicates")
                self.counts["zipContainers"] += 1
                self.counts["zipEntries"] += len(entries)
                source_count, license_count = 0, 0
                license_entries_before = self.counts["sdkLicenseArchiveEntriesVerified"]
                for entry in entries:
                    name = entry.filename
                    label = location + "!" + _safe_label(name)
                    parts = PurePosixPath(name)
                    if parts.is_absolute() or ".." in parts.parts or stat.S_IFMT(entry.external_attr >> 16) == stat.S_IFLNK:
                        self.finding(label, "unsafe_archive_entry_name_or_symlink")
                    if entry.is_dir():
                        continue
                    sensitive_name = bool(SENSITIVE_NAMES.search(name))
                    if entry.file_size > MAX_ENTRY_BYTES or self.counts["scannedEntryBytes"] + entry.file_size > MAX_TOTAL_BYTES:
                        if sensitive_name:
                            self.finding(label, "unexpected_model_private_or_test_payload_name")
                        self.finding(label, "archive_content_scan_bound_exceeded")
                        continue
                    with archive.open(entry) as source:
                        data = source.read(MAX_ENTRY_BYTES + 1)
                    if len(data) > MAX_ENTRY_BYTES:
                        self.finding(label, "archive_content_scan_bound_exceeded")
                        continue
                    self.counts["scannedEntryBytes"] += len(data)
                    authored_fixture = name.endswith(".onnx") and hashlib.sha256(data).hexdigest() in self.authored_fixtures
                    if authored_fixture:
                        self.counts["authoredOnnxFixtures"] += 1
                    elif sensitive_name:
                        self.finding(label, "unexpected_model_private_or_test_payload_name")
                    textual = b"\0" not in data and (name.endswith((".kt", ".java", ".json", ".xml", ".properties", ".txt", ".md", ".MF")) or name.endswith("manifest"))
                    self.scan(data, label, textual)
                    if name == "META-INF/LICENSE":
                        if len(data) > MAX_LICENSE_BYTES or hashlib.sha256(data).hexdigest() != SDK_LICENSE_SHA256:
                            self.finding(label, "sdk_license_archive_digest_mismatch")
                        else:
                            self.counts["sdkLicenseArchiveEntriesVerified"] += 1
                    source_count += name.endswith((".kt", ".java"))
                    license_count += bool(re.search(r"(?i)(?:^|/)(?:LICENSE|NOTICE|ThirdPartyNotices)(?:\.|$)", name))
                    if name.endswith((".jar", ".aar", ".klib")) and zipfile.is_zipfile(io.BytesIO(data)):
                        if depth >= MAX_ARCHIVE_DEPTH:
                            self.finding(label, "nested_archive_scan_depth_exceeded")
                        else:
                            self.archive(data, label, depth + 1)
                if depth == 0:
                    self.top_archives_with_license += license_count > 0
                    if not location.endswith(".klib"):
                        if self.counts["sdkLicenseArchiveEntriesVerified"] == license_entries_before:
                            self.finding(location, "archive_missing_verified_sdk_license")
                        else:
                            self.counts["topLevelJarAarWithVerifiedSdkLicense"] += 1
                return source_count
        except (AuditError, OSError, RuntimeError, zipfile.BadZipFile, NotImplementedError):
            self.finding(location, "invalid_or_unbounded_zip_archive")
            return 0

    def pom(self, raw, artifact, location):
        root = _xml(raw)
        fields = {name: root.findtext("m:" + name, namespaces=NS) for name in ("groupId", "artifactId", "version", "packaging")}
        if (fields["groupId"], fields["artifactId"], fields["version"]) != (self.group, artifact, self.version):
            self.finding(location, "pom_coordinate_mismatch")
        licenses = [row.findtext("m:name", namespaces=NS) for row in root.findall("m:licenses/m:license", NS)]
        if licenses != ["The Apache License, Version 2.0"]:
            self.finding(location, "sdk_source_license_declaration_differs")
        dependencies = [{key: row.findtext("m:" + key, namespaces=NS) for key in ("groupId", "artifactId", "version", "scope")}
                        for row in root.findall("m:dependencies/m:dependency", NS)]
        for dependency in dependencies:
            if dependency["groupId"] == self.group and dependency["artifactId"] not in expected_publications():
                self.finding(location, "unexpected_internal_pom_dependency")
        urls = [node.text or "" for node in root.iter() if node.tag.rsplit("}", 1)[-1] in {"url", "connection", "developerConnection"}]
        for value in urls:
            parsed = urllib.parse.urlsplit(value.removeprefix("scm:git:"))
            hostname = parsed.hostname or ""
            private_host = hostname in {"localhost", ""} or hostname.endswith((".local", ".internal"))
            try:
                private_host |= ipaddress.ip_address(hostname).is_private
            except ValueError:
                pass
            if parsed.scheme not in {"http", "https"} or parsed.username or parsed.password or parsed.query or parsed.fragment or private_host:
                self.finding(location, "nonpublic_or_credential_bearing_pom_url")
        self.poms.append({"artifact": artifact, "packaging": fields["packaging"] or "jar",
                          "sourceLicenseNames": [_safe_label(value) for value in licenses], "projectUrlPresent": root.find("m:url", NS) is not None,
                          "scmPresent": root.find("m:scm", NS) is not None, "developersPresent": root.find("m:developers", NS) is not None,
                          "dependencies": [{key: _safe_label(value) if value is not None else None for key, value in row.items()} for row in dependencies]})

    def json_metadata(self, value, location):
        if isinstance(value, dict):
            for key, content in value.items():
                normalized = key.replace("_", "").replace("-", "").lower()
                if normalized in {"password", "privatekey", "apikey", "clientsecret", "accesstoken", "refreshtoken"} and content:
                    self.finding(location, "credential_metadata_field")
                if key == "url" and isinstance(content, str):
                    parsed = urllib.parse.urlsplit(content)
                    if parsed.scheme or parsed.netloc or parsed.query or parsed.fragment:
                        self.finding(location, "nonlocal_or_credential_bearing_gradle_metadata_url")
                self.json_metadata(content, location)
        elif isinstance(value, list):
            for item in value:
                self.json_metadata(item, location)

    def inspect(self):
        for artifact, publication in sorted(self.selected.items()):
            for alias, (path, extension, classifier) in publication["files"].items():
                location = self.label(path)
                try:
                    raw = self.read(path, MAX_LICENSE_BYTES if extension == "txt" and classifier == "license" else MAX_ARTIFACT_BYTES)
                    self.counts["selectedFiles"] += 1
                    self.counts[extension + "Files"] += 1
                    self.digests[location] = {algorithm: hashlib.new(algorithm, raw).hexdigest() for algorithm in ("sha256", "sha512", "sha1", "md5")}
                    self.scan(raw, location, extension not in {"jar", "aar", "klib"})
                    for algorithm, digest in self.digests[location].items():
                        sidecar = Path(str(path) + "." + algorithm)
                        if not sidecar.is_file() or self.read(sidecar, 512).decode().strip() != digest:
                            self.finding(location, "missing_or_mismatched_checksum_sidecar")
                        self.counts["sidecarChecks"] += 1
                    if extension == "txt" and classifier == "license":
                        if hashlib.sha256(raw).hexdigest() != SDK_LICENSE_SHA256:
                            self.finding(location, "sdk_license_sidecar_digest_mismatch")
                        else:
                            self.counts["sdkLicenseSidecarsVerified"] += 1
                    elif extension in {"jar", "aar", "klib"}:
                        self.counts["topLevelArchives"] += 1
                        source_count = self.archive(raw, location)
                        if classifier == "sources":
                            intentional_empty = artifact in ANDROID_ONLY
                            self.sources.append({"artifact": artifact, "sourceEntries": source_count, "intentionalEmptyCommonSources": intentional_empty and source_count == 0})
                            if source_count == 0 and not intentional_empty:
                                self.finding(location, "source_jar_contains_no_source_files")
                        if classifier == "javadoc":
                            self.finding(location, "documentation_archive_requires_separate_content_review", "review")
                    elif extension == "pom":
                        self.pom(raw, artifact, location)
                    elif extension == "module":
                        module = json.loads(raw, object_pairs_hook=_unique_object)
                        if (not isinstance(module, dict) or not isinstance(module.get("component"), dict)
                                or not isinstance(module.get("variants"), list)
                                or any(not isinstance(row, dict) or not isinstance(row.get("name"), str) for row in module["variants"])):
                            raise AuditError("Unsupported Gradle module structure")
                        self.json_metadata(module, location)
                        component = module["component"]
                        if component.get("group") != self.group or component.get("version") != self.version or component.get("module") != expected_publications()[artifact]:
                            self.finding(location, "gradle_module_component_mismatch")
                        else:
                            self.variants[artifact] = module
                    elif extension == "json":
                        self.json_metadata(json.loads(raw, object_pairs_hook=_unique_object), location)
                except (AuditError, OSError, UnicodeError, ValueError, KeyError, TypeError, AttributeError, RecursionError, ET.ParseError):
                    self.finding(location, "invalid_or_unbounded_selected_artifact")
            required = {(extension, classifier) for _, extension, classifier in publication["files"].values()}
            if not {("pom", ""), ("module", ""), ("jar", "sources"), ("txt", "license")} <= required:
                self.finding(artifact, "publication_missing_pom_module_sources_or_license")

    def check_variants(self):
        for artifact, module in self.variants.items():
            component = module["component"]
            if "url" in component and not self.valid_redirect(artifact, component["module"], component["url"]):
                self.finding(artifact, "unresolved_or_nonlocal_component_redirect")
            self.counts["gradleVariantCount"] += len(module["variants"])
            for variant in module["variants"]:
                for file in variant.get("files", []):
                    selected = self.selected[artifact]["files"].get(file.get("url"))
                    if selected is None:
                        self.finding(artifact, "unresolved_gradle_variant_file")
                        continue
                    path = selected[0]
                    self.counts["variantFileChecks"] += 1
                    if not path.is_file() or path.stat().st_size != file.get("size"):
                        self.finding(self.label(path), "gradle_variant_size_mismatch")
                    for algorithm in ("sha256", "sha512", "sha1", "md5"):
                        self.counts["variantDigestChecks"] += 1
                        if file.get(algorithm) != self.digests.get(self.label(path), {}).get(algorithm):
                            self.finding(self.label(path), "gradle_variant_digest_mismatch")
                target = variant.get("available-at")
                if target is not None:
                    self.counts["variantRedirectChecks"] += 1
                    other = target.get("module")
                    if (target.get("group") != self.group or target.get("version") != self.version or other not in self.selected
                            or not self.valid_redirect(artifact, other, target.get("url", ""))):
                        self.finding(artifact, "unresolved_or_nonlocal_variant_redirect")

    def valid_redirect(self, origin, target, value):
        url = urllib.parse.urlsplit(value)
        if url.scheme or url.netloc or url.query or url.fragment or target not in self.selected:
            return False
        origin_dir = self.root.joinpath(*self.group.split("."), origin, self.version)
        destination = (origin_dir / url.path).resolve()
        target_dir = self.root.joinpath(*self.group.split("."), target, self.version)
        return destination.parent == target_dir and destination.name in self.selected[target]["files"]

    def result(self, inventory_log=None):
        self.inventory()
        self.inspect()
        self.check_variants()
        configured = {}
        if inventory_log is not None:
            raw = Path(inventory_log).read_bytes()
            if len(raw) > MAX_METADATA_BYTES:
                raise AuditError("Inventory log exceeds its bound")
            for line in raw.decode("utf-8", "replace").splitlines():
                match = re.fullmatch(r":([a-z][a-z0-9-]*): ([A-Za-z0-9, ]+)", line)
                if match:
                    if match[1] in LIBRARIES:
                        configured[match[1]] = match[2].split(", ")
                    else:
                        self.finding("publication-inventory", "unexpected_configured_publication")
            if set(configured) != set(LIBRARIES) or sum(map(len, configured.values())) != len(expected_publications()):
                self.finding("publication-inventory", "configured_inventory_differs_from_expected_libraries")
        for metadata, expected in self.metadata_digests.items():
            try:
                unchanged = hashlib.sha256(self.read(metadata, MAX_METADATA_BYTES)).hexdigest() == expected
            except (AuditError, OSError):
                unchanged = False
            if not unchanged:
                self.finding(self.label(metadata), "staging_metadata_changed_during_audit")
        manifest = "\n".join(path + " " + values["sha256"] for path, values in sorted(self.digests.items()))
        return {
            "schemaVersion": 1, "status": "needs_review" if self.findings else "passed",
            "group": self.group, "version": self.version, "libraryCount": len(LIBRARIES),
            "selectedPublicationCount": len(self.selected), "counts": dict(self.counts),
            "selectionManifestSha256": hashlib.sha256(manifest.encode()).hexdigest(),
            "selectedPublications": {name: {"library": expected_publications()[name], "snapshotValues": [_safe_label(value) for value in row["snapshotValues"]]}
                                     for name, row in sorted(self.selected.items())},
            "configuredInventory": configured, "sourceJars": self.sources, "poms": self.poms,
            "topLevelArchivesWithLicenseNotice": self.top_archives_with_license,
            "findingCounts": dict(Counter(row["classification"] for row in self.findings)), "findings": self.findings,
            "limitations": ["Bounded recognizers do not establish complete credential or private-content absence.",
                            "No dependency resolution, vulnerability database, SBOM or legal clearance is performed.",
                            "Only metadata-selected files for this version are inspected; older snapshot files are excluded."]}


def audit(repository, inventory_log=None, group="dev.ondevice.ai", version="0.1.0-SNAPSHOT"):
    return Auditor(repository, group, version).result(inventory_log)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", type=Path, default=Path("build/maven-staging"))
    parser.add_argument("--inventory-log", type=Path)
    parser.add_argument("--group", default="dev.ondevice.ai")
    parser.add_argument("--version", default="0.1.0-SNAPSHOT")
    args = parser.parse_args(argv)
    try:
        result = audit(args.repository, args.inventory_log, args.group, args.version)
    except (AuditError, OSError, ValueError, KeyError, TypeError, AttributeError, RecursionError):
        print(json.dumps({"schemaVersion": 1, "status": "failed", "classification": "invalid_or_unreadable_staging_input"}))
        return 2
    print(json.dumps(result, indent=2))
    return 0 if result["status"] == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
