#!/usr/bin/env python3
"""Bounded, local-only audit of selected Maven snapshot or exact release publications.

Never extracts or executes archive contents, contacts repositories, or prints
matched credential/path values. This is not legal clearance, an SBOM, or a full
credential/vulnerability audit.
"""

import argparse
from collections import Counter
import hashlib
from html.parser import HTMLParser
import io
import ipaddress
import json
from pathlib import Path, PurePosixPath
import re
import stat
import struct
import urllib.parse
import xml.etree.ElementTree as ET
import zipfile
import zlib


LIBRARIES = (
    "core", "routing", "runtime", "testkit", "adapter-apple", "adapter-gemini", "adapter-gemini-firebase",
    "adapter-mlkit", "model-management", "local-resources", "adapter-litert", "apple-bindings", "structured-output",
    "sessions", "session-storage-sqldelight", "retrieval", "retrieval-storage-sqldelight", "embedding-tokenizer", "adapter-onnx",
    "adapter-apple-ios", "adapter-onnx-ios", "adapter-litert-ios",
)
ANDROID_ONLY = {"adapter-gemini-firebase", "adapter-mlkit"}
IOS_ONLY = {"adapter-apple-ios", "adapter-onnx-ios", "adapter-litert-ios"}
MAX_METADATA_BYTES = 262144
MAX_ARTIFACT_BYTES = 134217728
MAX_ENTRY_BYTES = 16777216
MAX_PINNED_VENDOR_ENTRY_BYTES = 50331648
MAX_PINNED_SOURCE_BUILT_ENTRY_BYTES = 50331648
VENDOR_HASH_CHUNK_BYTES = 65536
MAX_TOTAL_BYTES = 536870912
MAX_ARCHIVE_ENTRIES = 10000
MAX_ARCHIVE_DEPTH = 2
MAX_LICENSE_BYTES = 16384
MAX_DOCUMENTATION_PAGE_BYTES = 2097152
MAX_DOCUMENTATION_HTML_BYTES = 33554432
SDK_LICENSE_SHA256 = "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"
HASH_ALGORITHMS = ("sha256", "sha512", "sha1", "md5")
NATIVE_BRIDGE_CLASSIFIER = "cinterop-nativeBridge"
NATIVE_BRIDGE_ARTIFACTS = frozenset(
    library + target for library in IOS_ONLY
    for target in ("-iosarm64", "-iossimulatorarm64")
)
# These exact original ARM64 ar member bytes were independently derived from
# official onnxruntime.xcframework.zip: 50,209,008 bytes, SHA-256
# c0be787ef509d06261f0e5232a381de577f38a5ea60d7d9810ed014c99e90142.
# Verification identifies unchanged vendor bytes, including upstream build paths;
# it does not establish legal/security clearance or exact source correspondence.
PINNED_VENDOR_ENTRIES = {
    (group, artifact, NATIVE_BRIDGE_CLASSIFIER, name): (size, digest)
    for group in ("dev.ondevice.ai", "io.github.sirkings.ondeviceai")
    for artifact, name, size, digest in (
        ("adapter-onnx-ios-iosarm64", "default/targets/ios_arm64/included/libonnxruntime.a", 40910672,
         "6609274659b5f54da9d7415a2243c733fff4d61f55891c63fecc68a9cac501ba"),
        ("adapter-onnx-ios-iossimulatorarm64", "default/targets/ios_simulator_arm64/included/libonnxruntime.a", 40661912,
         "0f2d65b32c6d9d1e630cc230fc9bdc29338091040f88ce9b90a117afddf43b08"),
    )
}
# Source-built v0.20.0 CPU derivative, source 95df4c2a932b4917ace66fcfef6c154e8d2a6699,
# FST disabled, LLGuidance/constrained decoding enabled. Final bundle manifest:
# 69,568 bytes, SHA-256 c3eed0b04cfdd25ae353b63c775b35f5516f9bc83207ee2ee48db0c1a7463c5c.
# These entries receive only an exact-pin size allowance. Their complete contents
# remain recognizer-scanned; they are not original vendor bytes or security clearance.
PINNED_SOURCE_BUILT_ENTRIES = {
    (group, artifact, NATIVE_BRIDGE_CLASSIFIER, name): (size, digest)
    for group in ("dev.ondevice.ai", "io.github.sirkings.ondeviceai")
    for artifact, name, size, digest in (
        ("adapter-litert-ios-iosarm64", "default/targets/ios_arm64/included/libLiteRTLMCPU.a", 44824920,
         "fb8455a4a687c41a972a60f64f33ba7399913d2ac9d9663edd17fc05cde6a88f"),
        ("adapter-litert-ios-iossimulatorarm64", "default/targets/ios_simulator_arm64/included/libLiteRTLMCPU.a", 44888120,
         "3883a22bca3595100e258dfbf6bc077d93f8f4cb552cc2b8177d2cd3906b2ceb"),
    )
}
# Small public API anchors identify each owning module, rather than claiming
# complete API coverage. Review this map when a public anchor is renamed.
DOCUMENTATION_MODULES = {
    "core": ("dev.ondevice.ai.core", ("InferenceProvider", "Capability")),
    "routing": ("dev.ondevice.ai.routing", ("InferenceRouter",)),
    "runtime": ("dev.ondevice.ai.runtime", ("HybridAi", "OnDeviceAi")),
    "testkit": ("dev.ondevice.ai.testkit", ("ScriptedProvider",)),
    "adapter-apple": ("dev.ondevice.ai.apple", ("AppleProvider",)),
    "adapter-apple-ios": ("dev.ondevice.ai.apple", ("IosAppleBackend",)),
    "adapter-gemini": ("dev.ondevice.ai.gemini", ("GeminiProvider",)),
    "adapter-gemini-firebase": ("dev.ondevice.ai.gemini.firebase", ("FirebaseGeminiProvider",)),
    "adapter-mlkit": ("dev.ondevice.ai.mlkit", ("MlKitProvider",)),
    "model-management": ("dev.ondevice.ai.models", ("ModelStore",)),
    "local-resources": ("dev.ondevice.ai.resources", ("LocalInferenceResources",)),
    "adapter-litert": ("dev.ondevice.ai.litert", ("LiteRtProvider",)),
    "adapter-litert-ios": ("dev.ondevice.ai.litert", ("IosLiteRtBackend",)),
    "apple-bindings": ("dev.ondevice.ai.bindings", ("AppleAiStream",)),
    "structured-output": ("dev.ondevice.ai.structured", ("StructuredAi",)),
    "sessions": ("dev.ondevice.ai.sessions", ("ChatSession",)),
    "session-storage-sqldelight": ("dev.ondevice.ai.sessions.sqldelight", ("SqlDelightSessionStore",)),
    "retrieval": ("dev.ondevice.ai.retrieval", ("OfflineRetriever",)),
    "retrieval-storage-sqldelight": ("dev.ondevice.ai.retrieval.sqldelight", ("SqlDelightVectorStore",)),
    "embedding-tokenizer": ("dev.ondevice.ai.tokenizer", ("BertWordPieceTokenizer",)),
    "adapter-onnx": ("dev.ondevice.ai.onnx", ("OnnxEmbeddingProvider",)),
    "adapter-onnx-ios": ("dev.ondevice.ai.onnx", ("IosOnnxEmbeddingBackend",)),
}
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


