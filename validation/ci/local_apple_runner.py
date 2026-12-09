#!/usr/bin/env python3
"""Prepare an offline one-job Apple runner plan; execution needs explicit plan approval."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import signal
import shutil
import stat
import subprocess
import sys
import tarfile
import threading
import time
import urllib.request
import uuid


ROOT = Path(__file__).resolve().parents[2]
LOCK = Path(__file__).with_name("actions-runner-osx-arm64.lock.json")
REPOSITORY = "sirKings/ondevice-ai"
REPOSITORY_URL = "https://github.com/" + REPOSITORY
SAFE_PATH = "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
TOOLCHAINS = {"JAVA_HOME", "JDK25_HOME", "ANDROID_HOME", "ANDROID_SDK_ROOT", "DEVELOPER_DIR"}


class RunnerError(ValueError):
    pass


def require(condition, classification):
    if not condition:
        raise RunnerError(classification)


def encoded(value):
    return (json.dumps(value, sort_keys=True, indent=2, allow_nan=False) + "\n").encode()


def read_json(path, limit=65536, private=False):
    metadata = path.lstat()
    require(stat.S_ISREG(metadata.st_mode) and metadata.st_size <= limit, "unsafe-json-file")
    if private:
        require(metadata.st_uid == os.getuid() and metadata.st_mode & 0o077 == 0, "private-file-required")
    raw = path.read_bytes()
    def unique(pairs):
        result = {}
        for key, value in pairs:
            require(key not in result, "duplicate-json-key")
            result[key] = value
        return result
    value = json.loads(raw, object_pairs_hook=unique)
    require(isinstance(value, dict), "json-object-required")
    return value, hashlib.sha256(raw).hexdigest()


def write_new(path, value):
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "wb") as output:
        output.write(encoded(value))


def below_build(root, value):
    path = Path(os.path.abspath(value))
    require(".." not in Path(value).parts and path.is_relative_to(root / "build") and path != root / "build", "output-must-be-below-build")
    for parent in (*reversed(path.parents), path):
        require(not parent.is_symlink(), "symlink-output-forbidden")
    return path


def operator_environment():
    return {"HOME": str(Path.home()), "PATH": SAFE_PATH, "LANG": "en_US.UTF-8",
            "GH_HOST": "github.com", "GH_PROMPT_DISABLED": "1"}


def source_check(root, source):
    require(isinstance(source, str) and re.fullmatch(r"[0-9a-f]{40}", source) is not None, "full-source-sha-required")
    environment = {**operator_environment(), "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": os.devnull}
    def git(*arguments):
        result = subprocess.run(["git", "--no-optional-locks", "--no-replace-objects", "-c", "core.fsmonitor=false",
                                 "-C", str(root), *arguments], env=environment, stdout=subprocess.PIPE,
                                stderr=subprocess.DEVNULL, timeout=30, check=False)
        require(result.returncode == 0, "source-check-failed")
        return result.stdout
    require(git("rev-parse", "HEAD").strip() == source.encode(), "source-sha-mismatch")
    require(not git("status", "--porcelain=v1", "--untracked-files=all"), "clean-committed-source-required")


def load_lock():
    lock, digest = read_json(LOCK)
    version = lock.get("version")
    require(lock.get("schemaVersion") == 1 and lock.get("repository") == "actions/runner"
            and lock.get("platform") == "osx-arm64" and isinstance(version, str)
            and re.fullmatch(r"2\.\d+\.\d+", version) is not None, "invalid-runner-lock")
    name = "actions-runner-osx-arm64-" + version + ".tar.gz"
    require(lock.get("fileName") == name and lock.get("url") == "https://github.com/actions/runner/releases/download/v" + version + "/" + name
            and type(lock.get("sizeBytes")) is int and 0 < lock["sizeBytes"] <= 512 * 1024 * 1024
            and isinstance(lock.get("sha256"), str) and re.fullmatch(r"[0-9a-f]{64}", lock["sha256"]), "invalid-runner-lock")
    return lock, digest


def child_environment(output, source, parent):
    environment = {"HOME": str(output / "home"), "TMPDIR": str(output / "tmp") + "/", "PATH": SAFE_PATH,
                   "LANG": "en_US.UTF-8", "SHELL": "/bin/bash", "GRADLE_USER_HOME": str(output / "gradle"),
                   "KONAN_DATA_DIR": str(output / "konan"), "ONDEVICE_LOCAL_APPLE_SOURCE_SHA": source}
    candidates = {name: parent[name] for name in TOOLCHAINS if name in parent}
    sdk = Path.home() / "Library/Android/sdk"
    if "ANDROID_HOME" not in candidates and sdk.is_dir():
        candidates["ANDROID_HOME"] = str(sdk)
    if "ANDROID_SDK_ROOT" not in candidates and "ANDROID_HOME" in candidates:
        candidates["ANDROID_SDK_ROOT"] = candidates["ANDROID_HOME"]
    for name, value in candidates.items():
        require(isinstance(value, str) and value.startswith("/") and not any(character in value for character in "\r\n\0")
                and Path(value).is_dir(), "invalid-toolchain-directory")
        environment[name] = value
    return environment


def make_plan(output, source, nonce, lock, lock_digest, environment_digest, work_digest):
    label = "ondevice-ai-apple-" + source
    name = "ondevice-ai-" + source[:12] + "-" + nonce
    return {"schemaVersion": 1, "kind": "review-one-local-apple-job", "sourceSha": source, "repository": REPOSITORY,
            "branch": "main", "workflow": ".github/workflows/ci.yml", "runnerLabel": label, "runnerName": name,
            "nonce": nonce, "outputDirectory": str(output), "asset": lock, "assetLockSha256": lock_digest,
            "environmentSha256": environment_digest, "workdirSha256": work_digest,
            "configure": ["./config.sh", "--unattended", "--url", REPOSITORY_URL, "--name", name,
                          "--work", str(output / "work"), "--labels", label, "--ephemeral", "--no-default-labels", "--disableupdate"],
            "listen": ["./bin/Runner.Listener", "run", "--once"], "tokenEnvironment": "ACTIONS_RUNNER_INPUT_TOKEN",
            "cleanup": "ephemeral-auto-deregister-or-delete-exact-owned-id",
            "controls": {"registrationPerformed": False, "runnerLaunched": False, "osServiceInstalled": False,
                         "signingSecretsProvided": False, "providerSecretsProvided": False, "ciSuccessVerified": False}}


def prepare(output, source, root=ROOT, parent=None):
    source_check(root, source)
    lock, lock_digest = load_lock()
    output = below_build(root, output)
    require(not output.exists(), "new-output-required")
    output.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    output.mkdir(mode=0o700)
    for name in ("home", "tmp", "work", "gradle", "konan"):
        (output / name).mkdir(mode=0o700)
    environment = child_environment(output, source, os.environ if parent is None else parent)
    work = {"directory": str(output / "work"), "private": True, "overwriteExistingProject": False}
    write_new(output / "environment.json", environment)
    write_new(output / "workdir.json", work)
    plan = make_plan(output, source, uuid.uuid4().hex[:12], lock, lock_digest,
                     hashlib.sha256(encoded(environment)).hexdigest(), hashlib.sha256(encoded(work)).hexdigest())
    write_new(output / "plan.json", plan)
    return {"status": "prepared-for-review", "plan": str(output / "plan.json"), "planSha256": hashlib.sha256(encoded(plan)).hexdigest(),
            "sourceSha": source, "runnerLabel": plan["runnerLabel"], **plan["controls"]}


def approved_plan(path, expected_digest, confirmed, root=ROOT):
    require(confirmed is True and isinstance(expected_digest, str) and re.fullmatch(r"[0-9a-f]{64}", expected_digest), "explicit-plan-approval-required")
    output = below_build(root, Path(path).parent)
    metadata = output.stat()
    require(metadata.st_uid == os.getuid() and metadata.st_mode & 0o077 == 0, "private-output-required")
    plan, actual = read_json(output / "plan.json", private=True)
    require(actual == expected_digest and Path(path) == output / "plan.json", "approved-plan-sha-mismatch")
    source_check(root, plan.get("sourceSha"))
    require(isinstance(plan.get("nonce"), str) and re.fullmatch(r"[0-9a-f]{12}", plan["nonce"]), "invalid-plan-nonce")
    environment, environment_digest = read_json(output / "environment.json", private=True)
    work, work_digest = read_json(output / "workdir.json", private=True)
    require(work == {"directory": str(output / "work"), "private": True, "overwriteExistingProject": False}, "invalid-work-directory")
    expected_environment = child_environment(output, plan["sourceSha"], {key: value for key, value in environment.items() if key in TOOLCHAINS})
    require(environment == expected_environment, "unexpected-runner-environment")
    lock, lock_digest = load_lock()
    require(plan == make_plan(output, plan["sourceSha"], plan["nonce"], lock, lock_digest, environment_digest, work_digest), "plan-contract-changed")
    return plan, environment, output


def api(method, route):
    result = subprocess.run(["gh", "api", "--hostname", "github.com", "--include", "--method", method, route],
                            env=operator_environment(), stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=45, check=False)
    require(len(result.stdout) <= 1024 * 1024, "github-api-response-too-large")
    response = result.stdout.replace(b"\r\n", b"\n")
    headers, separator, body = response.partition(b"\n\n")
    match = re.match(rb"HTTP/\S+ ([0-9]{3})(?: |\n|$)", headers)
    require(separator and match is not None, "github-api-status-required")
    status = int(match[1])
    require(status in {200, 201, 204, 404}, "github-api-failed")
    require(result.returncode == 0 or status == 404, "github-api-failed")
    value = json.loads(body) if body.strip() else {}
    require(isinstance(value, dict), "github-api-object-required")
    return status, value


def download(lock, destination):
    descriptor = os.open(destination, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "wb") as output, urllib.request.urlopen(lock["url"], timeout=60) as response:
        total = 0
        deadline = time.monotonic() + 300
        while piece := response.read(1024 * 1024):
            total += len(piece)
            require(total <= lock["sizeBytes"] and time.monotonic() < deadline, "runner-download-exceeded-bound")
            output.write(piece)


def extract_runner(archive, destination, lock):
    require(hasattr(tarfile, "data_filter"), "python-tar-data-filter-required")
    require(not archive.is_symlink() and archive.is_file() and archive.stat().st_size == lock["sizeBytes"], "runner-archive-size-mismatch")
    digest = hashlib.sha256()
    with archive.open("rb") as source:
        for piece in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(piece)
    require(digest.hexdigest() == lock["sha256"], "runner-archive-checksum-mismatch")
    require(not destination.exists(), "new-runner-directory-required")
    destination.mkdir(mode=0o700)
    with tarfile.open(archive, "r:gz") as source:
        entries = source.getmembers()
        require(len(entries) <= 100000 and sum(entry.size for entry in entries if entry.isfile()) <= 2 * 1024 ** 3,
                "runner-archive-inventory-exceeds-bound")
        source.extractall(destination, members=entries, filter=tarfile.data_filter)
    for relative in ("config.sh", "bin/Runner.Listener"):
        path = destination / relative
        require(not path.is_symlink() and path.is_file() and path.stat().st_mode & stat.S_IXUSR, "runner-entrypoint-missing")


def process(arguments, directory, environment, seconds):
    child = subprocess.Popen(arguments, cwd=directory, env=environment, stdin=subprocess.DEVNULL,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
    try:
        return child.wait(timeout=seconds)
    except BaseException:
        if child.poll() is None:
            try:
                os.killpg(child.pid, signal.SIGTERM)
                time.sleep(2)
                os.killpg(child.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            finally:
                child.wait(timeout=5)
        raise RunnerError("owned-runner-process-interrupted-or-timed-out") from None


def registered_identity(directory, plan):
    settings, _ = read_json(directory / ".runner")
    identity = settings.get("agentId")
    require(type(identity) is int and identity > 0 and settings.get("agentName") == plan["runnerName"]
            and settings.get("gitHubUrl") == REPOSITORY_URL and settings.get("ephemeral") is True
            and settings.get("disableUpdate") is True and settings.get("workFolder") == str(Path(plan["outputDirectory"]) / "work"),
            "registered-runner-identity-mismatch")
    return identity


def verify_remote_runner(value, identity, plan):
    labels = value.get("labels")
    require(value.get("id") == identity and value.get("name") == plan["runnerName"] and isinstance(labels, list)
            and all(isinstance(row, dict) for row in labels)
            and [row.get("name") for row in labels] == [plan["runnerLabel"]], "remote-owned-runner-mismatch")


def _execute(path, expected_digest, confirmed, root, begin_cleanup):
    plan, environment, output = approved_plan(path, expected_digest, confirmed, root)
    require(sys.platform == "darwin" and platform.machine() == "arm64", "macos-arm64-required")
    require(hasattr(tarfile, "data_filter"), "python-tar-data-filter-required")
    write_new(output / "execution-started.json", {"planSha256": expected_digest, "sourceSha": plan["sourceSha"]})
    state = {"status": "failed", "phase": "preflight", "planSha256": expected_digest, "sourceSha": plan["sourceSha"],
             "registrationAttempted": False, "registeredRunnerId": None, "runnerLaunched": False,
             "remoteCleanup": "not-needed", "localCredentialFilesRemoved": False, "privateDirectoriesRemoved": False,
             "osServiceInstalled": False, "signingSecretsProvided": False, "providerSecretsProvided": False,
             "ciSuccessVerified": False}
    directory = output / "runner"
    initial_output = output.stat()
    try:
        status, repository = api("GET", "repos/" + REPOSITORY)
        require(status == 200 and repository.get("full_name", "").casefold() == REPOSITORY.casefold()
                and repository.get("private") is True and repository.get("permissions", {}).get("admin") is True,
                "private-repository-admin-required")
        status, remote = api("GET", "repos/" + REPOSITORY + "/git/ref/heads/main")
        require(status == 200 and remote.get("object", {}).get("sha") == plan["sourceSha"], "remote-main-source-mismatch")
        state["phase"] = "verified-runner-download"
        archive = output / plan["asset"]["fileName"]
        download(plan["asset"], archive)
        extract_runner(archive, directory, plan["asset"])
        state["phase"] = "registration"
        status, registration = api("POST", "repos/" + REPOSITORY + "/actions/runners/registration-token")
        token = registration.get("token")
        require(status == 201 and isinstance(token, str) and 0 < len(token) <= 8192 and token == token.strip()
                and not any(character in token for character in "\r\n\0"), "registration-token-required")
        registration_environment = {**environment, "ACTIONS_RUNNER_INPUT_TOKEN": token}
        state["registrationAttempted"] = True
        try:
            require(process(plan["configure"], directory, registration_environment, 180) == 0, "runner-registration-failed")
        finally:
            registration_environment.clear()
            registration.clear()
            token = None
        state["registeredRunnerId"] = registered_identity(directory, plan)
        write_new(output / "registered.json", {"id": state["registeredRunnerId"], "name": plan["runnerName"],
                                               "repository": REPOSITORY, "sourceSha": plan["sourceSha"]})
        status, remote_runner = api("GET", "repos/" + REPOSITORY + "/actions/runners/" + str(state["registeredRunnerId"]))
        require(status == 200, "registered-runner-not-found")
        verify_remote_runner(remote_runner, state["registeredRunnerId"], plan)
        state["phase"] = "one-job-listener"
        state["runnerLaunched"] = True
        state["listenerExitCode"] = process(plan["listen"], directory, environment, 7200)
        require(state["listenerExitCode"] == 0, "one-job-listener-failed")
        state["status"] = "local-runner-session-ended"
    except (Exception, KeyboardInterrupt) as error:
        state["failure"] = str(error) if isinstance(error, RunnerError) else "local-runner-operation-failed"
    finally:
        try:
            begin_cleanup()
        except KeyboardInterrupt:
            # If the first signal arrived just before the cleanup flag was set,
            # the handler has now noted it and a repeated flag assignment is safe.
            begin_cleanup()
        if state["registrationAttempted"]:
            if state["registeredRunnerId"] is None:
                try:
                    state["registeredRunnerId"] = registered_identity(directory, plan)
                except (OSError, ValueError):
                    state["remoteCleanup"] = "unknown-registration-state"
            if state["registeredRunnerId"] is not None:
                try:
                    route = "repos/" + REPOSITORY + "/actions/runners/" + str(state["registeredRunnerId"])
                    status, remote_runner = api("GET", route)
                    if status == 404:
                        state["remoteCleanup"] = "already-unregistered"
                    else:
                        verify_remote_runner(remote_runner, state["registeredRunnerId"], plan)
                        require(api("DELETE", route)[0] == 204, "owned-runner-delete-failed")
                        state["remoteCleanup"] = "deleted-exact-owned-id"
                except (Exception, KeyboardInterrupt):
                    state["remoteCleanup"] = "failed-owned-id-cleanup"
            if state["remoteCleanup"] not in {"already-unregistered", "deleted-exact-owned-id"}:
                state["status"] = "failed"
        output_safe = False
        try:
            current = output.lstat()
            require(stat.S_ISDIR(current.st_mode) and current.st_uid == os.getuid() and current.st_mode & 0o077 == 0
                    and (current.st_dev, current.st_ino) == (initial_output.st_dev, initial_output.st_ino), "owned-profile-directory-changed")
            output_safe = True
            # Every target was newly created below this private profile; never
            # remove the user's normal checkout, HOME, SDK, or shared caches.
            for name in ("runner", "home", "tmp", "work", "gradle", "konan"):
                owned = output / name
                if owned.is_symlink() or owned.is_file():
                    owned.unlink()
                elif owned.exists():
                    shutil.rmtree(owned)
            state["localCredentialFilesRemoved"] = True
            state["privateDirectoriesRemoved"] = True
        except (OSError, RunnerError, KeyboardInterrupt):
            state["localCredentialFilesRemoved"] = False
            state["status"] = "failed"
        state["cleanupNeeded"] = state["remoteCleanup"] in {"unknown-registration-state", "failed-owned-id-cleanup"} or not state["localCredentialFilesRemoved"]
        state["resultFileWritten"] = False
        if output_safe:
            try:
                state["resultFileWritten"] = True
                write_new(output / "execution-result.json", state)
            except OSError:
                state["resultFileWritten"] = False
                state["status"] = "failed"
    return state


def execute(path, expected_digest, confirmed, root=ROOT):
    require(threading.current_thread() is threading.main_thread(), "main-thread-execution-required")
    interrupted = False
    cleaning = False
    def begin_cleanup():
        nonlocal cleaning
        cleaning = True
    def interrupt(_number, _frame):
        nonlocal interrupted
        if not interrupted:
            interrupted = True
            if not cleaning:
                raise KeyboardInterrupt()
    previous = {number: signal.getsignal(number) for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP)}
    try:
        for number in previous:
            signal.signal(number, interrupt)
        return _execute(path, expected_digest, confirmed, root, begin_cleanup)
    finally:
        for number, handler in previous.items():
            signal.signal(number, handler)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="mode", required=True)
    for mode in ("prepare", "dry-run"):
        command = commands.add_parser(mode)
        command.add_argument("--output", type=Path, required=True)
        command.add_argument("--source-sha", required=True)
    execute_parser = commands.add_parser("execute")
    execute_parser.add_argument("--plan", type=Path, required=True)
    execute_parser.add_argument("--approve-plan-sha256", required=True)
    execute_parser.add_argument("--confirm-one-local-job", action="store_true")
    args = parser.parse_args(argv)
    try:
        if args.mode in {"prepare", "dry-run"}:
            result = prepare(args.output, args.source_sha)
        else:
            result = execute(args.plan, args.approve_plan_sha256, args.confirm_one_local_job)
        print(json.dumps(result, sort_keys=True))
        return 0 if result["status"] in {"prepared-for-review", "local-runner-session-ended"} else 1
    except (RunnerError, OSError, ValueError, subprocess.SubprocessError, KeyboardInterrupt):
        print(json.dumps({"status": "rejected", "externalRegistrationStateNotVerified": True,
                          "classification": "local-runner-plan-or-execution-failed"}), file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
