#!/usr/bin/env python3
"""Freeze or validate an unsigned CI candidate and offline GitHub API metadata.

No network, signer, private key, publisher credential or upload implementation.
"""

import argparse
import datetime
import json
import os
from pathlib import Path
import re
import shutil
import stat

import prepare_bundle as bundle
import signing_workspace as files


REPOSITORY = "sirKings/ondevice-ai"
WORKFLOW = ".github/workflows/ci.yml"
BRANCH = "main"
GROUP, VERSION = "io.github.sirkings.ondeviceai", "0.1.0-alpha1"
MANIFEST = "candidate.json"
REVIEW = "review"
MAX_METADATA = 256 * 1024
MAX_API_METADATA = 4 * 1024 * 1024
MAX_ARTIFACT_BYTES = bundle.MAX_ZIP_BYTES + bundle.MAX_PLAN_BYTES + bundle.MAX_AUDIT_BYTES + MAX_METADATA
CONTROLS = {"signingPerformed": False, "signatureVerified": False, "publicationAuthorized": False,
            "publicationPerformed": False, "uploadReady": False}
require = bundle.require


def source_sha(value):
    require(isinstance(value, str) and bool(re.fullmatch(r"[0-9a-f]{40}", value)), "full_source_sha_required")
    return value


def digest(value):
    require(isinstance(value, str) and bool(re.fullmatch(r"[0-9a-f]{64}", value)), "full_sha256_required")
    return value


def positive(value, maximum=2**63 - 1):
    require(type(value) is int and 0 < value <= maximum, "positive_integer_required")
    return value


def artifact_name(run_id, run_attempt):
    return f"ondevice-ai-unsigned-{positive(run_id)}-{positive(run_attempt, 1_000_000)}"


def read_snapshot(path, maximum):
    path = bundle.safe_path(path, existing=True)
    with files.Directory(path.parent) as parent:
        initial = os.stat(path.name, dir_fd=parent.fd, follow_symlinks=False)
        row, raw = parent.read_file(path.name, maximum, collect=True)
        require(files.identity(initial) == files.identity(os.stat(path.name, dir_fd=parent.fd, follow_symlinks=False)),
                "candidate_input_changed")
        parent.recheck()
    return {"path": path, "row": row, "identity": files.identity(initial), "raw": raw}


def recheck(snapshot):
    current = read_snapshot(snapshot["path"], len(snapshot["raw"]))
    require(current == snapshot, "candidate_input_changed")


def policy_snapshot(path):
    snapshot = read_snapshot(path, MAX_METADATA)
    policy = bundle.strict_json(snapshot["raw"])
    require(isinstance(policy, dict) and type(policy.get("schemaVersion")) is int and policy["schemaVersion"] == 1,
            "invalid_signing_policy")
    expected = {"repository": REPOSITORY, "producerWorkflow": WORKFLOW, "allowedBranch": BRANCH,
                "group": GROUP, "version": VERSION}
    require(all(policy.get(key) == value for key, value in expected.items()), "unapproved_candidate_policy")
    return snapshot


def validate_review(snapshot):
    require(snapshot["plan"]["group"] == GROUP and snapshot["plan"]["version"] == VERSION,
            "candidate_coordinates_mismatch")


def make_manifest(snapshot, source, run_id, run_attempt, policy_hash):
    validate_review(snapshot)
    return {"schemaVersion": 1, "kind": "ondevice-ai-unsigned-candidate", "repository": REPOSITORY,
            "sourceSha": source_sha(source), "producerWorkflow": WORKFLOW, "producerBranch": BRANCH,
            "producerEvent": "workflow_dispatch", "runId": positive(run_id),
            "runAttempt": positive(run_attempt, 1_000_000), "artifactName": artifact_name(run_id, run_attempt),
            "group": GROUP, "version": VERSION, "policySha256": digest(policy_hash),
            "files": [{**row, "path": REVIEW + "/" + row["path"]} for row in snapshot["files"]],
            "controls": dict(CONTROLS)}


