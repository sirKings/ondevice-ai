#!/usr/bin/env python3
"""Offline public-certificate inspection and frozen-payload signature verification."""

import argparse
import base64
import binascii
import datetime
import hashlib
import os
from pathlib import Path
import re
import selectors
import shutil
import signal
import stat
import subprocess
import tempfile
import time

import prepare_bundle as bundle
import signing_workspace as workspace_files


MAX_CERT_BYTES = 256 * 1024
MAX_SIGNATURE_BYTES = 64 * 1024
MAX_PACKET_BYTES = 128 * 1024
MAX_PACKETS = 256
MAX_MACHINE_BYTES = 1024 * 1024
PROCESS_SECONDS = 10
MAX_BATCH_SECONDS = 600
HASH_ALGORITHMS = {8: "SHA256", 9: "SHA384", 10: "SHA512"}
BAD_VALIDITY = {"r", "e", "i", "d", "n"}
BAD_STATUS = {"BADSIG", "ERRSIG", "EXPSIG", "EXPKEYSIG", "REVKEYSIG", "KEYREVOKED", "NO_PUBKEY",
              "NODATA", "FAILURE", "ERROR", "UNEXPECTED", "BADARMOR", "IMPORT_PROBLEM"}
VERIFY_STATUS = {"NEWSIG", "KEY_CONSIDERED", "SIG_ID", "GOODSIG", "VALIDSIG", "TRUST_UNDEFINED",
                 "TRUST_MARGINAL", "TRUST_FULLY", "TRUST_ULTIMATE", "KEYEXPIRED"}
ISOLATION_OPTIONS = ["--batch", "--no-tty", "--no-autostart", "--disable-dirmngr", "--no-auto-key-retrieve",
                     "--no-auto-key-import", "--auto-key-locate", "clear", "--trust-model", "always"]
REQUIRED_OPTIONS = {"--batch", "--no-tty", "--no-autostart", "--disable-dirmngr", "--no-auto-key-retrieve",
                    "--no-auto-key-import", "--auto-key-locate", "--status-fd", "--with-colons", "--fixed-list-mode",
                    "--with-fingerprint", "--with-subkey-fingerprint", "--no-sig-cache", "--check-signatures"}
REQUIRED_OPTIONS |= {"--dearmor", "--no-default-keyring", "--keyring"}


class SignatureError(ValueError):
    pass


def require(condition, classification):
    if not condition:
        raise SignatureError(classification)


def fingerprint(value):
    require(isinstance(value, str) and bool(re.fullmatch(r"[0-9a-fA-F]{40}", value)), "full_primary_fingerprint_required")
    return value.upper()


def file_snapshot(value, maximum):
    path = bundle.safe_path(value, existing=True)
    require(not any(part.lower() in {".gnupg", "private-keys-v1.d"} for part in path.parts), "user_keyring_path_rejected")
    with workspace_files.Directory(path.parent) as directory:
        initial = os.stat(path.name, dir_fd=directory.fd, follow_symlinks=False)
        require(stat.S_ISREG(initial.st_mode) and initial.st_nlink == 1 and 0 < initial.st_size <= maximum,
                "invalid_or_oversized_input")
        row, raw = directory.read_file(path.name, maximum, collect=True)
        require(workspace_files.identity(os.stat(path.name, dir_fd=directory.fd, follow_symlinks=False))
                == workspace_files.identity(initial), "input_changed_during_verification")
        directory.recheck()
    identity = workspace_files.identity(initial)
    require(row["sha256"] == hashlib.sha256(raw).hexdigest(), "input_changed_during_verification")
    return {"path": path, "raw": raw, "sha256": hashlib.sha256(raw).hexdigest(), "identity": identity}


def recheck(snapshot):
    current = file_snapshot(snapshot["path"], max(len(snapshot["raw"]), 1))
    require(current["identity"] == snapshot["identity"] and current["sha256"] == snapshot["sha256"], "input_changed_during_verification")


