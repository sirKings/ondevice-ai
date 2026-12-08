#!/usr/bin/env python3
"""Freeze or check local unsigned release bytes. Does not sign, verify signatures or upload."""

import argparse
import contextlib
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import zipfile

import prepare_bundle as bundle


WorkspaceError = bundle.BundleError
require = bundle.require
CHUNK = 1024 * 1024
MAX_MANIFEST_BYTES = 12 * 1024 * 1024
MAX_SIGNATURE_BYTES = 64 * 1024
MAX_SIGNATURE_TOTAL = 16 * 1024 * 1024
MANIFEST = "workspace.json"
EVIDENCE = "evidence"
REPOSITORY = "repository"
EVIDENCE_LIMITS = {bundle.ZIP_NAME: bundle.MAX_ZIP_BYTES, bundle.PLAN_NAME: bundle.MAX_PLAN_BYTES,
                   bundle.AUDIT_NAME: bundle.MAX_AUDIT_BYTES}
CONTROLS = {**bundle.CONTROLS, "ready": False, "signingReady": False}
LIMITATIONS = [
    "Local frozen unsigned evidence and extracted bytes only; no signing, network or publication.",
    "A supplied expected public fingerprint is an identifier, not an ownership or key-validity finding.",
    "Signature files are opaque pending inputs; their presence never establishes validity or readiness.",
    "Legal, security and complete source-review clearance remain outside this tool.",
]


def fingerprint(value):
    if value is None:
        return None
    require(isinstance(value, str) and bool(re.fullmatch(r"(?:[A-Fa-f0-9]{40}|[A-Fa-f0-9]{64})", value)),
            "full_public_fingerprint_required")
    return value.upper()


def identity(info):
    return (info.st_dev, info.st_ino, info.st_mode, info.st_nlink, info.st_size, info.st_mtime_ns, info.st_ctime_ns)


def components(name):
    require(isinstance(name, str) and bool(re.fullmatch(r"[A-Za-z0-9_./-]+", name)), "unsafe_workspace_path")
    parts = name.split("/")
    require(all(part not in {"", ".", ".."} for part in parts) and len(parts) <= 64, "unsafe_workspace_path")
    return parts


def open_directory(path):
    """Open every absolute path component without following a replaced symlink."""
    path = Path(path)
    require(path.is_absolute(), "absolute_directory_required")
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    descriptor = os.open(path.anchor, flags)
    try:
        for part in path.parts[1:]:
            following = os.open(part, flags, dir_fd=descriptor)
            os.close(descriptor)
            descriptor = following
        return descriptor
    except BaseException:
        os.close(descriptor)
        raise


class Directory:
    def __init__(self, path):
        self.path = bundle.safe_path(path, existing=True)
        self.fd = open_directory(self.path)
        self.initial = os.fstat(self.fd)

    def __enter__(self):
        return self

    def __exit__(self, *_):
        os.close(self.fd)

    def recheck(self):
        descriptor = open_directory(self.path)
        try:
            current = os.fstat(descriptor)
            require((current.st_dev, current.st_ino) == (self.initial.st_dev, self.initial.st_ino),
                    "workspace_directory_replaced")
        finally:
            os.close(descriptor)

    @contextlib.contextmanager
    def parent(self, name, create=False):
        parts = components(name)
        descriptor = os.dup(self.fd)
        try:
            for part in parts[:-1]:
                if create:
                    try:
                        os.mkdir(part, mode=0o700, dir_fd=descriptor)
                    except FileExistsError:
                        pass
                following = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=descriptor)
                os.close(descriptor)
                descriptor = following
            yield descriptor, parts[-1]
        finally:
            os.close(descriptor)

    def create_file(self, name):
        with self.parent(name, create=True) as (parent, leaf):
            descriptor = os.open(leaf, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                                 0o600, dir_fd=parent)
        return os.fdopen(descriptor, "wb")

    def read_file(self, name, maximum, sink=None, collect=False):
        with self.parent(name) as (parent, leaf):
            descriptor = os.open(leaf, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent)
            with os.fdopen(descriptor, "rb") as source:
                initial = os.fstat(source.fileno())
                require(stat.S_ISREG(initial.st_mode) and initial.st_nlink == 1, "unsafe_workspace_file")
                require(initial.st_size <= maximum, "workspace_file_bound_exceeded")
                digest, count, pieces = hashlib.sha256(), 0, []
                while True:
                    raw = source.read(min(CHUNK, maximum - count + 1))
                    if not raw:
                        break
                    count += len(raw)
                    require(count <= maximum, "workspace_file_bound_exceeded")
                    digest.update(raw)
                    if sink is not None:
                        sink.write(raw)
                    if collect:
                        pieces.append(raw)
                require(count == initial.st_size and identity(os.fstat(source.fileno())) == identity(initial)
                        and identity(os.stat(leaf, dir_fd=parent, follow_symlinks=False)) == identity(initial),
                        "workspace_file_changed_during_check")
        row = {"path": name, "sizeBytes": count, "sha256": digest.hexdigest()}
        return row, b"".join(pieces) if collect else None

    def inventory(self):
        result = {}

        def visit(descriptor, prefix, depth):
            require(depth <= 64, "workspace_tree_bound_exceeded")
            initial = os.fstat(descriptor)
            with os.scandir(descriptor) as entries:
                for entry in entries:
                    name = prefix + entry.name
                    components(name)
                    require(len(result) < bundle.MAX_FILES * 4 + 100, "workspace_tree_bound_exceeded")
                    info = os.stat(entry.name, dir_fd=descriptor, follow_symlinks=False)
                    require(stat.S_ISREG(info.st_mode) or stat.S_ISDIR(info.st_mode), "unsafe_workspace_entry")
                    if stat.S_ISREG(info.st_mode):
                        require(info.st_nlink == 1, "unsafe_workspace_file")
                    result[name] = identity(info)
                    if stat.S_ISDIR(info.st_mode):
                        child = os.open(entry.name, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=descriptor)
                        try:
                            require(identity(os.fstat(child)) == identity(info), "workspace_directory_replaced")
                            visit(child, name + "/", depth + 1)
                        finally:
                            os.close(child)
            require(identity(os.fstat(descriptor)) == identity(initial), "workspace_tree_changed_during_check")

        visit(self.fd, "", 0)
        self.recheck()
        return result


