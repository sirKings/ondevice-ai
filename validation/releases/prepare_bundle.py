#!/usr/bin/env python3
"""Prepare or check a local, unsigned Maven Central review archive. Never uploads or signs."""

import argparse
import hashlib
import importlib.util
import ipaddress
import json
import math
from pathlib import Path, PurePosixPath
import re
import stat
import struct
import tempfile
import urllib.parse
import xml.etree.ElementTree as ET
import zipfile
import zlib


REPO = Path(__file__).resolve().parents[2]
_spec = importlib.util.spec_from_file_location("bundle_staging_audit", REPO / "validation/consumers/audit_staging.py")
audit = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(audit)
MAX_FILES = 10000
MAX_SELECTED_BYTES = 512 * 1024 * 1024
MAX_ZIP_BYTES = 1_000_000_000
MAX_PLAN_BYTES = 4 * 1024 * 1024
MAX_AUDIT_BYTES = 8 * 1024 * 1024
ZIP_NAME, PLAN_NAME, AUDIT_NAME = "unsigned-review.zip", "plan.json", "audit.json"
OUTPUT_NAMES = {ZIP_NAME, PLAN_NAME, AUDIT_NAME}
CONTROLS = {
    "uploadReady": False, "signed": False, "signingPerformed": False,
    "signatureVerificationPerformed": False, "signatureVerified": False,
    "publicationAuthorized": False, "publicationPerformed": False,
    "legalClearance": False, "securityClearance": False,
    "namespaceOwnershipVerifiedByThisTool": False, "ownerApprovalEstablishedByThisTool": False,
}
BLOCKERS = ["detached_signatures_missing", "signature_verification_not_performed",
            "publication_not_authorized", "legal_clearance_not_established"]
LIMITATIONS = ["Local bounded audit only; no remote validation, signing, credentials or publication.",
               "No complete private-content absence, legal clearance or upload readiness is established."]
FORBIDDEN_FIELDS = {"password", "privatekey", "apikey", "clientsecret", "accesstoken", "refreshtoken"}
PGP_PRIVATE = re.compile(rb"-----BEGIN PGP PRIVATE KEY BLOCK-----")
EXTRA_PRIVATE_NAMES = re.compile(
    r"(?i)(?:^|[!/])(?:\.env(?:\.[^/!]*)?|settings\.xml|local\.properties|credentials(?:\.[^/!]*)?|"
    r"secring(?:\.[^/!]*)?|private-keys-v1\.d)(?:$|[!/])|\.(?:gpg|kbx|pgp|pem|asc)$"
)


class BundleError(ValueError):
    def __init__(self, classification, details=None):
        super().__init__(classification)
        self.classification, self.details = classification, details or {}


def require(condition, classification):
    if not condition:
        raise BundleError(classification)


def sha256(raw):
    return hashlib.sha256(raw).hexdigest()


def json_bytes(value):
    return (json.dumps(value, sort_keys=True, indent=2, ensure_ascii=True, allow_nan=False) + "\n").encode()


def strict_json(raw):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, "duplicate_json_key")
            result[key] = value
        return result

    def finite(value):
        number = float(value)
        require(math.isfinite(number), "nonfinite_json_number")
        return number

    def constant(_):
        raise BundleError("nonfinite_json_number")

    try:
        return json.loads(raw, object_pairs_hook=unique, parse_float=finite, parse_constant=constant)
    except (UnicodeError, json.JSONDecodeError, RecursionError):
        raise BundleError("invalid_json") from None


def safe_path(value, existing=False):
    path = Path(value)
    require(".." not in path.parts, "lexical_parent_path_rejected")
    absolute = path if path.is_absolute() else Path.cwd() / path
    require(not any(parent.is_symlink() for parent in (absolute, *absolute.parents)), "symlink_path_rejected")
    return absolute.resolve(strict=existing)