def armor_packets(raw, label):
    require(b"PRIVATE KEY" not in raw and b"SECRET KEY" not in raw, "private_certificate_rejected")
    try:
        lines = raw.decode("ascii").strip().splitlines()
    except UnicodeError:
        raise SignatureError("ascii_armor_required") from None
    require(len(lines) >= 4 and all(len(line) <= 4096 for line in lines)
            and lines[0] == "-----BEGIN " + label + "-----" and lines[-1] == "-----END " + label + "-----", "invalid_armor")
    index = 1
    while index < len(lines) and lines[index]:
        require(index <= 8 and lines[index].startswith(("Version: ", "Comment: ")), "unsupported_armor_header")
        index += 1
    require(index < len(lines) - 2, "invalid_armor")
    body = lines[index + 1:-1]
    if body and body[-1].startswith("="):
        try:
            require(len(body[-1]) == 5 and len(base64.b64decode(body[-1][1:], validate=True)) == 3, "invalid_armor_checksum")
        except binascii.Error:
            raise SignatureError("invalid_armor_checksum") from None
        body = body[:-1]
    require(body and all(re.fullmatch(r"[A-Za-z0-9+/=]+", line) for line in body), "invalid_armor")
    try:
        data = base64.b64decode("".join(body), validate=True)
    except binascii.Error:
        raise SignatureError("invalid_armor") from None
    require(0 < len(data) <= MAX_CERT_BYTES, "packet_bound_exceeded")
    packets, offset = [], 0
    while offset < len(data):
        require(len(packets) < MAX_PACKETS, "packet_bound_exceeded")
        first = data[offset]
        offset += 1
        require(first & 128, "invalid_packet_header")
        tag = first & 63 if first & 64 else (first >> 2) & 15
        require(tag not in {5, 7}, "private_certificate_rejected")
        if first & 64:
            require(offset < len(data), "truncated_packet")
            size = data[offset]
            offset += 1
            if 192 <= size < 224:
                require(offset < len(data), "truncated_packet")
                size = ((size - 192) << 8) + data[offset] + 192
                offset += 1
            elif size == 255:
                require(offset + 4 <= len(data), "truncated_packet")
                size = int.from_bytes(data[offset:offset + 4], "big")
                offset += 4
            else:
                require(size < 224, "partial_packet_length_rejected")
        else:
            kind = first & 3
            require(kind != 3, "indeterminate_packet_length_rejected")
            length_bytes = (1, 2, 4)[kind]
            require(offset + length_bytes <= len(data), "truncated_packet")
            size = int.from_bytes(data[offset:offset + length_bytes], "big")
            offset += length_bytes
        require(0 < size <= MAX_PACKET_BYTES and offset + size <= len(data), "truncated_or_oversized_packet")
        packets.append((tag, data[offset:offset + size]))
        offset += size
    return packets


def public_certificate(raw):
    packets = armor_packets(raw, "PGP PUBLIC KEY BLOCK")
    require(packets[0][0] == 6 and sum(tag == 6 for tag, _ in packets) == 1
            and any(tag == 13 for tag, _ in packets), "single_public_primary_required")
    require(all(tag in {2, 6, 13, 14} for tag, _ in packets), "unsupported_certificate_packet")
    for tag, body in packets:
        if tag == 6:
            require(len(body) >= 6 and body[0] == 4 and body[5] == 1, "v4_rsa_primary_required")
        if tag == 14:
            require(len(body) >= 6 and body[0] == 4, "unsupported_public_subkey")
        if tag == 13:
            require(len(body) <= 4096, "userid_bound_exceeded")
    return packets


def detached_signature(raw):
    packets = armor_packets(raw, "PGP SIGNATURE")
    require(len(packets) == 1 and packets[0][0] == 2, "single_detached_signature_required")
    body = packets[0][1]
    require(len(body) >= 10 and body[0] == 4 and body[1] == 0 and body[2] == 1, "v4_binary_rsa_signature_required")
    require(body[3] in HASH_ALGORITHMS, "weak_or_unsupported_signature_digest")