def expected_directories(files):
    result = set()
    for name in files:
        parts = components(name)
        result.update("/".join(parts[:index]) for index in range(1, len(parts)))
    return result


def assert_inventory(inventory, files):
    expected = set(files) | expected_directories(files)
    require(set(inventory) == expected, "unexpected_workspace_entry")
    for name, info in inventory.items():
        require(stat.S_ISREG(info[2]) if name in files else stat.S_ISDIR(info[2]), "unsafe_workspace_entry")


def review_snapshot(directory):
    with Directory(directory) as source:
        directory_identity = identity(os.fstat(source.fd))
        initial = source.inventory()
        assert_inventory(initial, bundle.OUTPUT_NAMES)
        rows, raw = [], {}
        for name in sorted(bundle.OUTPUT_NAMES):
            row, content = source.read_file(name, EVIDENCE_LIMITS[name], collect=name != bundle.ZIP_NAME)
            rows.append(row)
            raw[name] = content
        require(source.inventory() == initial and identity(os.fstat(source.fd)) == directory_identity,
                "source_review_changed")
    plan, audit = bundle.strict_json(raw[bundle.PLAN_NAME]), bundle.strict_json(raw[bundle.AUDIT_NAME])
    records = bundle.validate_plan(plan, audit)
    require(raw[bundle.PLAN_NAME] == bundle.json_bytes(plan) and raw[bundle.AUDIT_NAME] == bundle.json_bytes(audit),
            "noncanonical_review_evidence")
    return {"files": rows, "inventory": initial, "directoryIdentity": directory_identity,
            "plan": plan, "records": records}


class BoundedZipReader:
    """Bound ZipFile's metadata reads even if the already checked archive changes."""
    def __init__(self, source, metadata_bound):
        self.source = source
        self.bound = max(CHUNK, 65558, metadata_bound)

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
        require(size <= self.bound, "zip_read_allocation_bound_exceeded")
        return self.source.read(size)


