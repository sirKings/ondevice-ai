#!/usr/bin/env python3
"""Create a maintainer key interactively in a new, private home outside source trees.

Never accepts a passphrase, exports a private key, signs artifacts or contacts a
keyserver. Run manually in a terminal so GnuPG's Pinentry owns passphrase entry.
"""

import argparse
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys


REPO = Path(__file__).resolve().parents[2]
USER_ID = "sirKings"
ALGORITHM, USAGE, EXPIRY = "rsa3072", "cert,sign", "1y"


class KeySetupError(ValueError):
    pass


def require(condition, classification):
    if not condition:
        raise KeySetupError(classification)


def validate_home(value):
    path = Path(value)
    require(path.is_absolute() and ".." not in path.parts, "absolute_home_without_parent_segments_required")
    require(not any(p.is_symlink() for p in (path, *path.parents)), "symlink_home_path_rejected")
    require(not path.exists(), "new_home_required")
    canonical = path.resolve()
    require(not canonical.is_relative_to(REPO.resolve()), "key_home_must_be_outside_repository")
    for parent in canonical.parents:
        require(not (parent / ".git").exists() and not (parent / ".git").is_symlink(),
                "key_home_must_be_outside_source_trees")
        if parent.exists():
            require(parent.is_dir(), "home_parent_must_be_directory")
            metadata = parent.stat()
            require(metadata.st_uid in {0, os.geteuid()}, "home_ancestor_owner_rejected")
            shared = bool(metadata.st_mode & 0o022)
            # Permit root-owned sticky temporary ancestors only when the direct
            # parent is already private. Never create directly in a shared parent.
            sticky_ancestor = parent != canonical.parent and metadata.st_uid == 0 and bool(metadata.st_mode & stat.S_ISVTX)
            require(not shared or sticky_ancestor, "writable_home_ancestor_rejected")
    require(canonical.parent.is_dir(), "existing_direct_parent_required")
    require(canonical.parent.stat().st_uid == os.geteuid(), "home_parent_must_be_owned_by_current_user")
    return canonical


def generation_command(executable, home):
    return [executable, "--no-options", "--homedir", str(home),
            "--pinentry-mode", "ask", "--no-auto-key-retrieve", "--disable-dirmngr",
            "--quick-generate-key", USER_ID, ALGORITHM, USAGE, EXPIRY]


def plan(home):
    validate_home(home)
    require(shutil.which("gpg") is not None, "gpg_not_available")
    return {"status": "key-setup-plan", "userId": USER_ID, "algorithm": ALGORITHM,
            "usage": USAGE.split(","), "expiry": EXPIRY, "interactivePinentryRequired": True,
            "keyGenerationPerformed": False, "privateKeyExported": False,
            "signingPerformed": False, "networkPerformed": False}


def create(home):
    # Validate before any writes, and never offer batch/loopback/passphrase flags.
    planned = plan(home)
    require(sys.stdin.isatty() and sys.stdout.isatty(), "run_manually_in_interactive_terminal")
    executable = shutil.which("gpg")
    require(executable is not None, "gpg_not_available")
    target = validate_home(home)
    target.mkdir(mode=0o700)
    require(stat.S_IMODE(target.stat().st_mode) == 0o700, "private_home_permissions_required")
    environment = os.environ.copy()
    environment["GNUPGHOME"] = str(target)
    try:
        environment["GPG_TTY"] = os.ttyname(sys.stdin.fileno())
        result = subprocess.run(generation_command(executable, target), env=environment, check=False)
    except (OSError, KeyboardInterrupt):
        # Retain even an interrupted home: it may contain a new key/revocation certificate.
        raise KeySetupError("key_generation_interrupted_home_retained") from None
    require(result.returncode == 0, "key_generation_failed_home_retained")
    return {**planned, "status": "key-generation-command-completed",
            "keyGenerationPerformed": True, "publicCertificateInspectionRequired": True,
            "backupAndRevocationReviewRequired": True, "publicationAuthorized": False}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("plan", "create"))
    parser.add_argument("--home", required=True, help="New absolute GnuPG home outside every source tree")
    args = parser.parse_args(argv)
    try:
        result = plan(args.home) if args.action == "plan" else create(args.home)
    except (KeySetupError, OSError):
        # Filesystem/GPG exception text can contain user paths or terminal output.
        error = sys.exception()
        classification = str(error) if isinstance(error, KeySetupError) else "key_setup_filesystem_error"
        print(json.dumps({"status": "failed", "classification": classification}))
        return 1
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