def _run(binary, home, arguments, isolated=True):
    command = [str(binary), "--no-options", "--homedir", str(home)]
    if isolated:
        command += ISOLATION_OPTIONS + ["--status-fd", "1"]
    command += arguments
    environment = {"PATH": "/usr/bin:/bin:/opt/homebrew/bin", "LC_ALL": "C", "GNUPGHOME": str(home)}
    process = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                               env=environment, start_new_session=True)
    deadline, chunks, size = time.monotonic() + PROCESS_SECONDS, [], 0
    try:
        with selectors.DefaultSelector() as selector:
            selector.register(process.stdout, selectors.EVENT_READ)
            while selector.get_map():
                require(time.monotonic() < deadline, "gpg_timeout")
                for key, _ in selector.select(min(0.2, max(0, deadline - time.monotonic()))):
                    data = os.read(key.fd, 65536)
                    if not data:
                        selector.unregister(key.fileobj)
                    else:
                        size += len(data)
                        require(size <= MAX_MACHINE_BYTES, "gpg_output_bound_exceeded")
                        chunks.append(data)
        return process.wait(timeout=max(0.1, deadline - time.monotonic())), b"".join(chunks)
    except BaseException:
        if process.poll() is None:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait(timeout=2)
        raise
    finally:
        process.stdout.close()


def gpg_capabilities(binary, home):
    code, raw = _run(binary, home, ["--version"], isolated=False)
    match = re.match(rb"gpg \(GnuPG\) (2\.([0-9]+)\.[0-9]+)(?:\r?\n| )", raw)
    require(code == 0 and match is not None and int(match[2]) >= 4, "compatible_gnupg_required")
    code, options = _run(binary, home, ["--dump-options"], isolated=False)
    require(code == 0 and REQUIRED_OPTIONS <= set(options.decode("ascii").splitlines()), "required_gnupg_features_missing")
    return match[1].decode("ascii")


def machine(raw):
    try:
        lines = raw.decode("utf-8").splitlines()
    except UnicodeError:
        raise SignatureError("invalid_gpg_machine_output") from None
    statuses, records = [], []
    for line in lines:
        require(len(line) <= 65536, "gpg_line_bound_exceeded")
        if line.startswith("[GNUPG:] "):
            fields = line[9:].split()
            require(fields and re.fullmatch(r"[A-Z_]+", fields[0]), "invalid_gpg_machine_output")
            statuses.append((fields[0], fields[1:]))
        elif line:
            fields = line.split(":")
            require(fields[0] in {"pub", "sub", "uid", "uat", "sig", "rev", "rvs", "fpr", "fp2", "grp", "tru", "rvk", "spk"},
                    "invalid_gpg_machine_output")
            records.append(fields)
    require(not any(code in BAD_STATUS for code, _ in statuses), "gpg_rejected_signature_or_certificate")
    return statuses, records


def number(value):
    require(bool(re.fullmatch(r"[0-9]{1,12}", value)), "invalid_gpg_numeric_field")
    return int(value)


def field(row, index):
    return row[index] if index < len(row) else ""


def key_records(records, expected, now):
    primary, primary_fingerprint, subkeys, owner = None, None, set(), None
    for row in records:
        if row[0] == "pub":
            require(primary is None, "multiple_primary_keys_rejected")
            primary, owner = row, "primary"
        elif row[0] == "sub":
            require(primary is not None, "invalid_key_record_order")
            owner = "subkey"
        elif row[0] == "fpr":
            value = fingerprint(field(row, 9))
            if owner == "primary":
                require(primary_fingerprint is None, "ambiguous_primary_fingerprint")
                primary_fingerprint = value
            elif owner == "subkey":
                subkeys.add(value)
            else:
                raise SignatureError("invalid_key_record_order")
            owner = None
    require(primary is not None and primary_fingerprint == expected, "primary_fingerprint_mismatch")
    validity, capabilities = field(primary, 1), field(primary, 11)
    require(validity not in BAD_VALIDITY and "D" not in capabilities, "expired_revoked_or_invalid_certificate")
    created, expires, bits, algorithm = number(field(primary, 5)), number(field(primary, 6)), number(field(primary, 2)), number(field(primary, 3))
    require(0 < created <= now < expires, "finite_current_certificate_expiry_required")
    require(algorithm == 1 and 3072 <= bits <= 8192 and "s" in capabilities and "c" in capabilities, "rsa_primary_certify_sign_profile_required")
    return {"primaryFingerprint": expected, "publicKeyAlgorithm": "RSA", "keyBits": bits,
            "keyCreatedAt": created, "keyExpiresAt": expires, "publicSubkeyCount": len(subkeys)}, subkeys