def check(directory, expected_plan_sha256, source, run_id, run_attempt, policy):
    source_sha(source)
    digest(expected_plan_sha256)
    positive(run_id)
    positive(run_attempt, 1_000_000)
    policy = policy_snapshot(policy)
    directory = bundle.output_path(directory, new=False)
    with files.Directory(directory) as envelope:
        identity = files.identity(os.fstat(envelope.fd))
        before = envelope.inventory()
        names = {MANIFEST, *(REVIEW + "/" + name for name in bundle.OUTPUT_NAMES)}
        files.assert_inventory(before, names)
        _, raw = envelope.read_file(MANIFEST, MAX_METADATA, collect=True)
        manifest = bundle.strict_json(raw)
        reviewed = files.review_snapshot(directory / REVIEW)
        expected = make_manifest(reviewed, source, run_id, run_attempt, policy["row"]["sha256"])
        require(manifest == expected and raw == bundle.json_bytes(expected), "invalid_candidate_manifest")
        plan_row = next(row for row in reviewed["files"] if row["path"] == bundle.PLAN_NAME)
        require(plan_row["sha256"] == expected_plan_sha256, "candidate_plan_approval_mismatch")
        bundle.check(directory / REVIEW)
        require(files.review_snapshot(directory / REVIEW) == reviewed and envelope.inventory() == before
                and files.identity(os.fstat(envelope.fd)) == identity, "candidate_changed_during_check")
        envelope.recheck()
    recheck(policy)
    return {"status": "valid-unsigned-ci-candidate", "repository": REPOSITORY, "sourceSha": source,
            "runId": run_id, "runAttempt": run_attempt, "artifactName": artifact_name(run_id, run_attempt),
            "group": GROUP, "version": VERSION, "planSha256": expected_plan_sha256,
            "candidateManifestSha256": bundle.sha256(raw), "policySha256": policy["row"]["sha256"],
            "missingSignatureCount": reviewed["plan"]["signatures"]["missingCount"],
            "reviewZipSha256": reviewed["plan"]["zip"]["sha256"], "controls": dict(CONTROLS)}


def prepare(review_directory, output, source, run_id, run_attempt, policy):
    source_sha(source)
    positive(run_id)
    positive(run_attempt, 1_000_000)
    policy = policy_snapshot(policy)
    source_path = bundle.output_path(review_directory, new=False)
    output = bundle.output_path(output, new=True)
    require(not output.is_relative_to(source_path), "output_cannot_be_inside_review")
    before = files.review_snapshot(source_path)
    validate_review(before)
    bundle.check(source_path)
    require(files.review_snapshot(source_path) == before, "source_review_changed")
    build = bundle.safe_path(bundle.REPO / "build", existing=True)
    relative = output.relative_to(build).as_posix()
    with files.Directory(build) as build_root:
        with build_root.parent(relative, create=True) as (parent, leaf):
            os.mkdir(leaf, mode=0o700, dir_fd=parent)
            owned = os.stat(leaf, dir_fd=parent, follow_symlinks=False)
            owned_parent = os.dup(parent)
        try:
            with files.Directory(output) as envelope, files.Directory(source_path) as review:
                require(review.inventory() == before["inventory"], "source_review_changed")
                for row in before["files"]:
                    with envelope.create_file(REVIEW + "/" + row["path"]) as target:
                        copied, _ = review.read_file(row["path"], files.EVIDENCE_LIMITS[row["path"]], sink=target)
                    require(copied == row, "source_review_changed")
                manifest = make_manifest(before, source, run_id, run_attempt, policy["row"]["sha256"])
                with envelope.create_file(MANIFEST) as target:
                    target.write(bundle.json_bytes(manifest))
                envelope.recheck()
            require(files.review_snapshot(source_path) == before, "source_review_changed")
            recheck(policy)
            plan_hash = next(row["sha256"] for row in before["files"] if row["path"] == bundle.PLAN_NAME)
            result = check(output, plan_hash, source, run_id, run_attempt, policy["path"])
            require(files.review_snapshot(source_path) == before, "source_review_changed")
            recheck(policy)
            build_root.recheck()
            return result
        except BaseException:
            try:
                current = os.stat(leaf, dir_fd=owned_parent, follow_symlinks=False)
                if (current.st_dev, current.st_ino) == (owned.st_dev, owned.st_ino):
                    shutil.rmtree(leaf, dir_fd=owned_parent)
            except FileNotFoundError:
                pass
            raise
        finally:
            os.close(owned_parent)