def extract_streamed(evidence, destination, plan):
    """The shared checker owns ZIP parsing rules; this pass only streams planned bytes."""
    records = plan["inputs"]["records"]
    archive_path = evidence.path / bundle.ZIP_NAME
    bundle.verify_zip(archive_path, records, plan["zip"]["sha256"])
    with evidence.parent(bundle.ZIP_NAME) as (parent, leaf):
        descriptor = os.open(leaf, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent)
        with os.fdopen(descriptor, "rb") as source:
            initial = os.fstat(source.fileno())
            require(stat.S_ISREG(initial.st_mode) and initial.st_nlink == 1
                    and initial.st_size == plan["zip"]["sizeBytes"], "unsafe_workspace_file")
            bound = sum(46 + len(row["path"].encode("ascii")) for row in records)
            with zipfile.ZipFile(BoundedZipReader(source, bound)) as archive:
                infos = archive.infolist()
                require([entry.filename for entry in infos] == [row["path"] for row in records], "invalid_zip_inventory")
                for entry, row in zip(infos, records):
                    require(entry.file_size == row["sizeBytes"] and entry.file_size <= bundle.audit.MAX_ARTIFACT_BYTES
                            and entry.flag_bits == 0 and entry.compress_type == zipfile.ZIP_DEFLATED
                            and entry.external_attr == (stat.S_IFREG | 0o644) << 16
                            and entry.compress_size <= bundle.audit.MAX_ARTIFACT_BYTES + CHUNK,
                            "unsafe_zip_entry")
                    digest, count = hashlib.sha256(), 0
                    with archive.open(entry) as decoded, destination.create_file(REPOSITORY + "/" + row["path"]) as target:
                        while True:
                            raw = decoded.read(min(CHUNK, row["sizeBytes"] - count + 1))
                            if not raw:
                                break
                            count += len(raw)
                            require(count <= row["sizeBytes"], "zip_content_bound_exceeded")
                            digest.update(raw)
                            target.write(raw)
                    require(count == row["sizeBytes"] and digest.hexdigest() == row["sha256"], "zip_payload_digest_mismatch")
            require(identity(initial) == identity(os.fstat(source.fileno()))
                    and identity(initial) == identity(os.stat(leaf, dir_fd=parent, follow_symlinks=False)),
                    "source_review_changed")


def make_manifest(snapshot, expected):
    plan = snapshot["plan"]
    payloads = [{"path": row["path"], "workspacePath": REPOSITORY + "/" + row["path"],
                 "signaturePath": REPOSITORY + "/" + row["path"] + ".asc",
                 "sizeBytes": row["sizeBytes"], "sha256": row["sha256"]}
                for row in snapshot["records"] if row["role"] == "payload"]
    return {"schemaVersion": 1, "kind": "maven-local-signing-workspace", "status": "prepared-unverified",
            "group": plan["group"], "version": plan["version"], "expectedPrimaryFingerprint": expected,
            "evidence": {"directory": EVIDENCE, "files": snapshot["files"]},
            "repository": {"directory": REPOSITORY, **plan["inputs"]}, "payloads": payloads,
            "signatures": {"requiredCount": len(payloads), "verificationPerformed": False},
            "controls": dict(CONTROLS), "limitations": list(LIMITATIONS)}


def check(directory, allow_pending_signatures=False, expected_primary_fingerprint=None):
    require(type(allow_pending_signatures) is bool, "invalid_pending_signature_mode")
    directory = bundle.output_path(directory, new=False)
    with Directory(directory) as workspace:
        directory_identity = identity(os.fstat(workspace.fd))
        initial = workspace.inventory()
        _, raw = workspace.read_file(MANIFEST, MAX_MANIFEST_BYTES, collect=True)
        manifest = bundle.strict_json(raw)
        require(isinstance(manifest, dict), "invalid_workspace_manifest")
        expected = fingerprint(manifest.get("expectedPrimaryFingerprint"))
        require(expected_primary_fingerprint is None or expected == fingerprint(expected_primary_fingerprint),
                "expected_fingerprint_mismatch")
        snapshot = review_snapshot(directory / EVIDENCE)
        require(raw == bundle.json_bytes(make_manifest(snapshot, expected)), "invalid_workspace_manifest")
        planned = {MANIFEST, *(EVIDENCE + "/" + name for name in bundle.OUTPUT_NAMES),
                   *(REPOSITORY + "/" + row["path"] for row in snapshot["records"])}
        allowed_signatures = {row["signaturePath"] for row in manifest["payloads"]}
        present = set(initial) & allowed_signatures
        require(allow_pending_signatures or not present, "pending_signatures_require_explicit_mode")
        assert_inventory(initial, planned | present)
        # Reuse the unsigned tool's complete archive, metadata and staging audit.
        bundle.check(directory / EVIDENCE)
        for row in snapshot["records"]:
            actual, _ = workspace.read_file(REPOSITORY + "/" + row["path"], row["sizeBytes"])
            require(actual["sizeBytes"] == row["sizeBytes"] and actual["sha256"] == row["sha256"],
                    "extracted_file_binding_mismatch")
        signatures, total = [], 0
        for name in sorted(present):
            row, _ = workspace.read_file(name, MAX_SIGNATURE_BYTES)
            require(row["sizeBytes"] > 0, "empty_pending_signature")
            total += row["sizeBytes"]
            require(total <= MAX_SIGNATURE_TOTAL, "pending_signature_total_bound_exceeded")
            signatures.append(row)
        require(review_snapshot(directory / EVIDENCE) == snapshot and workspace.inventory() == initial
                and identity(os.fstat(workspace.fd)) == directory_identity,
                "workspace_changed_during_check")
        workspace.recheck()
        return {"status": "valid-signatures-pending-verification" if present else "valid-pristine-signing-workspace",
                "group": manifest["group"], "version": manifest["version"], "expectedPrimaryFingerprint": expected,
                "payloads": manifest["payloads"], "unverifiedSignatures": signatures,
                "requiredSignatureCount": len(manifest["payloads"]), "presentUnverifiedSignatureCount": len(signatures),
                "missingSignatureCount": len(manifest["payloads"]) - len(signatures),
                "workspaceManifestSha256": bundle.sha256(raw), "evidenceFiles": snapshot["files"],
                # This binds local file identities for before/after verification;
                # it is intentionally not a portable release content checksum.
                "workspaceSnapshotSha256": bundle.sha256(bundle.json_bytes(
                    {"directoryIdentity": directory_identity, "entries": initial})),
                "controls": dict(CONTROLS)}