class DocumentationPage(HTMLParser):
    """Read Dokka identity/signature text without displaying or executing HTML."""

    VOID_TAGS = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr"}

    def __init__(self, raw):
        super().__init__(convert_charrefs=True)
        self.stack = []
        self.titles, self.headings, self.signatures, self.page_ids, self.page_types = [], [], [], [], []
        self.feed(raw.decode("utf-8"))
        self.close()

    def handle_starttag(self, tag, attributes):
        attrs = dict(attributes)
        flags = dict(self.stack[-1][1]) if self.stack else {}
        flags["ignore"] = flags.get("ignore", False) or tag in {"script", "style", "noscript"}
        classes = (attrs.get("class") or "").split()
        if "main-content" in classes or attrs.get("id") == "content":
            flags["main"] = True
            if attrs.get("pageids"):
                self.page_ids.append(attrs["pageids"])
            if attrs.get("data-page-type"):
                self.page_types.append(attrs["data-page-type"])
        if tag == "title":
            flags["title"] = True
        if flags.get("main") and tag == "h1":
            flags["heading"] = True
        if flags.get("main") and "symbol" in classes:
            flags["signature"] = True
        if tag not in self.VOID_TAGS:
            if len(self.stack) >= 512:
                raise AuditError("Documentation HTML nesting exceeds its bound")
            self.stack.append((tag, flags))

    def handle_endtag(self, tag):
        for index in range(len(self.stack) - 1, -1, -1):
            if self.stack[index][0] == tag:
                del self.stack[index:]
                break

    def handle_data(self, data):
        flags = self.stack[-1][1] if self.stack else {}
        if flags.get("ignore"):
            return
        for key, target in [("title", self.titles), ("heading", self.headings), ("signature", self.signatures)]:
            if flags.get(key):
                target.append(data)

    @staticmethod
    def text(parts):
        return " ".join(" ".join(parts).split())