def validate_self_signature(records, expected, now):
    eligible_uid, certified = False, False
    for row in records:
        if row[0] == "uid":
            expiry = field(row, 6)
            eligible_uid = field(row, 1) not in BAD_VALIDITY and (not expiry or number(expiry) == 0 or number(expiry) > now)
        elif row[0] in {"pub", "sub"}:
            eligible_uid = False
        elif row[0] == "sig" and eligible_uid and field(row, 12).upper() == expected:
            signature_class, expires = field(row, 10), field(row, 6)
            if (signature_class[:2] in {"10", "11", "12", "13"} and field(row, 1) == "!"
                    and number(field(row, 3)) == 1 and number(field(row, 15)) in HASH_ALGORITHMS
                    and 0 < number(field(row, 5)) <= now
                    and (not expires or number(expires) == 0 or number(expires) > now)):
                certified = True
    require(certified, "current_strong_self_signature_required")


def load_certificate(binary, home, raw, expected, now):
    public_certificate(raw)
    version = gpg_capabilities(binary, home)
    certificate = home / "certificate.asc"
    certificate.write_bytes(raw)
    listing = ["--with-colons", "--fixed-list-mode", "--with-fingerprint", "--with-subkey-fingerprint"]
    code, output = _run(binary, home, listing + ["--show-keys", str(certificate)])
    _, rows = machine(output)
    require(code == 0, "public_certificate_inspection_failed")
    key_records(rows, expected, now)
    # An explicit public packet keyring avoids import's gpg-agent follow-up entirely.
    code, output = _run(binary, home, ["--dearmor", "--output", str(home / "public-keyring.gpg"), str(certificate)])
    statuses, rows = machine(output)
    require(code == 0 and not statuses and not rows, "public_keyring_preparation_failed")
    metadata, subkeys = check_loaded_certificate(binary, home, expected, now)
    return {**metadata, "gpgVersion": version}, subkeys


def check_loaded_certificate(binary, home, expected, now, *, include_records=False):
    """Recheck current key/self-certification policy without importing or reloading."""
    listing = ["--with-colons", "--fixed-list-mode", "--with-fingerprint", "--with-subkey-fingerprint"]
    code, output = _run(binary, home, keyring_options(home) + listing + ["--no-sig-cache", "--list-options", "show-unusable-uids,show-unusable-subkeys,show-sig-expire",
                                               "--check-signatures", expected])
    _, rows = machine(output)
    require(code == 0, "certificate_self_signature_check_failed")
    metadata, subkeys = key_records(rows, expected, now)
    validate_self_signature(rows, expected, now)
    return (metadata, subkeys, rows) if include_records else (metadata, subkeys)


def keyring_options(home):
    return ["--no-default-keyring", "--keyring", str(home / "public-keyring.gpg")]


def validate_signature_status(raw, expected, subkeys, now):
    statuses, rows = machine(raw)
    require(not rows and all(tag in VERIFY_STATUS for tag, _ in statuses), "unexpected_gpg_verification_status")
    valid = [args for tag, args in statuses if tag == "VALIDSIG"]
    good = [args for tag, args in statuses if tag == "GOODSIG"]
    require(sum(tag == "NEWSIG" for tag, _ in statuses) == 1 and len(valid) == len(good) == 1, "one_valid_signature_required")
    args = valid[0]
    require(len(args) == 10, "invalid_validsig_fields")
    signer, primary = fingerprint(args[0]), fingerprint(args[9])
    if signer in subkeys and primary == expected:
        raise SignatureError("subkey_signing_unsupported")
    require(signer == primary == expected and good[0] and good[0][0].upper() in {expected, expected[-16:]}, "signature_fingerprint_mismatch")
    created, expires = number(args[2]), number(args[3])
    require(0 < created <= now and (expires == 0 or expires > now), "signature_not_current")
    require(args[1] == datetime.datetime.fromtimestamp(created, datetime.timezone.utc).date().isoformat()
            and args[4:7] == ["4", "0", "1"] and number(args[7]) in HASH_ALGORITHMS and args[8] == "00", "signature_algorithm_or_class_rejected")
    return {"signerFingerprint": signer, "signatureCreatedAt": created, "signatureExpiresAt": expires,
            "signatureVersion": 4, "signatureClass": "00", "signatureDigest": HASH_ALGORITHMS[number(args[7])]}


def binary_path():
    value = shutil.which("gpg")
    require(value is not None, "gnupg_not_installed")
    path = Path(value).resolve(strict=True)
    require(path.is_file(), "gnupg_not_installed")
    return path