def timestamp(value):
    require(isinstance(value, str) and bool(re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z", value)),
            "invalid_artifact_expiry")
    try:
        return datetime.datetime.fromisoformat(value.removesuffix("Z") + "+00:00")
    except ValueError:
        raise bundle.BundleError("invalid_artifact_expiry") from None


def validate_api(run, artifact, source, run_id, run_attempt, now=None):
    """Validate public API response objects; callers own authenticated fetching."""
    source_sha(source)
    positive(run_id)
    positive(run_attempt, 1_000_000)
    require(isinstance(run, dict) and isinstance(artifact, dict), "invalid_producer_metadata")
    require(type(run.get("id")) is int and run["id"] == run_id
            and type(run.get("run_attempt")) is int and run["run_attempt"] == run_attempt,
            "producer_run_or_attempt_mismatch")
    require(run.get("event") == "workflow_dispatch" and run.get("status") == "completed"
            and run.get("conclusion") == "success" and run.get("path") == WORKFLOW
            and run.get("head_branch") == BRANCH and run.get("head_sha") == source,
            "unapproved_producer_run")
    repository, head = run.get("repository"), run.get("head_repository")
    require(isinstance(repository, dict) and isinstance(head, dict), "invalid_producer_repository")
    require(isinstance(repository.get("full_name"), str) and repository["full_name"].isascii()
            and repository["full_name"].casefold() == REPOSITORY.casefold()
            and isinstance(head.get("full_name"), str) and head["full_name"].isascii()
            and head["full_name"].casefold() == REPOSITORY.casefold(),
            "producer_repository_mismatch")
    repository_id = positive(repository.get("id"))
    require(positive(head.get("id")) == repository_id, "producer_repository_mismatch")
    workflow_id = positive(run.get("workflow_id"))
    artifact_id, size = positive(artifact.get("id")), positive(artifact.get("size_in_bytes"), MAX_ARTIFACT_BYTES)
    require(artifact.get("name") == artifact_name(run_id, run_attempt)
            and type(artifact.get("expired")) is bool and artifact["expired"] is False, "artifact_name_or_expiry_mismatch")
    expires = timestamp(artifact.get("expires_at"))
    now = now or datetime.datetime.now(datetime.timezone.utc)
    require(now.tzinfo is not None and expires > now, "artifact_expired")
    artifact_digest = artifact.get("digest")
    require(isinstance(artifact_digest, str) and artifact_digest.startswith("sha256:")
            and digest(artifact_digest.removeprefix("sha256:")), "artifact_sha256_digest_required")
    producer = artifact.get("workflow_run")
    require(isinstance(producer, dict) and type(producer.get("id")) is int and producer["id"] == run_id
            and type(producer.get("repository_id")) is int and producer["repository_id"] == repository_id
            and type(producer.get("head_repository_id")) is int and producer["head_repository_id"] == repository_id
            and producer.get("head_sha") == source and producer.get("head_branch") == BRANCH,
            "artifact_producer_mismatch")
    return {"schemaVersion": 1, "kind": "ondevice-ai-producer-artifact", "repository": REPOSITORY,
            "repositoryId": repository_id, "sourceSha": source, "workflow": WORKFLOW, "workflowId": workflow_id,
            "event": "workflow_dispatch", "branch": BRANCH, "runId": run_id, "runAttempt": run_attempt,
            "artifactId": artifact_id, "artifactName": artifact["name"], "artifactSizeBytes": size,
            "artifactDigest": artifact_digest, "artifactExpiresAt": artifact["expires_at"],
            "transportArchiveDigestVerified": False,
            "controls": dict(CONTROLS)}


def api_check(run_json, artifacts_json, source, run_id, run_attempt, policy, previous_metadata=None):
    policy = policy_snapshot(policy)
    run_file, artifacts_file = read_snapshot(run_json, MAX_API_METADATA), read_snapshot(artifacts_json, MAX_API_METADATA)
    run, collection = bundle.strict_json(run_file["raw"]), bundle.strict_json(artifacts_file["raw"])
    require(isinstance(collection, dict) and type(collection.get("total_count")) is int
            and isinstance(collection.get("artifacts"), list) and 0 <= collection["total_count"] <= 100
            and collection["total_count"] == len(collection["artifacts"]), "complete_bounded_artifact_list_required")
    require(all(isinstance(row, dict) for row in collection["artifacts"]), "invalid_artifact_list")
    selected = [row for row in collection["artifacts"] if row.get("name") == artifact_name(run_id, run_attempt)]
    require(len(selected) == 1, "one_expected_artifact_required")
    metadata = {**validate_api(run, selected[0], source, run_id, run_attempt), "policySha256": policy["row"]["sha256"]}
    if previous_metadata is not None:
        previous = read_snapshot(previous_metadata, MAX_METADATA)
        require(previous["raw"] == bundle.json_bytes(metadata), "producer_metadata_changed")
        recheck(previous)
    for snapshot in (policy, run_file, artifacts_file):
        recheck(snapshot)
    return metadata


def write_new_json(path, value):
    path = bundle.safe_path(path)
    build = bundle.safe_path(bundle.REPO / "build", existing=True)
    require(path != build and path.is_relative_to(build), "output_must_be_below_build")
    with files.Directory(build) as parent:
        with parent.create_file(path.relative_to(build).as_posix()) as output:
            output.write(bundle.json_bytes(value))
        parent.recheck()


def github_output(path, values):
    path = bundle.safe_path(path, existing=True)
    with files.Directory(path.parent) as directory:
        with directory.parent(path.name) as (parent, leaf):
            descriptor = os.open(leaf, os.O_WRONLY | os.O_APPEND | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent)
            try:
                info = os.fstat(descriptor)
                require(stat.S_ISREG(info.st_mode) and info.st_nlink == 1, "unsafe_github_output")
                raw = "".join(key + "=" + str(value) + "\n" for key, value in values.items()).encode()
                require(all(isinstance(key, str) and re.fullmatch(r"[A-Za-z0-9_-]{1,64}", key) for key in values),
                        "unsafe_github_output_key")
                require(all(re.fullmatch(r"[A-Za-z0-9_:-]{1,1024}", str(value)) for value in values.values()), "unsafe_github_output_value")
                require(os.write(descriptor, raw) == len(raw), "incomplete_github_output")
            finally:
                os.close(descriptor)
        directory.recheck()


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    producer = commands.add_parser("prepare")
    producer.add_argument("--review-directory", required=True)
    producer.add_argument("--output", required=True)
    consumer = commands.add_parser("check")
    consumer.add_argument("--directory", required=True)
    consumer.add_argument("--expected-plan-sha256", required=True)
    api = commands.add_parser("api-check")
    api.add_argument("--run-json", required=True)
    api.add_argument("--artifacts-json", required=True)
    api.add_argument("--previous-metadata")
    api.add_argument("--output", required=True)
    for command in (producer, consumer, api):
        command.add_argument("--source-sha", required=True)
        command.add_argument("--run-id", required=True, type=int)
        command.add_argument("--run-attempt", required=True, type=int)
        command.add_argument("--policy", required=True)
        command.add_argument("--github-output")
    args = parser.parse_args(argv)
    try:
        common = (args.source_sha, args.run_id, args.run_attempt, args.policy)
        if args.command == "prepare":
            result = prepare(args.review_directory, args.output, *common)
        elif args.command == "check":
            result = check(args.directory, args.expected_plan_sha256, *common)
        else:
            result = api_check(args.run_json, args.artifacts_json, *common, args.previous_metadata)
            write_new_json(args.output, result)
        if args.github_output:
            values = ({"artifact-id": result["artifactId"], "artifact-name": result["artifactName"],
                       "artifact-digest": result["artifactDigest"]} if args.command == "api-check" else
                      {"plan-sha256": result["planSha256"], "artifact-name": result["artifactName"]})
            github_output(args.github_output, values)
    except Exception as error:
        print(json.dumps({"status": "failed", "classification": error.classification
                          if isinstance(error, bundle.BundleError) else "candidate_validation_failed"}))
        return 2
    print(bundle.json_bytes(result).decode(), end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
