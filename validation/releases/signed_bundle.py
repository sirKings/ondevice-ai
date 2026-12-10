#!/usr/bin/env python3
"""Assemble/check a local signed Central ZIP. Never signs, uploads or uses credentials."""

import argparse
import contextlib
import json
import os
import re
import shutil
import stat
import zipfile

import prepare_bundle as bundle
import signing_workspace as workspace_files
import verify_signatures as verifier


ZIP_NAME, PLAN_NAME = "central-upload.zip", "plan.json"
OUTPUT_NAMES = {ZIP_NAME, PLAN_NAME}
CONTROLS = {
    "publicationAuthorized": False, "publicationPerformed": False, "uploadPerformed": False,
    "uploadReady": False, "signingPerformed": False, "privateKeyAccessed": False,
    "networkAccess": False, "legalClearance": False, "securityClearance": False,
}
LIMITATIONS = [
    "Local signed archive verification only; no Central validation, upload or publication.",
    "Certificate validity is checked against the supplied public certificate, not online revocation data.",
    "Publication authorization, namespace access, legal and security clearance are separate decisions.",
]
VERIFICATION_FIELDS = (
    "status", "profile", "allExpectedSignaturesVerified", "primaryFingerprint", "certificateSha256",
    "requiredSignatureCount", "verifiedPayloadCount", "verifiedSignaturesSha256",
    "workspaceManifestSha256", "workspaceSnapshotSha256", "verifiedWorkspaceCheckSha256",
)
require = bundle.require


def verified_inputs(workspace, public_key, expected):
    expected = verifier.fingerprint(expected)
    workspace = bundle.output_path(workspace, new=False)
    result = verifier.verify_all_workspace(workspace, public_key, expected)
    snapshot = workspace_files.check(workspace, allow_pending_signatures=True,
                                     expected_primary_fingerprint=expected)
    require(result["status"] == "all-workspace-signatures-verified"
            and result["allExpectedSignaturesVerified"] is True and result["signatureVerified"] is True
            and result["primaryFingerprint"] == expected
            and result["requiredSignatureCount"] == result["verifiedPayloadCount"] == len(snapshot["payloads"])
            and result["verifiedWorkspaceCheckSha256"] == bundle.sha256(bundle.json_bytes(snapshot)),
            "verified_workspace_binding_mismatch")
    certificate = verifier.file_snapshot(public_key, verifier.MAX_CERT_BYTES)
    require(certificate["sha256"] == result["certificateSha256"], "public_certificate_changed")
    review = workspace_files.review_snapshot(workspace / workspace_files.EVIDENCE)
    require(review["files"] == snapshot["evidenceFiles"], "verified_evidence_binding_mismatch")
    records = [dict(row) for row in review["records"]]
    _, signatures = verifier.complete_signature_plan(snapshot)
    for payload in snapshot["payloads"]:
        row = signatures[payload["signaturePath"]]
        records.append({"path": payload["path"] + ".asc", "sizeBytes": row["sizeBytes"],
                        "sha256": row["sha256"], "role": "signature"})
    records.sort(key=lambda row: row["path"])
    names = [row["path"] for row in records]
    require(0 < len(records) <= bundle.MAX_FILES and names == sorted(set(names))
            and sum(row["sizeBytes"] for row in records) <= bundle.MAX_SELECTED_BYTES,
            "signed_bundle_input_bound_exceeded")
    for row in records:
        workspace_files.components(row["path"])
        require(row["role"] in {"payload", "checksum", "signature"}, "unexpected_signed_bundle_role")
    return workspace, snapshot, certificate, records, {key: result[key] for key in VERIFICATION_FIELDS}


def recheck_inputs(workspace, snapshot, certificate, expected):
    require(workspace_files.check(workspace, allow_pending_signatures=True,
                                 expected_primary_fingerprint=expected) == snapshot,
            "workspace_changed_during_bundle")
    verifier.recheck(certificate)


@contextlib.contextmanager
def new_output(output):
    """Create through pinned directory descriptors; remove only our exact owned directory."""
    output = bundle.output_path(output, new=True)
    build = bundle.safe_path(bundle.REPO / "build", existing=True)
    with workspace_files.Directory(build) as build_root:
        with build_root.parent(output.relative_to(build).as_posix(), create=True) as (parent, leaf):
            os.mkdir(leaf, mode=0o700, dir_fd=parent)
            owned = os.stat(leaf, dir_fd=parent, follow_symlinks=False)
            parent_fd = os.dup(parent)
        try:
            with workspace_files.Directory(output) as destination:
                yield destination
                destination.recheck()
            build_root.recheck()
        except BaseException:
            try:
                current = os.stat(leaf, dir_fd=parent_fd, follow_symlinks=False)
                if (current.st_dev, current.st_ino) == (owned.st_dev, owned.st_ino):
                    shutil.rmtree(leaf, dir_fd=parent_fd)
            except OSError:
                pass
            raise
        finally:
            os.close(parent_fd)


class BoundedWriter:
    def __init__(self, target):
        self.target = target

    def write(self, raw):
        require(self.target.tell() + len(raw) <= bundle.MAX_ZIP_BYTES, "zip_size_bound_exceeded")
        return self.target.write(raw)

    def tell(self):
        return self.target.tell()

    def seek(self, *args):
        position = self.target.seek(*args)
        require(0 <= position <= bundle.MAX_ZIP_BYTES, "zip_size_bound_exceeded")
        return position

    def flush(self):
        return self.target.flush()