def expected_publications():
    result = {}
    for library in LIBRARIES:
        targets = [""]
        if library != "apple-bindings" and library not in IOS_ONLY:
            targets.append("-android")
        if library not in ANDROID_ONLY:
            if library not in IOS_ONLY:
                targets.append("-jvm")
            targets.extend(("-iosarm64", "-iossimulatorarm64"))
        for target in targets:
            result[library + target] = library
    return result


def expected_packaging(artifact):
    library = expected_publications()[artifact]
    # Root/common publications have an unclassified metadata JAR in this
    # publisher layout. Native *classified* metadata JARs do not change KLIB POMs.
    return {"": "jar", "-android": "aar", "-jvm": "jar", "-iosarm64": "klib",
            "-iossimulatorarm64": "klib"}[artifact.removeprefix(library)]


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
    def __init__(self, repository, group="dev.ondevice.ai", version="0.1.0-SNAPSHOT", require_documentation=False):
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
        self.release_inputs = {}
        self.release_directories = {}
        self.release_coordinate_inventory = None
        if type(require_documentation) is not bool:
            raise AuditError("Documentation requirement must be a boolean")
        self.require_documentation = require_documentation
        self.documentation_archives = []
        self.authored_fixtures = _authored_fixture_hashes()

    @property
    def is_release(self):
        return not self.version.endswith("-SNAPSHOT")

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

    def scan(self, raw, location, textual=False, verified_spans=()):
        for kind, pattern in RECOGNIZERS.items():
            if any(not any(start <= match.start() and match.end() <= end for start, end in verified_spans)
                   for match in pattern.finditer(raw)):
                self.finding(location, kind, "review" if kind == "absolute_home_or_workspace_path" else "error", textual=textual)

    def owned_directory(self, path):
        return (path.resolve().is_relative_to(self.root)
                and not any(p.is_symlink() for p in (path, *path.parents)) and path.is_dir())

    def release_targets(self, artifact):
        primary = expected_packaging(artifact)
        targets = {("pom", ""), ("module", ""), ("jar", "sources"), ("txt", "license"), (primary, ""), ("jar", "javadoc")}
        if primary == "klib":
            targets.add(("jar", "metadata"))
        if artifact in NATIVE_BRIDGE_ARTIFACTS:
            targets.add(("klib", NATIVE_BRIDGE_CLASSIFIER))
        if expected_publications()[artifact] == artifact:
            targets.add(("json", "kotlin-tooling-metadata"))
        return {artifact + "-" + self.version + ("-" + classifier if classifier else "") + "." + extension:
                (extension, classifier) for extension, classifier in targets}, primary

    def release_coordinates(self, group_directory):
        if not self.owned_directory(group_directory):
            raise AuditError("The selected release group is not an owned directory")
        coordinates = []
        for entry in sorted(group_directory.iterdir()):
            version_directory = entry / self.version
            if entry.is_symlink():
                coordinates.append((entry.name, "artifact-symlink"))
            elif version_directory.exists() or version_directory.is_symlink():
                kind = ("version-symlink" if version_directory.is_symlink() else
                        "version-directory" if version_directory.is_dir() else "version-nondirectory")
                coordinates.append((entry.name, kind))
        return tuple(coordinates)

    def inventory_release(self):
        group_directory = self.root.joinpath(*self.group.split("."))
        if not self.owned_directory(group_directory):
            self.finding(self.label(group_directory), "invalid_release_group_directory")
            return
        # Only the chosen version of known publications is selected. Artifact-level
        # metadata and other versions do not control or enlarge a release selection.
        self.release_coordinate_inventory = self.release_coordinates(group_directory)
        for artifact, _ in self.release_coordinate_inventory:
            if artifact not in expected_publications():
                self.finding(self.label(group_directory / artifact), "unexpected_publication_coordinate")
        for artifact in sorted(expected_publications()):
            directory = group_directory / artifact / self.version
            if not directory.exists() and not directory.is_symlink():
                continue
            if not self.owned_directory(directory):
                self.finding(self.label(directory), "invalid_release_publication_directory")
                continue
            entries = sorted(directory.iterdir())
            self.release_directories[directory] = tuple(entry.name for entry in entries)
            targets, primary = self.release_targets(artifact)
            files = {}
            checksums = []
            for entry in entries:
                if entry.is_symlink() or not entry.is_file():
                    self.finding(self.label(entry), "unsafe_release_publication_entry")
                    continue
                if entry.name in targets:
                    extension, classifier = targets[entry.name]
                    if (extension, classifier) in {(row[1], row[2]) for row in files.values()}:
                        self.finding(self.label(entry), "duplicate_release_publication_target")
                        continue
                    files[entry.name] = (entry, extension, classifier)
                    continue
                payload, separator, algorithm = entry.name.rpartition(".")
                if separator and payload in targets and algorithm in HASH_ALGORITHMS:
                    checksums.append((entry, payload))
                else:
                    self.finding(self.label(entry), "unexpected_release_publication_file")
            for checksum, payload in checksums:
                if payload not in files:
                    self.finding(self.label(checksum), "orphan_release_checksum_sidecar")
            if not any(extension == primary and not classifier for _, extension, classifier in files.values()):
                self.finding(artifact, "publication_missing_expected_release_payload")
            self.selected[artifact] = {"files": files, "snapshotValues": []}

    def inventory(self):
        if self.is_release:
            self.inventory_release()
        else:
            self.inventory_snapshot()
        for artifact in sorted(set(expected_publications()) - set(self.selected)):
            self.finding(artifact, "missing_expected_publication")

    def inventory_snapshot(self):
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
                    native_target = (extension == "klib" and classifier == NATIVE_BRIDGE_CLASSIFIER
                                     and artifact in NATIVE_BRIDGE_ARTIFACTS)
                    if (not (ordinary_target or license_target or native_target)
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

    def bind_release_input(self, path, raw, maximum):
        if self.is_release:
            self.release_inputs[path] = (hashlib.sha256(raw).hexdigest(), len(raw), maximum)

    def verify_vendor_entry(self, raw, archive, entries, entry, expected, label):
        """Stream one pinned original member; exempt no container metadata or tail."""
        size, expected_digest = expected
        if (size > MAX_PINNED_VENDOR_ENTRY_BYTES or entry.file_size > MAX_PINNED_VENDOR_ENTRY_BYTES
                or self.counts["inspectedEntryBytes"] + entry.file_size > MAX_TOTAL_BYTES):
            self.finding(label, "archive_content_scan_bound_exceeded")
            return None
        if entry.file_size != size:
            self.finding(label, "native_vendor_entry_pin_mismatch")
            return None
        try:
            offset = entry.header_offset
            if offset < 0 or offset + 30 > len(raw):
                raise AuditError("Invalid pinned member header")
            header = struct.unpack_from("<4s5H3I2H", raw, offset)
            signature, _, flags, method, _, _, crc, compressed, uncompressed, name_size, extra_size = header
            start = offset + 30 + name_size + extra_size
            end = start + entry.compress_size
            boundary = min([archive.start_dir, *[other.header_offset for other in entries if other.header_offset > offset]])
            if (signature != b"PK\x03\x04" or flags != entry.flag_bits or flags & (1 | 64 | 8192)
                    or method != entry.compress_type or method not in {zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED}
                    or entry.orig_filename != entry.filename
                    or raw[offset + 30:offset + 30 + name_size] != entry.filename.encode("ascii")
                    or start > end or end > boundary or end > len(raw)
                    or sum(other.header_offset == offset for other in entries) != 1):
                raise AuditError("Unsafe pinned member encoding or data span")
            for other in entries:
                if other.header_offset < offset:
                    if other.header_offset < 0 or other.header_offset + 30 > len(raw):
                        raise AuditError("Invalid preceding member header")
                    previous = struct.unpack_from("<4s5H3I2H", raw, other.header_offset)
                    previous_end = other.header_offset + 30 + previous[-2] + previous[-1] + other.compress_size
                    if previous[0] != b"PK\x03\x04" or previous_end > offset:
                        raise AuditError("Pinned member overlaps preceding member data")
            if flags & 8:
                if crc not in {0, entry.CRC} or compressed not in {0, entry.compress_size} or uncompressed not in {0, size}:
                    raise AuditError("Invalid pinned member descriptor header")
                descriptor = end + (4 if raw[end:end + 4] == b"PK\x07\x08" else 0)
                if descriptor + 12 > boundary or struct.unpack_from("<III", raw, descriptor) != (entry.CRC, entry.compress_size, size):
                    raise AuditError("Invalid pinned member descriptor")
            elif (crc, compressed, uncompressed) != (entry.CRC, entry.compress_size, size):
                raise AuditError("Pinned member local/central sizes differ")
            if method == zipfile.ZIP_STORED and entry.compress_size != size:
                raise AuditError("Stored pinned member has trailing bytes")
            digest, checksum, read = hashlib.sha256(), 0, 0
            decoder = zlib.decompressobj(-15) if method == zipfile.ZIP_DEFLATED else None
            for position in range(start, end, VENDOR_HASH_CHUNK_BYTES):
                pending = raw[position:min(end, position + VENDOR_HASH_CHUNK_BYTES)]
                while pending:
                    data = decoder.decompress(pending, min(VENDOR_HASH_CHUNK_BYTES, size - read + 1)) if decoder else pending
                    pending = decoder.unconsumed_tail if decoder else b""
                    read += len(data)
                    self.counts["vendorEntryBytesRead"] += len(data)
                    self.counts["inspectedEntryBytes"] += len(data)
                    if read > size or self.counts["inspectedEntryBytes"] > MAX_TOTAL_BYTES:
                        raise AuditError("Pinned member exceeds its streaming bound")
                    digest.update(data)
                    checksum = zlib.crc32(data, checksum)
                    if decoder and (decoder.unused_data or decoder.eof and position + VENDOR_HASH_CHUNK_BYTES < end):
                        raise AuditError("Pinned deflate member contains unused compressed bytes")
            if (decoder and (not decoder.eof or decoder.unused_data or decoder.unconsumed_tail)
                    or read != size or checksum != entry.CRC or digest.hexdigest() != expected_digest):
                raise AuditError("Pinned member content differs")
        except (AuditError, UnicodeError, ValueError, struct.error, zlib.error):
            self.finding(label, "native_vendor_entry_pin_mismatch")
            return None
        self.counts["verifiedVendorEntries"] += 1
        self.counts["verifiedVendorEntryBytes"] += read
        return start, end

    def archive(self, raw, location, depth=0, publication=None, scan_container=False):
        verified_spans = []
        try:
            with zipfile.ZipFile(io.BytesIO(raw)) as archive:
                entries = archive.infolist()
                if len(entries) > MAX_ARCHIVE_ENTRIES or len({e.filename for e in entries}) != len(entries):
                    raise AuditError("Archive entry inventory exceeds its bound or contains duplicates")
                self.counts["zipContainers"] += 1
                self.counts["zipEntries"] += len(entries)
                source_count, license_count = 0, 0
                license_entries_before = self.counts["sdkLicenseArchiveEntriesVerified"]
                pins = ({name: value for (group, artifact, classifier, name), value in PINNED_VENDOR_ENTRIES.items()
                         if (group, artifact, classifier) == (self.group, publication[0], publication[2])}
                        if depth == 0 and publication and publication[1:] == ("klib", NATIVE_BRIDGE_CLASSIFIER)
                        and publication[0] in NATIVE_BRIDGE_ARTIFACTS else {})
                source_pins = ({name: value for (group, artifact, classifier, name), value in PINNED_SOURCE_BUILT_ENTRIES.items()
                                if (group, artifact, classifier) == (self.group, publication[0], publication[2])}
                               if depth == 0 and publication and publication[1:] == ("klib", NATIVE_BRIDGE_CLASSIFIER)
                               and publication[0] in NATIVE_BRIDGE_ARTIFACTS else {})
                reserved = {key[3] for key in PINNED_VENDOR_ENTRIES}
                source_reserved = {key[3] for key in PINNED_SOURCE_BUILT_ENTRIES}
                seen_pins = set()
                seen_source_pins = set()
                for entry in entries:
                    name = entry.filename
                    label = location + "!" + _safe_label(name)
                    parts = PurePosixPath(name)
                    if parts.is_absolute() or ".." in parts.parts or stat.S_IFMT(entry.external_attr >> 16) == stat.S_IFLNK:
                        self.finding(label, "unsafe_archive_entry_name_or_symlink")
                    if entry.is_dir():
                        continue
                    if name in pins:
                        seen_pins.add(name)
                        span = self.verify_vendor_entry(raw, archive, entries, entry, pins[name], label)
                        if span is not None:
                            verified_spans.append(span)
                        continue
                    if name in reserved:
                        self.finding(label, "native_vendor_entry_coordinate_mismatch")
                    if name in source_pins:
                        seen_source_pins.add(name)
                        size, checksum = source_pins[name]
                        if (entry.file_size > MAX_PINNED_SOURCE_BUILT_ENTRY_BYTES or size > MAX_PINNED_SOURCE_BUILT_ENTRY_BYTES
                                or self.counts["inspectedEntryBytes"] + entry.file_size > MAX_TOTAL_BYTES):
                            self.finding(label, "archive_content_scan_bound_exceeded")
                            continue
                        if entry.file_size != size or entry.orig_filename != entry.filename:
                            self.finding(label, "native_source_built_entry_pin_mismatch")
                            continue
                        with archive.open(entry) as source:
                            data = source.read(MAX_PINNED_SOURCE_BUILT_ENTRY_BYTES + 1)
                        if (len(data) > MAX_PINNED_SOURCE_BUILT_ENTRY_BYTES
                                or self.counts["inspectedEntryBytes"] + len(data) > MAX_TOTAL_BYTES):
                            self.finding(label, "archive_content_scan_bound_exceeded")
                            continue
                        self.counts["scannedEntryBytes"] += len(data)
                        self.counts["inspectedEntryBytes"] += len(data)
                        # Scan even a hash mismatch; no recognizer or compressed
                        # container span is exempted for newly compiled code.
                        self.scan(data, label)
                        if len(data) != size or hashlib.sha256(data).hexdigest() != checksum:
                            self.finding(label, "native_source_built_entry_pin_mismatch")
                        else:
                            self.counts["verifiedSourceBuiltEntries"] += 1
                            self.counts["verifiedSourceBuiltEntryBytes"] += len(data)
                        continue
                    if name in source_reserved:
                        self.finding(label, "native_source_built_entry_coordinate_mismatch")
                    sensitive_name = bool(SENSITIVE_NAMES.search(name))
                    if entry.file_size > MAX_ENTRY_BYTES or self.counts["inspectedEntryBytes"] + entry.file_size > MAX_TOTAL_BYTES:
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
                    self.counts["inspectedEntryBytes"] += len(data)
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
                if set(pins) != seen_pins:
                    self.finding(location, "native_vendor_entry_missing")
                if set(source_pins) != seen_source_pins:
                    self.finding(location, "native_source_built_entry_missing")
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
        finally:
            if scan_container:
                self.scan(raw, location, verified_spans=verified_spans)

    def pom(self, raw, artifact, location):
        root = _xml(raw)
        fields = {name: root.findtext("m:" + name, namespaces=NS) for name in ("groupId", "artifactId", "version", "packaging")}
        if (fields["groupId"], fields["artifactId"], fields["version"]) != (self.group, artifact, self.version):
            self.finding(location, "pom_coordinate_mismatch")
        packaging = fields["packaging"].strip() if fields["packaging"] is not None else "jar"
        if packaging != expected_packaging(artifact) or len(root.findall("m:packaging", NS)) > 1:
            self.finding(location, "pom_packaging_mismatch")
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
        self.poms.append({"artifact": artifact, "packaging": packaging,
                          "sourceLicenseNames": [_safe_label(value) for value in licenses], "projectUrlPresent": root.find("m:url", NS) is not None,
                          "scmPresent": root.find("m:scm", NS) is not None, "developersPresent": root.find("m:developers", NS) is not None,
                          "dependencies": [{key: _safe_label(value) if value is not None else None for key, value in row.items()} for row in dependencies]})

    def documentation(self, raw, artifact, location):
        library = expected_publications()[artifact]
        namespace, anchors = DOCUMENTATION_MODULES[library]
        before = len(self.findings)
        index_verified, declarations, matched_anchors = False, 0, 0
        try:
            with zipfile.ZipFile(io.BytesIO(raw)) as archive:
                entries = archive.infolist()
                if len(entries) > MAX_ARCHIVE_ENTRIES or len({entry.filename for entry in entries}) != len(entries):
                    raise AuditError("Documentation entry inventory exceeds its bound or contains duplicates")
                html = []
                html_bytes = 0
                for entry in entries:
                    name = entry.filename[:-1] if entry.is_dir() else entry.filename
                    mode = stat.S_IFMT(entry.external_attr >> 16)
                    if (entry.filename != entry.orig_filename or not re.fullmatch(r"[A-Za-z0-9_./-]+", name)
                            or PurePosixPath(name).is_absolute() or any(part in {"", ".", ".."} for part in name.split("/"))
                            or mode not in {0, stat.S_IFREG, stat.S_IFDIR} or entry.flag_bits & 1):
                        raise AuditError("Unsafe documentation archive entry")
                    if entry.is_dir() or not name.endswith(".html"):
                        continue
                    html_bytes += entry.file_size
                    if entry.file_size > MAX_DOCUMENTATION_PAGE_BYTES or html_bytes > MAX_DOCUMENTATION_HTML_BYTES:
                        raise AuditError("Documentation HTML exceeds its bound")
                    html.append(entry)
                if not html:
                    self.finding(location, "documentation_archive_contains_no_html")
                prefix = library + "/" + namespace + "/"
                for entry in html:
                    if entry.filename != "index.html" and not entry.filename.startswith(prefix):
                        continue
                    with archive.open(entry) as source:
                        data = source.read(MAX_DOCUMENTATION_PAGE_BYTES + 1)
                    if len(data) != entry.file_size or len(data) > MAX_DOCUMENTATION_PAGE_BYTES:
                        raise AuditError("Documentation page changed beyond its bound")
                    page = DocumentationPage(data)
                    title, heading, signature = (page.text(parts) for parts in [page.titles, page.headings, page.signatures])
                    if entry.filename == "index.html":
                        index_verified = title == library and heading.replace(" ", "") == library and any(
                            identity.startswith(library + "::") for identity in page.page_ids)
                        if not index_verified:
                            self.finding(location, "documentation_module_identity_mismatch")
                    elif ("classlike" in page.page_types
                          and any(identity.startswith(library + "::" + namespace + "/") for identity in page.page_ids)
                          and re.search(r"\b(?:class|interface|object|enum)\b", signature)):
                        declarations += 1
                        if (title in anchors and heading.replace(" ", "") == title and re.search(r"\b" + re.escape(title) + r"\b", signature)
                                and any(identity.startswith(library + "::" + namespace + "/" + title + "/")
                                        for identity in page.page_ids)):
                            matched_anchors += 1
                if not any(entry.filename == "index.html" for entry in html):
                    self.finding(location, "documentation_archive_missing_root_index")
                if not matched_anchors:
                    self.finding(location, "documentation_archive_missing_public_module_declaration")
        except (AuditError, OSError, RuntimeError, UnicodeError, ValueError, zipfile.BadZipFile, NotImplementedError):
            self.finding(location, "invalid_or_unbounded_documentation_archive")
        self.documentation_archives.append({"artifact": artifact, "module": library, "namespace": namespace,
                                            "indexVerified": index_verified, "declarationHtmlPages": declarations,
                                            "publicAnchorPages": matched_anchors,
                                            "identityVerified": len(self.findings) == before and index_verified and matched_anchors > 0})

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
                    self.bind_release_input(path, raw, MAX_LICENSE_BYTES if extension == "txt" and classifier == "license" else MAX_ARTIFACT_BYTES)
                    self.counts["selectedFiles"] += 1
                    self.counts[extension + "Files"] += 1
                    self.digests[location] = {algorithm: hashlib.new(algorithm, raw).hexdigest() for algorithm in HASH_ALGORITHMS}
                    if extension not in {"jar", "aar", "klib"}:
                        self.scan(raw, location, True)
                    for algorithm, digest in self.digests[location].items():
                        sidecar = Path(str(path) + "." + algorithm)
                        checksum = self.read(sidecar, 512) if sidecar.is_file() else None
                        if checksum is not None:
                            self.bind_release_input(sidecar, checksum, 512)
                        if checksum is None or checksum.decode().strip() != digest:
                            self.finding(location, "missing_or_mismatched_checksum_sidecar")
                        self.counts["sidecarChecks"] += 1
                    if extension == "txt" and classifier == "license":
                        if hashlib.sha256(raw).hexdigest() != SDK_LICENSE_SHA256:
                            self.finding(location, "sdk_license_sidecar_digest_mismatch")
                        else:
                            self.counts["sdkLicenseSidecarsVerified"] += 1
                    elif extension in {"jar", "aar", "klib"}:
                        self.counts["topLevelArchives"] += 1
                        source_count = self.archive(raw, location, publication=(artifact, extension, classifier), scan_container=True)
                        if classifier == "sources":
                            # Only the common/root source publication may be
                            # empty for modules implemented on one platform.
                            intentional_empty = artifact in ANDROID_ONLY or artifact in IOS_ONLY
                            self.sources.append({"artifact": artifact, "sourceEntries": source_count, "intentionalEmptyCommonSources": intentional_empty and source_count == 0})
                            if source_count == 0 and not intentional_empty:
                                self.finding(location, "source_jar_contains_no_source_files")
                        if classifier == "javadoc":
                            if self.require_documentation:
                                self.documentation(raw, artifact, location)
                            else:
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
            if self.require_documentation and ("jar", "javadoc") not in required:
                self.finding(artifact, "publication_missing_required_documentation")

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
        release_binding = {}
        if self.is_release:
            for directory, expected_names in self.release_directories.items():
                try:
                    unchanged = self.owned_directory(directory) and tuple(sorted(entry.name for entry in directory.iterdir())) == expected_names
                except OSError:
                    unchanged = False
                if not unchanged:
                    self.finding(self.label(directory), "release_directory_changed_during_audit")
            for path, (expected_digest, expected_size, maximum) in self.release_inputs.items():
                try:
                    raw = self.read(path, maximum)
                    unchanged = len(raw) == expected_size and hashlib.sha256(raw).hexdigest() == expected_digest
                except (AuditError, OSError):
                    unchanged = False
                if not unchanged:
                    self.finding(self.label(path), "release_input_changed_during_audit")
            if self.release_coordinate_inventory is not None:
                group_directory = self.root.joinpath(*self.group.split("."))
                try:
                    unchanged = self.release_coordinates(group_directory) == self.release_coordinate_inventory
                except (AuditError, OSError):
                    unchanged = False
                if not unchanged:
                    self.finding(self.label(group_directory), "release_coordinate_inventory_changed_during_audit")
            manifest = "\n".join(path + " " + digest for path, digest in
                                 sorted((self.label(path), values[0]) for path, values in self.release_inputs.items()))
            release_binding = {"selectionMode": "exact-release", "selectionManifestFileCount": len(self.release_inputs),
                               "selectionManifestBytes": sum(values[1] for values in self.release_inputs.values())}
        documentation_binding = {}
        if self.require_documentation:
            documentation_binding = {"documentationValidation": {
                "required": True, "requiredPublicationCount": len(self.selected),
                "archivesInspected": len(self.documentation_archives),
                "identityVerifiedArchiveCount": sum(row["identityVerified"] for row in self.documentation_archives),
                "declarationHtmlPages": sum(row["declarationHtmlPages"] for row in self.documentation_archives),
                "publicAnchorPages": sum(row["publicAnchorPages"] for row in self.documentation_archives),
                "publications": self.documentation_archives,
                "scope": "Bounded Dokka HTML index and known public declaration identity checks; anchors require review when public APIs are renamed.",
                "limitations": "Does not establish complete API documentation, rendering/link quality, legal clearance or publication readiness."}}
        return {
            "schemaVersion": 1, "status": "needs_review" if self.findings else "passed",
            "group": self.group, "version": self.version, "libraryCount": len(LIBRARIES),
            "selectedPublicationCount": len(self.selected), "counts": dict(self.counts),
            "selectionManifestSha256": hashlib.sha256(manifest.encode()).hexdigest(),
            **release_binding,
            **documentation_binding,
            "selectedPublications": {name: {"library": expected_publications()[name], "snapshotValues": [_safe_label(value) for value in row["snapshotValues"]]}
                                     for name, row in sorted(self.selected.items())},
            "configuredInventory": configured, "sourceJars": self.sources, "poms": self.poms,
            "topLevelArchivesWithLicenseNotice": self.top_archives_with_license,
            "findingCounts": dict(Counter(row["classification"] for row in self.findings)), "findings": self.findings,
            "limitations": ["Bounded recognizers do not establish complete credential or private-content absence.",
                            "Only exact pinned original vendor members are byte-verified instead of recognizer-scanned; this is not legal/security/source clearance.",
                            "Source-built native pins allow only a reviewed member size; their bytes remain recognizer-scanned and count against the shared total bound.",
                            "No dependency resolution, vulnerability database, SBOM or legal clearance is performed.",
                            ("Only exact files and checksum sidecars in known publication directories for this release are selected; other versions are excluded."
                             if self.is_release else "Only metadata-selected files for this version are inspected; older snapshot files are excluded.")]}


def audit(repository, inventory_log=None, group="dev.ondevice.ai", version="0.1.0-SNAPSHOT", require_documentation=False):
    return Auditor(repository, group, version, require_documentation).result(inventory_log)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", type=Path, default=Path("build/maven-staging"))
    parser.add_argument("--inventory-log", type=Path)
    parser.add_argument("--group", default="dev.ondevice.ai")
    parser.add_argument("--version", default="0.1.0-SNAPSHOT")
    parser.add_argument("--require-documentation", action="store_true",
                        help="Require bounded, module-matching Dokka HTML documentation in every selected publication")
    args = parser.parse_args(argv)
    try:
        result = audit(args.repository, args.inventory_log, args.group, args.version, args.require_documentation)
    except (AuditError, OSError, ValueError, KeyError, TypeError, AttributeError, RecursionError):
        print(json.dumps({"schemaVersion": 1, "status": "failed", "classification": "invalid_or_unreadable_staging_input"}))
        return 2
    print(json.dumps(result, indent=2))
    return 0 if result["status"] == "passed" else 1


if __name__ == "__main__":
    raise SystemExit(main())