def output_path(value, new):
    path = safe_path(value)
    build = safe_path(REPO / "build")
    require(path != build and path.is_relative_to(build), "output_must_be_below_build")
    require(not path.exists() if new else path.is_dir(), "output_must_be_new" if new else "missing_review_directory")
    return path


def read_regular(path, maximum):
    safe_path(path)
    require(path.is_file() and not path.is_symlink(), "unsafe_or_missing_file")
    require(path.stat().st_size <= maximum, "file_size_bound_exceeded")
    with path.open("rb") as source:
        raw = source.read(maximum + 1)
    require(len(raw) <= maximum, "file_size_bound_exceeded")
    return raw


class BundleAuditor(audit.Auditor):
    def scan(self, raw, location, textual=False, verified_spans=()):
        super().scan(raw, location, textual, verified_spans=verified_spans)
        if PGP_PRIVATE.search(raw) or EXTRA_PRIVATE_NAMES.search(location):
            self.finding(location, "private_key_or_configuration_payload")


def public_https(value):
    if not isinstance(value, str):
        return False
    try:
        parsed = urllib.parse.urlsplit(value)
        host = (parsed.hostname or "").encode("idna").decode("ascii").lower().removesuffix(".")
        port = parsed.port
    except (ValueError, UnicodeError):
        return False
    if (parsed.scheme != "https" or not host or parsed.username is not None or parsed.password is not None
            or parsed.query or parsed.fragment or "%" in host or (port is not None and not 1 <= port <= 65535)
            or host in {"localhost", "local", "internal"} or host.endswith((".localhost", ".local", ".internal"))):
        return False
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        labels = host.split(".")
        # URL clients may interpret shortened, integer, hex or octal IPv4 forms.
        # Accept only canonical IP literals; do not resolve DNS to interpret them.
        if all(re.fullmatch(r"(?:[0-9]+|0x[0-9a-f]+)", label) for label in labels):
            return False
        return (len(host) <= 253 and len(labels) >= 2
                and all(re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", label) for label in labels))
    return address.is_global and not address.is_multicast


def text_one(parent, name, required=True):
    nodes = parent.findall("m:" + name, audit.NS)
    require(len(nodes) <= 1, "ambiguous_pom_metadata")
    value = (nodes[0].text or "").strip() if nodes else ""
    require(not required or bool(value), "required_pom_metadata_missing")
    require(not any(ord(char) < 32 for char in value), "invalid_pom_metadata")
    return value


def validate_pom(raw):
    require(len(raw) <= audit.MAX_METADATA_BYTES, "pom_metadata_bound_exceeded")
    root = audit._xml(raw)
    require(root.tag == "{" + audit.NS["m"] + "}project", "invalid_pom_metadata")
    require(text_one(root, "modelVersion") == "4.0.0", "invalid_pom_metadata")
    for field in ("groupId", "artifactId", "version", "name", "description"):
        text_one(root, field)
    require(public_https(text_one(root, "url")), "invalid_pom_public_url")
    licenses = root.findall("m:licenses/m:license", audit.NS)
    require(len(root.findall("m:licenses", audit.NS)) == 1 and len(licenses) == 1, "required_pom_metadata_missing")
    text_one(licenses[0], "name")
    require(public_https(text_one(licenses[0], "url")), "invalid_pom_public_url")
    developers = root.findall("m:developers/m:developer", audit.NS)
    require(len(root.findall("m:developers", audit.NS)) == 1 and bool(developers), "required_pom_metadata_missing")
    for developer in developers:
        text_one(developer, "id")
        text_one(developer, "name")
        url = text_one(developer, "url", required=False)
        require(not url or public_https(url), "invalid_pom_public_url")
        text_one(developer, "email", required=False)
    scm = root.findall("m:scm", audit.NS)
    require(len(scm) == 1, "required_pom_metadata_missing")
    require(public_https(text_one(scm[0], "url")), "invalid_pom_public_url")
    connection = text_one(scm[0], "connection")
    require(connection.startswith("scm:git:") and public_https(connection.removeprefix("scm:git:")), "invalid_pom_scm")
    for node in root.iter():
        key = node.tag.rsplit("}", 1)[-1].replace("_", "").replace("-", "").lower()
        require(key not in FORBIDDEN_FIELDS or not (node.text or "").strip(), "credential_pom_field")


def member_role(name, group, version, inspector):
    require(isinstance(name, str) and bool(re.fullmatch(r"[A-Za-z0-9_./-]+", name)), "unsafe_member_path")
    parts = name.split("/")
    require(not PurePosixPath(name).is_absolute() and all(part not in {"", ".", ".."} for part in parts), "unsafe_member_path")
    prefix = group.split(".")
    require(parts[:len(prefix)] == prefix and len(parts) == len(prefix) + 3, "unexpected_bundle_coordinate")
    artifact, selected_version, filename = parts[-3:]
    require(artifact in audit.expected_publications() and selected_version == version, "unexpected_bundle_coordinate")
    targets, _ = inspector.release_targets(artifact)
    if filename in targets:
        return "payload"
    payload, _, algorithm = filename.rpartition(".")
    require(payload in targets and algorithm in audit.HASH_ALGORITHMS, "unexpected_bundle_file")
    return "checksum"


def snapshot_release(repository, group, version):
    require(isinstance(version, str) and not version.upper().endswith("-SNAPSHOT"), "immutable_release_required")
    root = safe_path(repository, existing=True)
    require(root.is_dir(), "missing_staging_repository")
    inspector = BundleAuditor(root, group, version, require_documentation=True)
    report = inspector.result()
    if report["status"] != "passed":
        raise BundleError("staging_audit_failed", {"findingCounts": report["findingCounts"]})
    records = []
    for path, (digest, size, _) in inspector.release_inputs.items():
        name = path.relative_to(root).as_posix()
        role = member_role(name, group, version, inspector)
        if role == "payload" and path.suffix in {".module", ".json", ".pom"}:
            metadata = inspector.read(path, audit.MAX_METADATA_BYTES)
            require(len(metadata) == size and sha256(metadata) == digest, "staging_changed_during_preparation")
            if path.suffix == ".pom":
                validate_pom(metadata)
            else:
                strict_json(metadata)
        records.append({"path": name, "sizeBytes": size, "sha256": digest, "role": role})
    records.sort(key=lambda row: row["path"])
    require(0 < len(records) <= MAX_FILES and sum(row["sizeBytes"] for row in records) <= MAX_SELECTED_BYTES,
            "selected_input_bound_exceeded")
    manifest = "\n".join(row["path"] + " " + row["sha256"] for row in records).encode()
    require(sha256(manifest) == report["selectionManifestSha256"], "audit_input_binding_mismatch")
    return inspector, report, records


def recheck_stage(inspector):
    for directory, names in inspector.release_directories.items():
        require(inspector.owned_directory(directory) and tuple(sorted(path.name for path in directory.iterdir())) == names,
                "staging_changed_during_preparation")
    group_root = inspector.root.joinpath(*inspector.group.split("."))
    require(inspector.release_coordinates(group_root) == inspector.release_coordinate_inventory, "staging_changed_during_preparation")
    for path, (digest, size, maximum) in inspector.release_inputs.items():
        raw = inspector.read(path, maximum)
        require(len(raw) == size and sha256(raw) == digest, "staging_changed_during_preparation")


def _write_zip(inspector, records, destination):
    with zipfile.ZipFile(destination, "x", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for row in records:
            raw = inspector.read(inspector.root / row["path"], audit.MAX_ARTIFACT_BYTES)
            require(len(raw) == row["sizeBytes"] and sha256(raw) == row["sha256"], "staging_changed_during_preparation")
            info = zipfile.ZipInfo(row["path"], date_time=(1980, 1, 1, 0, 0, 0))
            info.create_system = 3
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = (stat.S_IFREG | 0o644) << 16
            archive.writestr(info, raw, compresslevel=9)


def file_digest(path):
    require(path.stat().st_size <= MAX_ZIP_BYTES, "zip_size_bound_exceeded")
    digest = hashlib.sha256()
    count = 0
    with path.open("rb") as source:
        for raw in iter(lambda: source.read(1024 * 1024), b""):
            count += len(raw)
            require(count <= MAX_ZIP_BYTES, "zip_size_bound_exceeded")
            digest.update(raw)
    return digest.hexdigest()


def archive_identity(path):
    safe_path(path)
    info = path.lstat()
    require(stat.S_ISREG(info.st_mode), "unsafe_or_missing_file")
    return (info.st_dev, info.st_ino, info.st_mode, info.st_size, info.st_mtime_ns, info.st_ctime_ns)


class ZipMetadataReader:
    """Keep constructor metadata reads bounded even if an open ZIP changes."""
    def __init__(self, source, directory_bytes):
        self.source = source
        self.maximum = max(65558, directory_bytes)

    def seek(self, *args):
        return self.source.seek(*args)

    def tell(self):
        return self.source.tell()

    def seekable(self):
        return True

    def read(self, size=-1):
        if size < 0:
            position = self.source.tell()
            size = self.source.seek(0, 2) - position
            self.source.seek(position)
        require(size <= self.maximum, "zip_metadata_read_bound_exceeded")
        return self.source.read(size)


def verify_zip(path, records, expected_hash, destination=None):
    safe_path(path)
    require(path.is_file() and not path.is_symlink(), "unsafe_or_missing_file")
    require(file_digest(path) == expected_hash, "bundle_digest_mismatch")
    names = [row["path"] for row in records]
    require(0 < len(names) <= MAX_FILES, "invalid_zip_inventory")
    expected_directory_bytes = sum(46 + len(name.encode("ascii")) for name in names)
    with path.open("rb") as source:
        archive_size = source.seek(0, 2)
        require(22 <= archive_size <= MAX_ZIP_BYTES, "zip_size_bound_exceeded")
        source.seek(-22, 2)
        end = struct.unpack("<4s4H2LH", source.read(22))
        require(end[0] == b"PK\x05\x06" and end[1:3] == (0, 0) and end[3] == end[4] == len(names)
                and end[5] == expected_directory_bytes and 0 < end[6] < archive_size - 22
                and end[5] + end[6] == archive_size - 22 and end[7] == 0, "invalid_zip_layout")
        source.seek(0)
        with zipfile.ZipFile(ZipMetadataReader(source, expected_directory_bytes)) as archive:
            infos = archive.infolist()
            require([entry.filename for entry in infos] == names and not archive.comment, "invalid_zip_inventory")
            total, cursor = 0, 0
            for entry, row in zip(infos, records):
                require(entry.filename == entry.orig_filename and not entry.is_dir() and entry.flag_bits == 0
                        and entry.create_system == 3 and entry.external_attr == (stat.S_IFREG | 0o644) << 16
                        and entry.create_version == entry.extract_version == 20 and entry.volume == entry.internal_attr == 0
                        and entry.date_time == (1980, 1, 1, 0, 0, 0) and not entry.extra and not entry.comment
                        and entry.compress_type == zipfile.ZIP_DEFLATED, "unsafe_zip_entry")
                total += entry.file_size
                require(entry.file_size == row["sizeBytes"] and entry.file_size <= audit.MAX_ARTIFACT_BYTES
                        and entry.compress_size <= audit.MAX_ARTIFACT_BYTES + 1024 * 1024
                        and total <= MAX_SELECTED_BYTES, "zip_content_bound_exceeded")
                require(entry.header_offset == cursor, "invalid_zip_layout")
                source.seek(cursor)
                local = struct.unpack("<4s5H3I2H", source.read(30))
                require(local[0] == b"PK\x03\x04" and local[1] == 20 and local[2] == 0 and local[3] == zipfile.ZIP_DEFLATED
                        and local[4:6] == (0, 33)
                        and local[6:9] == (entry.CRC, entry.compress_size, entry.file_size)
                        and local[9] == len(entry.filename.encode("ascii")) and local[10] == 0
                        and source.read(local[9]) == entry.filename.encode("ascii"), "invalid_zip_layout")
                compressed = source.read(entry.compress_size)
                decoder = zlib.decompressobj(-15)
                decoded = decoder.decompress(compressed, row["sizeBytes"] + 1)
                require(decoder.eof and not decoder.unused_data and not decoder.unconsumed_tail
                        and len(decoded) == row["sizeBytes"], "invalid_zip_compressed_stream")
                cursor += 30 + local[9] + entry.compress_size
                raw = decoded
                require((zlib.crc32(raw) & 0xffffffff) == entry.CRC and len(raw) == row["sizeBytes"]
                        and sha256(raw) == row["sha256"], "zip_payload_digest_mismatch")
                if destination is not None:
                    target = destination / row["path"]
                    target.parent.mkdir(parents=True, exist_ok=True)
                    with target.open("xb") as output:
                        output.write(raw)
            require(cursor == end[6], "invalid_zip_layout")
    require(file_digest(path) == expected_hash, "review_files_changed_during_check")


def prepare(repository, group, version, output):
    output = output_path(output, new=True)
    inspector, report, records = snapshot_release(repository, group, version)
    require(not output.is_relative_to(inspector.root), "output_cannot_be_inside_staging")
    output.mkdir(parents=True, mode=0o700)
    owned = [output / (ZIP_NAME + ".partial"), output / AUDIT_NAME, output / PLAN_NAME, output / ZIP_NAME]
    try:
        _write_zip(inspector, records, owned[0])
        archive_hash = file_digest(owned[0])
        verify_zip(owned[0], records, archive_hash)
        missing = [{"path": row["path"] + ".asc", "payloadSha256": row["sha256"]}
                   for row in records if row["role"] == "payload"]
        audit_raw = json_bytes(report)
        plan = {"schemaVersion": 1, "kind": "maven-central-unsigned-review", "status": "prepared-for-local-review",
                "group": group, "version": version, "controls": dict(CONTROLS),
                "inputs": {"fileCount": len(records), "totalSizeBytes": sum(row["sizeBytes"] for row in records),
                           "selectionManifestSha256": report["selectionManifestSha256"], "records": records},
                "audit": {"path": AUDIT_NAME, "sha256": sha256(audit_raw), "documentationRequired": True},
                "metadataValidation": {"requiredFieldsChecked": True, "publicationCount": report["selectedPublicationCount"]},
                "signatures": {"presentCount": 0, "missingCount": len(missing), "missing": missing},
                "zip": {"path": ZIP_NAME, "sha256": archive_hash, "sizeBytes": owned[0].stat().st_size,
                        "entryCount": len(records), "uncompressedBytes": sum(row["sizeBytes"] for row in records)},
                "blockers": list(BLOCKERS), "limitations": list(LIMITATIONS)}
        recheck_stage(inspector)
        with owned[1].open("xb") as target:
            target.write(audit_raw)
        with owned[2].open("xb") as target:
            target.write(json_bytes(plan))
        owned[0].rename(owned[3])
        return plan
    except BaseException:
        for path in owned:
            if path.exists() or path.is_symlink():
                path.unlink()
        if output.exists() and not any(output.iterdir()):
            output.rmdir()
        raise


def validate_plan(plan, report):
    require(isinstance(plan, dict) and set(plan) == {"schemaVersion", "kind", "status", "group", "version", "controls", "inputs",
                                                  "audit", "metadataValidation", "signatures", "zip", "blockers", "limitations"}, "invalid_review_plan")
    require(type(plan["schemaVersion"]) is int and plan["schemaVersion"] == 1
            and plan["kind"] == "maven-central-unsigned-review" and plan["status"] == "prepared-for-local-review", "invalid_review_plan")
    require(isinstance(plan["controls"], dict) and set(plan["controls"]) == set(CONTROLS)
            and all(type(value) is bool and value is False for value in plan["controls"].values()), "upload_ready_or_signed_claim_rejected")
    require(isinstance(plan["group"], str) and isinstance(plan["version"], str)
            and not plan["version"].upper().endswith("-SNAPSHOT"), "immutable_release_required")
    inspector = audit.Auditor(Path.cwd(), plan["group"], plan["version"])
    inputs, archive, audit_binding = plan["inputs"], plan["zip"], plan["audit"]
    require(isinstance(inputs, dict) and set(inputs) == {"fileCount", "totalSizeBytes", "selectionManifestSha256", "records"}, "invalid_review_plan")
    records = inputs["records"]
    require(isinstance(records, list) and 0 < len(records) <= MAX_FILES, "invalid_review_plan")
    for row in records:
        require(isinstance(row, dict) and set(row) == {"path", "sizeBytes", "sha256", "role"}, "invalid_review_plan")
        require(type(row["sizeBytes"]) is int and 0 <= row["sizeBytes"] <= audit.MAX_ARTIFACT_BYTES
                and isinstance(row["sha256"], str) and bool(re.fullmatch(r"[0-9a-f]{64}", row["sha256"])), "invalid_review_plan")
        require(row["role"] == member_role(row["path"], plan["group"], plan["version"], inspector), "invalid_review_plan")
    names = [row["path"] for row in records]
    total = sum(row["sizeBytes"] for row in records)
    manifest_hash = sha256("\n".join(row["path"] + " " + row["sha256"] for row in records).encode())
    require(names == sorted(set(names)) and type(inputs["fileCount"]) is int and inputs["fileCount"] == len(records)
            and type(inputs["totalSizeBytes"]) is int and inputs["totalSizeBytes"] == total <= MAX_SELECTED_BYTES
            and inputs["selectionManifestSha256"] == manifest_hash, "invalid_input_manifest")
    require(isinstance(archive, dict) and set(archive) == {"path", "sha256", "sizeBytes", "entryCount", "uncompressedBytes"}
            and archive["path"] == ZIP_NAME and type(archive["sizeBytes"]) is int and 22 <= archive["sizeBytes"] <= MAX_ZIP_BYTES
            and type(archive["entryCount"]) is int and archive["entryCount"] == len(records)
            and type(archive["uncompressedBytes"]) is int and archive["uncompressedBytes"] == total
            and isinstance(archive["sha256"], str) and bool(re.fullmatch(r"[0-9a-f]{64}", archive["sha256"])), "invalid_review_plan")
    require(isinstance(audit_binding, dict) and set(audit_binding) == {"path", "sha256", "documentationRequired"}
            and audit_binding["path"] == AUDIT_NAME and audit_binding["documentationRequired"] is True, "invalid_review_plan")
    require(isinstance(report, dict) and report.get("status") == "passed" and report.get("group") == plan["group"]
            and report.get("version") == plan["version"] and report.get("selectionManifestSha256") == manifest_hash
            and report.get("documentationValidation", {}).get("required") is True, "invalid_audit_binding")
    missing = [{"path": row["path"] + ".asc", "payloadSha256": row["sha256"]} for row in records if row["role"] == "payload"]
    require(isinstance(plan["signatures"], dict) and type(plan["signatures"].get("presentCount")) is int
            and type(plan["signatures"].get("missingCount")) is int
            and plan["signatures"] == {"presentCount": 0, "missingCount": len(missing), "missing": missing}, "invalid_signature_plan")
    require(isinstance(plan["metadataValidation"], dict) and plan["metadataValidation"].get("requiredFieldsChecked") is True
            and type(plan["metadataValidation"].get("publicationCount")) is int
            and plan["metadataValidation"] == {"requiredFieldsChecked": True, "publicationCount": report["selectedPublicationCount"]}, "invalid_metadata_plan")
    require(plan["blockers"] == BLOCKERS and plan["limitations"] == LIMITATIONS, "invalid_review_plan")
    return records


def check(directory):
    directory = output_path(directory, new=False)
    require({path.name for path in directory.iterdir()} == OUTPUT_NAMES, "unexpected_review_directory_file")
    plan_raw = read_regular(directory / PLAN_NAME, MAX_PLAN_BYTES)
    audit_raw = read_regular(directory / AUDIT_NAME, MAX_AUDIT_BYTES)
    plan, report = strict_json(plan_raw), strict_json(audit_raw)
    records = validate_plan(plan, report)
    require(plan_raw == json_bytes(plan) and audit_raw == json_bytes(report)
            and sha256(audit_raw) == plan["audit"]["sha256"], "invalid_audit_binding")
    archive = directory / ZIP_NAME
    initial_archive = archive_identity(archive)
    require(initial_archive[3] == plan["zip"]["sizeBytes"], "bundle_digest_mismatch")
    with tempfile.TemporaryDirectory(prefix="ondevice-ai-unsigned-bundle-") as temporary:
        staged = Path(temporary).resolve()
        verify_zip(archive, records, plan["zip"]["sha256"], destination=staged)
        _, checked_report, checked_records = snapshot_release(staged, plan["group"], plan["version"])
        require(json_bytes(checked_report) == audit_raw and checked_records == records, "review_audit_revalidation_failed")
    require(read_regular(directory / PLAN_NAME, MAX_PLAN_BYTES) == plan_raw
            and read_regular(directory / AUDIT_NAME, MAX_AUDIT_BYTES) == audit_raw
            and {path.name for path in directory.iterdir()} == OUTPUT_NAMES, "review_files_changed_during_check")
    final_archive = archive_identity(archive)
    require(final_archive == initial_archive and final_archive[3] == plan["zip"]["sizeBytes"]
            and file_digest(archive) == plan["zip"]["sha256"], "review_files_changed_during_check")
    return {"status": "valid-unsigned-review", "uploadReady": False, "fileCount": len(records),
            "missingSignatureCount": plan["signatures"]["missingCount"], "zipSha256": plan["zip"]["sha256"]}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    prepare_parser = commands.add_parser("prepare", help="Prepare an unsigned review ZIP; does not sign or upload")
    for argument in ("repository", "group", "version", "output"):
        prepare_parser.add_argument("--" + argument, required=True)
    check_parser = commands.add_parser("check", help="Revalidate the exact local unsigned-review plan and archive")
    check_parser.add_argument("--directory", required=True)
    args = parser.parse_args(argv)
    try:
        if args.command == "prepare":
            plan = prepare(args.repository, args.group, args.version, args.output)
            result = {"status": "prepared-for-local-review", "uploadReady": False, "fileCount": plan["inputs"]["fileCount"],
                      "missingSignatureCount": plan["signatures"]["missingCount"], "zipSha256": plan["zip"]["sha256"]}
        else:
            result = check(args.directory)
    except (BundleError, audit.AuditError, OSError, ValueError, TypeError, KeyError, AttributeError, RecursionError,
            ET.ParseError, zipfile.BadZipFile, RuntimeError, struct.error, zlib.error) as error:
        result = {"status": "failed", "classification": error.classification if isinstance(error, BundleError) else "invalid_or_unreadable_input"}
        if isinstance(error, BundleError) and error.details:
            result.update(error.details)
        print(json.dumps(result, allow_nan=False))
        return 2
    print(json.dumps(result, allow_nan=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