def prepare(review_directory, output, expected_primary_fingerprint=None):
    expected = fingerprint(expected_primary_fingerprint)
    source_path = bundle.output_path(review_directory, new=False)
    output = bundle.output_path(output, new=True)
    require(not output.is_relative_to(source_path), "output_cannot_be_inside_review")
    before = review_snapshot(source_path)
    bundle.check(source_path)
    require(review_snapshot(source_path) == before, "source_review_changed")
    # Hold the build root and create all parents relative to it; a concurrent
    # ancestor symlink cannot redirect any writes outside the ignored build tree.
    build = bundle.safe_path(bundle.REPO / "build", existing=True)
    relative = output.relative_to(build).as_posix()
    with Directory(build) as build_root:
        with build_root.parent(relative, create=True) as (parent, leaf):
            os.mkdir(leaf, mode=0o700, dir_fd=parent)
            owned = os.stat(leaf, dir_fd=parent, follow_symlinks=False)
            owned_parent = os.dup(parent)
        try:
            with Directory(output) as workspace, Directory(source_path) as source:
                require(source.inventory() == before["inventory"], "source_review_changed")
                for row in before["files"]:
                    with workspace.create_file(EVIDENCE + "/" + row["path"]) as target:
                        copied, _ = source.read_file(row["path"], EVIDENCE_LIMITS[row["path"]], sink=target)
                    require(copied == row, "source_review_changed")
                with Directory(output / EVIDENCE) as evidence:
                    bundle.check(evidence.path)
                    extract_streamed(evidence, workspace, before["plan"])
                manifest = make_manifest(before, expected)
                with workspace.create_file(MANIFEST) as target:
                    target.write(bundle.json_bytes(manifest))
                require(source.inventory() == before["inventory"] and review_snapshot(source_path) == before,
                        "source_review_changed")
                workspace.recheck()
            result = check(output)
            require(review_snapshot(source_path) == before, "source_review_changed")
            build_root.recheck()
            return result
        except BaseException:
            # Never remove a path that another process substituted for our root.
            try:
                current = os.stat(leaf, dir_fd=owned_parent, follow_symlinks=False)
                if (current.st_dev, current.st_ino) == (owned.st_dev, owned.st_ino):
                    shutil.rmtree(leaf, dir_fd=owned_parent)
            except OSError:
                pass
            raise
        finally:
            os.close(owned_parent)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    create = commands.add_parser("prepare")
    create.add_argument("--review-directory", required=True)
    create.add_argument("--output", required=True)
    create.add_argument("--expected-primary-fingerprint")
    inspect = commands.add_parser("check")
    inspect.add_argument("--directory", required=True)
    inspect.add_argument("--allow-pending-signatures", action="store_true")
    inspect.add_argument("--expected-primary-fingerprint")
    args = parser.parse_args(argv)
    try:
        if args.command == "prepare":
            result = prepare(args.review_directory, args.output, args.expected_primary_fingerprint)
        else:
            result = check(args.directory, args.allow_pending_signatures, args.expected_primary_fingerprint)
    except (bundle.BundleError, bundle.audit.AuditError, OSError, ValueError, TypeError, KeyError,
            AttributeError, RuntimeError, RecursionError, EOFError, bundle.ET.ParseError,
            zipfile.BadZipFile, bundle.struct.error, bundle.zlib.error) as error:
        print(json.dumps({"status": "failed", "classification": error.classification
                          if isinstance(error, bundle.BundleError) else "invalid_or_unreadable_workspace"}))
        return 2
    # Keep machine-local paths and the long per-payload inventory out of CLI output.
    print(json.dumps({key: result[key] for key in ("status", "requiredSignatureCount", "presentUnverifiedSignatureCount",
                                                   "missingSignatureCount", "workspaceManifestSha256", "controls")}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