def controls():
    return {"signingPerformed": False, "userKeyringAccess": False, "networkAccess": False,
            "publicationAuthorized": False, "publicationPerformed": False, "uploadReady": False,
            "certificateFreshnessVerified": False, "revocationScope": "supplied-public-certificate-only"}


def inspect_key(public_key, expected_primary_fingerprint):
    expected = fingerprint(expected_primary_fingerprint)
    certificate = file_snapshot(public_key, MAX_CERT_BYTES)
    public_certificate(certificate["raw"])
    now = int(time.time())
    with tempfile.TemporaryDirectory(prefix="ondevice-public-key-inspect-") as temporary:
        home = Path(temporary).resolve()
        home.chmod(0o700)
        metadata, _ = load_certificate(binary_path(), home, certificate["raw"], expected, now)
    recheck(certificate)
    return {"status": "public-certificate-profile-verified", "profile": "central-rsa-primary-v1", **metadata,
            "certificateSha256": certificate["sha256"], "verifiedAt": now, "signatureVerified": False,
            "verifiedPayloadCount": 0, **controls()}


def verify_one(payload, detached, public_key, expected_primary_fingerprint, expected_sha256, expected_size):
    expected = fingerprint(expected_primary_fingerprint)
    require(isinstance(expected_sha256, str) and bool(re.fullmatch(r"[0-9a-f]{64}", expected_sha256))
            and type(expected_size) is int and 0 < expected_size <= bundle.audit.MAX_ARTIFACT_BYTES, "frozen_payload_binding_required")
    certificate = file_snapshot(public_key, MAX_CERT_BYTES)
    public_certificate(certificate["raw"])
    signature_file = file_snapshot(detached, MAX_SIGNATURE_BYTES)
    detached_signature(signature_file["raw"])
    payload_file = file_snapshot(payload, expected_size)
    require(len(payload_file["raw"]) == expected_size and payload_file["sha256"] == expected_sha256, "payload_digest_mismatch")
    now = int(time.time())
    with tempfile.TemporaryDirectory(prefix="ondevice-public-signature-") as temporary:
        home = Path(temporary).resolve()
        home.chmod(0o700)
        metadata, subkeys = load_certificate(binary_path(), home, certificate["raw"], expected, now)
        payload_copy, signature_copy = home / "payload.bin", home / "signature.asc"
        payload_copy.write_bytes(payload_file["raw"])
        signature_copy.write_bytes(signature_file["raw"])
        code, output = _run(binary_path(), home, keyring_options(home) + ["--verify", str(signature_copy), str(payload_copy)])
        signature_metadata = validate_signature_status(output, expected, subkeys, now)
        require(code == 0, "detached_signature_verification_failed")
        require(metadata["keyCreatedAt"] <= signature_metadata["signatureCreatedAt"] < metadata["keyExpiresAt"],
                "signature_outside_key_validity")
    for snapshot in (certificate, signature_file, payload_file):
        recheck(snapshot)
    return {"status": "detached-signature-verified", "profile": "central-rsa-primary-v1", **metadata, **signature_metadata,
            "payloadSha256": expected_sha256, "payloadSizeBytes": expected_size, "certificateSha256": certificate["sha256"],
            "detachedSignatureSha256": signature_file["sha256"], "verifiedAt": now, "signatureVerified": True, **controls()}


def verify_workspace(directory, payload_name, public_key, expected_primary_fingerprint):
    before = workspace_files.check(directory, allow_pending_signatures=True)
    expected = fingerprint(expected_primary_fingerprint)
    require(before.get("expectedPrimaryFingerprint") == expected, "workspace_primary_fingerprint_mismatch")
    selected = [row for row in before["payloads"] if row["path"] == payload_name]
    require(len(selected) == 1, "workspace_payload_not_selected")
    row, root = selected[0], bundle.safe_path(directory, existing=True)
    paths = []
    for name in (row["workspacePath"], row["signaturePath"]):
        require(isinstance(name, str) and not Path(name).is_absolute() and ".." not in Path(name).parts, "unsafe_workspace_path")
        actual = bundle.safe_path(root / name, existing=True)
        require(actual.is_relative_to(root), "unsafe_workspace_path")
        paths.append(actual)
    result = verify_one(paths[0], paths[1], public_key, expected, row["sha256"], row["sizeBytes"])
    require(workspace_files.check(directory, allow_pending_signatures=True) == before, "workspace_changed_during_verification")
    return {**result, "verificationScope": "single-selected-payload", "verifiedPayloadCount": 1,
            "workspacePayloadPath": payload_name, "workspaceSnapshotSha256": hashlib.sha256(bundle.json_bytes(before)).hexdigest()}


