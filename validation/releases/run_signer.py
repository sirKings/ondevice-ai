#!/usr/bin/env python3
"""Run only the isolated core Gradle signer. Never prints credentials or child logs."""

import argparse
import json
import os
from pathlib import Path
import re
import resource
import signal
import stat
import subprocess

import prepare_bundle as bundle
import signing_workspace as workspace_files


REPO = Path(__file__).resolve().parents[2]
KEY_ENV, PASSWORD_ENV = "MAVEN_SIGNING_KEY", "MAVEN_SIGNING_PASSWORD"
MAX_KEY_CHARS = 64 * 1024
MAX_PASSWORD_CHARS = 4096
TIMEOUT_SECONDS = 180


class SignerError(ValueError):
    pass


def require(condition, classification):
    if not condition:
        raise SignerError(classification)


def private_external_directory(value):
    path = bundle.safe_path(value, existing=True)
    require(path.is_dir() and not path.is_relative_to(REPO.resolve()), "private_cache_must_be_outside_repository")
    require(re.fullmatch(r"[A-Za-z0-9_./-]+", str(path)), "simple_private_cache_path_required")
    for ancestor in path.parents:
        info = ancestor.stat()
        require(info.st_uid in {0, os.geteuid()}, "private_cache_ancestor_owner_rejected")
        sticky_root = info.st_uid == 0 and bool(info.st_mode & stat.S_ISVTX)
        require(not info.st_mode & 0o022 or sticky_root, "writable_private_cache_ancestor_rejected")
    with workspace_files.Directory(path) as directory:
        info = os.fstat(directory.fd)
        require(info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) == 0o700, "private_cache_permissions_required")
        directory.recheck()
    return path


def run(workspace, manifest_sha256, fingerprint, gradle_home, project_cache):
    require(isinstance(manifest_sha256, str) and re.fullmatch(r"[0-9a-f]{64}", manifest_sha256), "full_manifest_sha256_required")
    require(isinstance(fingerprint, str) and re.fullmatch(r"[0-9A-F]{40}", fingerprint), "full_primary_fingerprint_required")
    selected = bundle.output_path(workspace, new=False)
    gradle_home, project_cache = private_external_directory(gradle_home), private_external_directory(project_cache)
    require(gradle_home != project_cache and not gradle_home.is_relative_to(project_cache)
            and not project_cache.is_relative_to(gradle_home), "separate_private_caches_required")
    for name in ("init.gradle", "init.gradle.kts", "init.d", "gradle.properties"):
        path = gradle_home / name
        require(not path.exists() and not path.is_symlink(), "external_gradle_configuration_rejected")
    require((gradle_home / "wrapper/dists").is_dir(), "prewarm_wrapper_without_secrets_first")
    signer = REPO / "validation/releases/signer"
    expected_sources = {"settings.gradle.kts", "build.gradle.kts", "gradle.properties"}
    require({path.name for path in signer.iterdir()} == expected_sources, "unexpected_signer_source_entry")
    require(all(path.is_file() and not path.is_symlink() and path.stat().st_nlink == 1 for path in signer.iterdir()),
            "unsafe_signer_source_entry")
    key, password = os.environ.pop(KEY_ENV, None), os.environ.pop(PASSWORD_ENV, None)
    require(isinstance(key, str) and 0 < len(key) <= MAX_KEY_CHARS and "\0" not in key, "signing_key_secret_missing_or_invalid")
    require(isinstance(password, str) and 0 < len(password) <= MAX_PASSWORD_CHARS and "\0" not in password,
            "signing_password_secret_missing_or_invalid")
    environment = {name: os.environ[name] for name in ("PATH", "HOME", "JAVA_HOME") if name in os.environ}
    require(bool(environment.get("PATH")) and bool(environment.get("JAVA_HOME")), "trusted_java_environment_required")
    environment.update({"LC_ALL": "C", "LANG": "C", "GRADLE_USER_HOME": str(gradle_home),
                        KEY_ENV: key, PASSWORD_ENV: password})
    jvm_safety = "-XX:-HeapDumpOnOutOfMemoryError -XX:-CreateCoredumpOnCrash -XX:ErrorFile=" + str(project_cache / "hs_err_pid%p.log")
    environment["JAVA_OPTS"] = jvm_safety  # Fixed trusted flags, never inherited caller options.
    command = [str(REPO / "gradlew"), "-p", str(REPO / "validation/releases/signer"), "signReleaseFiles",
               "--offline", "--no-daemon", "--no-configuration-cache", "--no-build-cache", "--no-watch-fs",
               "--console=plain", "--quiet", "--project-cache-dir", str(project_cache),
               "-Psigning.workspace=" + str(selected), "-Psigning.workspaceManifestSha256=" + manifest_sha256,
               "-Psigning.expectedFingerprint=" + fingerprint,
               "-Dorg.gradle.jvmargs=-Xmx256m -Dfile.encoding=UTF-8 " + jvm_safety]
    process = None
    try:
        # The child receives secrets only through its environment. No child output
        # is forwarded: failure messages from third-party key parsers may echo input.
        _, hard = resource.getrlimit(resource.RLIMIT_CORE)
        resource.setrlimit(resource.RLIMIT_CORE, (0, hard))
        process = subprocess.Popen(command, cwd=signer, env=environment,
                                   stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                                   start_new_session=True)
        code = process.wait(timeout=TIMEOUT_SECONDS)
    except subprocess.TimeoutExpired:
        if process is not None and process.poll() is None:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait(timeout=5)
        raise SignerError("isolated_signer_timed_out") from None
    except OSError:
        if process is not None and process.poll() is None:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait(timeout=5)
        raise SignerError("isolated_signer_could_not_start") from None
    except BaseException:
        if process is not None and process.poll() is None:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait(timeout=5)
        raise
    finally:
        environment.pop(KEY_ENV, None)
        environment.pop(PASSWORD_ENV, None)
    require(code == 0, "isolated_signer_failed")
    return {"status": "isolated-signing-command-completed", "signaturesVerified": False,
            "privateKeyFileWrittenByWrapper": False, "childLogsForwarded": False,
            "publicationPerformed": False, "publicationAuthorized": False, "uploadReady": False}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", required=True)
    parser.add_argument("--manifest-sha256", required=True)
    parser.add_argument("--fingerprint", required=True)
    parser.add_argument("--gradle-home", required=True)
    parser.add_argument("--project-cache", required=True)
    args = parser.parse_args(argv)
    try:
        result = run(args.workspace, args.manifest_sha256, args.fingerprint, args.gradle_home, args.project_cache)
    except Exception as error:
        result = {"status": "failed", "classification": str(error) if isinstance(error, SignerError) else "isolated_signer_rejected"}
        print(json.dumps(result, sort_keys=True))
        return 2
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