def write_zip(source, records, target):
    with zipfile.ZipFile(BoundedWriter(target), "w", compression=zipfile.ZIP_DEFLATED,
                         compresslevel=9, allowZip64=False) as archive:
        for row in records:
            actual, raw = source.read_file(workspace_files.REPOSITORY + "/" + row["path"],
                                           row["sizeBytes"], collect=True)
            require(actual["sizeBytes"] == row["sizeBytes"] and actual["sha256"] == row["sha256"],
                    "workspace_file_changed_during_bundle")
            info = zipfile.ZipInfo(row["path"], date_time=(1980, 1, 1, 0, 0, 0))
            info.create_system = 3
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = (stat.S_IFREG | 0o644) << 16
            archive.writestr(info, raw, compresslevel=9)


def make_plan(snapshot, records, verification, archive):
    return {"schemaVersion": 1, "kind": "maven-central-signed-review", "status": "local-signed-bundle-prepared",
            "group": snapshot["group"], "version": snapshot["version"],
            "inputs": {"fileCount": len(records), "totalSizeBytes": sum(row["sizeBytes"] for row in records),
                       "records": records}, "signatureVerification": verification,
            "zip": {"path": ZIP_NAME, "sha256": archive["sha256"], "sizeBytes": archive["sizeBytes"],
                    "entryCount": len(records)}, "controls": dict(CONTROLS), "limitations": list(LIMITATIONS)}


def prepare(workspace, public_key, expected_primary_fingerprint, output):
    output = bundle.output_path(output, new=True)
    selected = bundle.output_path(workspace, new=False)
    require(not output.is_relative_to(selected), "output_cannot_be_inside_workspace")
    selected, snapshot, certificate, records, verification = verified_inputs(
        selected, public_key, expected_primary_fingerprint)
    with new_output(output) as destination, workspace_files.Directory(selected) as source:
        with destination.create_file(ZIP_NAME) as target:
            write_zip(source, records, target)
        archive, _ = destination.read_file(ZIP_NAME, bundle.MAX_ZIP_BYTES)
        bundle.verify_zip(output / ZIP_NAME, records, archive["sha256"])
        plan = make_plan(snapshot, records, verification, archive)
        raw = bundle.json_bytes(plan)
        require(len(raw) <= bundle.MAX_PLAN_BYTES, "signed_plan_bound_exceeded")
        with destination.create_file(PLAN_NAME) as target:
            target.write(raw)
        recheck_inputs(selected, snapshot, certificate, expected_primary_fingerprint)
        workspace_files.assert_inventory(destination.inventory(), OUTPUT_NAMES)
        after, _ = destination.read_file(ZIP_NAME, bundle.MAX_ZIP_BYTES)
        require(archive == after, "signed_bundle_changed_during_check")
        _, observed = destination.read_file(PLAN_NAME, bundle.MAX_PLAN_BYTES, collect=True)
        require(raw == observed, "signed_plan_changed_during_check")
        source.recheck()
    return plan


def check(directory, workspace, public_key, expected_primary_fingerprint):
    directory = bundle.output_path(directory, new=False)
    with workspace_files.Directory(directory) as source:
        initial = source.inventory()
        workspace_files.assert_inventory(initial, OUTPUT_NAMES)
        _, raw = source.read_file(PLAN_NAME, bundle.MAX_PLAN_BYTES, collect=True)
        plan = bundle.strict_json(raw)
        selected, snapshot, certificate, records, verification = verified_inputs(
            workspace, public_key, expected_primary_fingerprint)
        require(isinstance(plan, dict) and isinstance(plan.get("zip"), dict), "invalid_signed_plan")
        archive = plan["zip"]
        require(set(archive) == {"path", "sha256", "sizeBytes", "entryCount"}
                and type(archive["sizeBytes"]) is int and 22 <= archive["sizeBytes"] <= bundle.MAX_ZIP_BYTES
                and isinstance(archive["sha256"], str) and re.fullmatch(r"[0-9a-f]{64}", archive["sha256"]),
                "invalid_signed_plan")
        expected = make_plan(snapshot, records, verification, archive)
        require(raw == bundle.json_bytes(expected), "invalid_signed_plan")
        observed, _ = source.read_file(ZIP_NAME, bundle.MAX_ZIP_BYTES)
        require(observed["sizeBytes"] == archive["sizeBytes"] and observed["sha256"] == archive["sha256"],
                "signed_bundle_digest_mismatch")
        bundle.verify_zip(directory / ZIP_NAME, records, archive["sha256"])
        recheck_inputs(selected, snapshot, certificate, expected_primary_fingerprint)
        require(source.inventory() == initial, "signed_bundle_changed_during_check")
        source.recheck()
    return expected


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("prepare", "check"):
        command = commands.add_parser(name)
        command.add_argument("--workspace", required=True)
        command.add_argument("--public-key", required=True)
        command.add_argument("--expected-primary-fingerprint", required=True)
        command.add_argument("--output" if name == "prepare" else "--directory", required=True)
    args = parser.parse_args(argv)
    try:
        if args.command == "prepare":
            plan = prepare(args.workspace, args.public_key, args.expected_primary_fingerprint, args.output)
        else:
            plan = check(args.directory, args.workspace, args.public_key, args.expected_primary_fingerprint)
        result = {"status": "signed-bundle-prepared" if args.command == "prepare" else "signed-bundle-checked",
                  "fileCount": plan["inputs"]["fileCount"],
                  "verifiedPayloadCount": plan["signatureVerification"]["verifiedPayloadCount"],
                  "zipSha256": plan["zip"]["sha256"], "zipSizeBytes": plan["zip"]["sizeBytes"],
                  "controls": plan["controls"]}
    except Exception as error:
        result = {"status": "failed", "classification": error.classification if isinstance(error, bundle.BundleError)
                  else str(error) if isinstance(error, verifier.SignatureError) else "invalid_or_unreadable_signed_bundle"}
        print(json.dumps(result, sort_keys=True))
        return 2
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