def complete_signature_plan(snapshot):
    """Require an exact, bounded detached-signature inventory before any crypto."""
    payloads, signatures = snapshot.get("payloads"), snapshot.get("unverifiedSignatures")
    require(isinstance(payloads, list) and 0 < len(payloads) <= bundle.MAX_FILES
            and isinstance(signatures, list) and len(signatures) == len(payloads), "all_expected_signatures_required")
    for key, value in (("requiredSignatureCount", len(payloads)), ("presentUnverifiedSignatureCount", len(payloads)),
                       ("missingSignatureCount", 0)):
        require(type(snapshot.get(key)) is int and snapshot[key] == value, "all_expected_signatures_required")
    names, paths, total = set(), set(), 0
    for row in payloads:
        require(isinstance(row, dict), "invalid_frozen_payload_plan")
        workspace_files.components(row.get("path"))
        require(row["path"] not in names
                and row.get("workspacePath") == workspace_files.REPOSITORY + "/" + row["path"]
                and row.get("signaturePath") == row["workspacePath"] + ".asc", "invalid_frozen_payload_plan")
        require(isinstance(row.get("sha256"), str) and bool(re.fullmatch(r"[0-9a-f]{64}", row["sha256"]))
                and type(row.get("sizeBytes")) is int and 0 < row["sizeBytes"] <= bundle.audit.MAX_ARTIFACT_BYTES,
                "frozen_payload_binding_required")
        names.add(row["path"])
        paths.add(row["signaturePath"])
        total += row["sizeBytes"]
        require(total <= bundle.MAX_SELECTED_BYTES, "selected_payload_bound_exceeded")
    observed, total = {}, 0
    for row in signatures:
        require(isinstance(row, dict) and isinstance(row.get("path"), str)
                and row["path"] in paths and row["path"] not in observed,
                "unexpected_or_duplicate_signature")
        require(type(row.get("sizeBytes")) is int and 0 < row["sizeBytes"] <= MAX_SIGNATURE_BYTES
                and isinstance(row.get("sha256"), str) and bool(re.fullmatch(r"[0-9a-f]{64}", row["sha256"])),
                "invalid_observed_signature")
        total += row["sizeBytes"]
        require(total <= workspace_files.MAX_SIGNATURE_TOTAL, "signature_total_bound_exceeded")
        observed[row["path"]] = row
    require(set(observed) == paths, "all_expected_signatures_required")
    return sorted(payloads, key=lambda row: row["path"]), observed


def verify_all_workspace(directory, public_key, expected_primary_fingerprint):
    """Verify every frozen payload, sharing one isolated public-only GPG keyring."""
    expected = fingerprint(expected_primary_fingerprint)
    before = workspace_files.check(directory, allow_pending_signatures=True)
    require(before.get("expectedPrimaryFingerprint") == expected, "workspace_primary_fingerprint_mismatch")
    payloads, observed = complete_signature_plan(before)
    root = bundle.safe_path(directory, existing=True)
    certificate = file_snapshot(public_key, MAX_CERT_BYTES)
    public_certificate(certificate["raw"])
    started, deadline = int(time.time()), time.monotonic() + MAX_BATCH_SECONDS
    verified = []
    binary = binary_path()
    with tempfile.TemporaryDirectory(prefix="ondevice-public-signature-batch-") as temporary:
        home = Path(temporary).resolve()
        home.chmod(0o700)
        metadata, subkeys = load_certificate(binary, home, certificate["raw"], expected, started)
        payload_copy, signature_copy = home / "payload.bin", home / "signature.asc"
        for row in payloads:
            require(time.monotonic() < deadline, "signature_batch_timeout")
            paths = []
            for name in (row["workspacePath"], row["signaturePath"]):
                actual = bundle.safe_path(root / name, existing=True)
                require(actual.is_relative_to(root), "unsafe_workspace_path")
                paths.append(actual)
            payload_file = file_snapshot(paths[0], row["sizeBytes"])
            require(len(payload_file["raw"]) == row["sizeBytes"] and payload_file["sha256"] == row["sha256"],
                    "payload_digest_mismatch")
            signature_file = file_snapshot(paths[1], MAX_SIGNATURE_BYTES)
            record = observed[row["signaturePath"]]
            require(len(signature_file["raw"]) == record["sizeBytes"] and signature_file["sha256"] == record["sha256"],
                    "observed_signature_binding_mismatch")
            detached_signature(signature_file["raw"])
            payload_copy.write_bytes(payload_file["raw"])
            signature_copy.write_bytes(signature_file["raw"])
            code, output = _run(binary, home, keyring_options(home) + ["--verify", str(signature_copy), str(payload_copy)])
            signature_metadata = validate_signature_status(output, expected, subkeys, int(time.time()))
            require(code == 0, "detached_signature_verification_failed")
            require(metadata["keyCreatedAt"] <= signature_metadata["signatureCreatedAt"] < metadata["keyExpiresAt"],
                    "signature_outside_key_validity")
            recheck(payload_file)
            recheck(signature_file)
            verified.append({"path": row["path"], "payloadSha256": row["sha256"],
                             "detachedSignatureSha256": signature_file["sha256"], **signature_metadata})
        # Keep the machine records from the final cryptographic key check. After
        # the remaining input audits, apply their time policy at the actual
        # completion instant without starting another GPG process afterward.
        final_metadata, final_subkeys, final_records = check_loaded_certificate(
            binary, home, expected, int(time.time()), include_records=True)
        require(workspace_files.check(directory, allow_pending_signatures=True) == before,
                "workspace_changed_during_verification")
        recheck(certificate)
        completed = int(time.time())
        require(started <= completed and time.monotonic() < deadline, "signature_batch_timeout_or_clock_changed")
        final_metadata, final_subkeys = key_records(final_records, expected, completed)
        validate_self_signature(final_records, expected, completed)
        require(final_metadata == {key: value for key, value in metadata.items() if key != "gpgVersion"}
                and final_subkeys == subkeys, "certificate_metadata_changed_during_verification")
        require(all(row["signatureCreatedAt"] <= completed
                    and (row["signatureExpiresAt"] == 0 or row["signatureExpiresAt"] > completed) for row in verified),
                "signature_expired_during_verification")
        require(time.monotonic() < deadline, "signature_batch_timeout")
    return {"status": "all-workspace-signatures-verified", "profile": "central-rsa-primary-v1", **metadata,
            "verificationScope": "all-selected-workspace-payloads", "signatureVerified": True,
            "allExpectedSignaturesVerified": True, "requiredSignatureCount": len(payloads),
            "verifiedPayloadCount": len(verified), "certificateSha256": certificate["sha256"],
            "verifiedSignaturesSha256": hashlib.sha256(bundle.json_bytes(verified)).hexdigest(),
            "workspaceManifestSha256": before["workspaceManifestSha256"],
            "workspaceSnapshotSha256": before["workspaceSnapshotSha256"],
            "verifiedWorkspaceCheckSha256": hashlib.sha256(bundle.json_bytes(before)).hexdigest(),
            "verificationStartedAt": started, "verifiedAt": completed, **controls()}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    inspection = commands.add_parser("inspect-key")
    verification = commands.add_parser("verify-one")
    complete = commands.add_parser("verify-all")
    for command in (inspection, verification, complete):
        command.add_argument("--public-key", required=True)
        command.add_argument("--expected-primary-fingerprint", required=True)
    complete.add_argument("--workspace", required=True)
    verification.add_argument("--workspace", required=True)
    verification.add_argument("--payload", required=True)
    args = parser.parse_args(argv)
    try:
        if args.command == "inspect-key":
            result = inspect_key(args.public_key, args.expected_primary_fingerprint)
        elif args.command == "verify-all":
            result = verify_all_workspace(args.workspace, args.public_key, args.expected_primary_fingerprint)
        else:
            result = verify_workspace(args.workspace, args.payload, args.public_key, args.expected_primary_fingerprint)
    except Exception as error:
        result = {"status": "failed", "classification": str(error) if isinstance(error, SignatureError)
                  else "signature_or_certificate_verification_failed"}
        print(bundle.json_bytes(result).decode(), end="")
        return 2
    print(bundle.json_bytes(result).decode(), end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
