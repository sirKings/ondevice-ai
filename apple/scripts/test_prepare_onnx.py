"""Offline retained-notice checks; no runtime download, extraction or model execution."""

import ast
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import tempfile
import unittest
from unittest import mock
import zipfile


SCRIPT = Path(__file__).with_name("prepare-onnx.py")
ROOT = SCRIPT.parents[2]
RESOURCES = Path("apple/Sources/OnDeviceAIOnnx/Resources")
SPEC = importlib.util.spec_from_file_location("prepare_onnx", SCRIPT)
onnx = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(onnx)
EXPECTED_PINS = {
    "LICENSE": (1094, "c250d6278f0b47a6439fb7592b08b58a55eb9f535aa49a1db63211c3f982b674"),
    "ThirdPartyNotices.txt": (331175, "fb0af774b4d7cffc5b9d046f2aaeade2f37df2f80abf8033c95dfffcc77a8866"),
}
FIXTURES = {"LICENSE": b"Authored license fixture.\r\nSecond line.\r\n",
            "ThirdPartyNotices.txt": b"Authored third-party fixture.\r\nSecond line.\r\n"}


def archive(entries):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as zipped:
        for name, data in entries.items():
            zipped.writestr(name, data)
    output.seek(0)
    return zipfile.ZipFile(output)


def snapshot(root):
    """Record bytes and mtimes without following symlinks or reading special files."""
    paths = {root}
    for directory, directories, files in os.walk(root, followlinks=False):
        paths.update(Path(directory) / name for name in directories + files)
    result = {}
    for path in paths:
        metadata = path.lstat()
        content = path.read_bytes() if stat.S_ISREG(metadata.st_mode) else None
        link = os.readlink(path) if stat.S_ISLNK(metadata.st_mode) else None
        result[str(path.relative_to(root))] = (metadata.st_mode, metadata.st_size,
                                               metadata.st_mtime_ns, content, link)
    return result


class RetainedNoticeTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.notices = self.root / "Resources"
        self.notices.mkdir()
        for name, data in FIXTURES.items():
            (self.notices / name).write_bytes(data)
        pins = {name: (len(data), hashlib.sha256(data).hexdigest()) for name, data in FIXTURES.items()}
        patch = mock.patch.dict(onnx.NOTICE_PINS, pins, clear=True)
        patch.start()
        self.addCleanup(patch.stop)

    def verify(self, notices=None, entries=None):
        with archive(FIXTURES if entries is None else entries) as zipped:
            return onnx.verify_retained_notices(self.notices if notices is None else notices, zipped)

    def assert_rejected_without_mutation(self, notices=None, entries=None):
        before = snapshot(self.root)
        with self.assertRaises(SystemExit):
            self.verify(notices, entries)
        self.assertEqual(before, snapshot(self.root))

    def test_valid_original_crlf_notices_are_read_only_and_keep_mtimes(self):
        before = snapshot(self.root)
        with mock.patch.object(Path, "mkdir", side_effect=AssertionError("No source directory writes")), \
                mock.patch.object(Path, "write_bytes", side_effect=AssertionError("No source file writes")), \
                mock.patch.object(onnx.os, "open", wraps=os.open) as opened:
            self.assertIsNone(self.verify())
        self.assertEqual(before, snapshot(self.root))
        writing = os.O_WRONLY | os.O_RDWR | os.O_CREAT | os.O_TRUNC | os.O_APPEND
        self.assertEqual(3, len(opened.call_args_list))
        self.assertTrue(all(call.args[1] & writing == 0 for call in opened.call_args_list))

    def test_normalized_or_altered_retained_bytes_are_rejected_without_repair(self):
        for changed in (FIXTURES["LICENSE"].replace(b"\r\n", b"\n"), b"X" + FIXTURES["LICENSE"][1:]):
            with self.subTest(changed=changed):
                (self.notices / "LICENSE").write_bytes(changed)
                self.assert_rejected_without_mutation()

    def test_missing_notice_is_not_recreated(self):
        (self.notices / "ThirdPartyNotices.txt").unlink()
        self.assert_rejected_without_mutation()

    def test_missing_non_directory_or_symlink_directory_is_rejected(self):
        ordinary = self.root / "ordinary-file"
        ordinary.write_bytes(b"not a directory")
        linked = self.root / "linked-directory"
        linked.symlink_to(self.notices, target_is_directory=True)
        for path in (self.root / "missing-directory", ordinary, linked):
            with self.subTest(path=path.name):
                self.assert_rejected_without_mutation(path)

    def test_symlink_directory_or_fifo_notice_file_is_rejected_without_following(self):
        for kind in ("symlink", "directory", "fifo"):
            if kind == "fifo" and not hasattr(os, "mkfifo"):
                continue
            with self.subTest(kind=kind):
                resources = self.root / kind
                resources.mkdir()
                for name, data in FIXTURES.items():
                    (resources / name).write_bytes(data)
                target = resources / "LICENSE"
                target.unlink()
                if kind == "symlink":
                    target.symlink_to(self.notices / "LICENSE")
                elif kind == "directory":
                    target.mkdir()
                else:
                    os.mkfifo(target)
                self.assert_rejected_without_mutation(resources)

    def test_archive_notice_pins_cannot_be_replaced_by_matching_modified_retained_bytes(self):
        changed = {**FIXTURES, "LICENSE": b"X" + FIXTURES["LICENSE"][1:]}
        (self.notices / "LICENSE").write_bytes(changed["LICENSE"])
        self.assert_rejected_without_mutation(entries=changed)

    def test_missing_or_wrong_size_archive_notice_is_rejected(self):
        for entries in ({"LICENSE": FIXTURES["LICENSE"]}, {**FIXTURES, "LICENSE": b"oversize" * 20}):
            with self.subTest(names=tuple(entries)):
                self.assert_rejected_without_mutation(entries=entries)


class RetainedNoticePolicyTests(unittest.TestCase):
    def test_notice_pins_match_the_independently_retained_native_inventory(self):
        inventory = json.loads((ROOT / "validation/dependencies/native-components.json").read_bytes())
        component = next(row for row in inventory["components"] if row["id"] == "onnxruntime-apple")
        self.assertEqual(onnx.OUTER, component["outerArchive"]["sha256"])
        self.assertEqual(EXPECTED_PINS, {
            row["outerArchiveMember"]: (row["sizeBytes"], row["sha256"])
            for row in component["retainedNotices"]
        })

    def test_original_notice_pins_match_the_retained_resource_bytes(self):
        self.assertEqual(EXPECTED_PINS, onnx.NOTICE_PINS)
        entries = {}
        for name, (size, checksum) in EXPECTED_PINS.items():
            path = ROOT / RESOURCES / name
            self.assertFalse(path.is_symlink())
            entries[name] = path.read_bytes()
            self.assertEqual(size, len(entries[name]))
            self.assertEqual(checksum, hashlib.sha256(entries[name]).hexdigest())
        before = {name: (ROOT / RESOURCES / name).stat().st_mtime_ns for name in entries}
        with archive(entries) as zipped:
            onnx.verify_retained_notices(ROOT / RESOURCES, zipped)
        self.assertEqual(before, {name: (ROOT / RESOURCES / name).stat().st_mtime_ns for name in entries})

    def test_caller_always_verifies_notices_after_the_outer_archive_pin(self):
        main = next(node for node in ast.parse(SCRIPT.read_text()).body
                    if isinstance(node, ast.FunctionDef) and node.name == "main")
        guard = next(node for node in ast.walk(main) if isinstance(node, ast.If)
                     and ast.unparse(node.test) == "archive.stat().st_size != ARCHIVE_BYTES or digest(archive) != OUTER")
        self.assertEqual("sys.exit", ast.unparse(guard.body[0].value.func))
        opened = next(node for node in ast.walk(main) if isinstance(node, ast.With)
                      and any(ast.unparse(item.context_expr) == "zipfile.ZipFile(archive)" for item in node.items))
        verify = opened.body[0].value
        self.assertEqual("verify_retained_notices", ast.unparse(verify.func))
        self.assertEqual("package / 'Sources/OnDeviceAIOnnx/Resources'", ast.unparse(verify.args[0]))
        self.assertEqual("source", ast.unparse(verify.args[1]))
        self.assertLess(guard.lineno, opened.lineno)
        self.assertEqual(1, sum(isinstance(node, ast.Call) and ast.unparse(node.func) == "verify_retained_notices"
                                for node in ast.walk(main)))
        self.assertNotIn("write_bytes", ast.unparse(main))


@unittest.skipUnless(shutil.which("git"), "Git is required for fresh-checkout line-ending fixtures")
class GitNoticeCheckoutTests(unittest.TestCase):
    def git(self, repo, *arguments):
        env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
        env.update(GIT_CONFIG_NOSYSTEM="1", GIT_CONFIG_GLOBAL=os.devnull, GIT_OPTIONAL_LOCKS="0")
        return subprocess.run(["git", "-c", "core.hooksPath=" + os.devnull, "-C", str(repo), *arguments],
                              env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True, timeout=30).stdout

    def test_old_normalized_checkout_becomes_dirty_when_preparation_rewrites_original_bytes(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary).resolve()
            source, checkout = root / "source", root / "checkout"
            source.mkdir()
            self.git(source, "init", "--quiet")
            self.git(source, "config", "user.name", "Fixture")
            self.git(source, "config", "user.email", "fixture@example.invalid")
            self.git(source, "config", "core.autocrlf", "false")
            (source / ".gitattributes").write_text("* text=auto eol=lf\n")
            resources = source / RESOURCES
            resources.mkdir(parents=True)
            for name, data in FIXTURES.items():
                (resources / name).write_bytes(data.replace(b"\r\n", b"\n"))
            self.git(source, "add", ".")
            self.git(source, "commit", "--quiet", "-m", "old normalized fixture")
            self.git(root, "clone", "--quiet", "--no-hardlinks", str(source), str(checkout))
            self.git(checkout, "config", "core.autocrlf", "false")
            self.assertEqual(b"", self.git(checkout, "status", "--porcelain=v1"))
            for name, data in FIXTURES.items():
                (checkout / RESOURCES / name).write_bytes(data)
            changes = self.git(checkout, "status", "--porcelain=v1").decode().splitlines()
            self.assertEqual({" M " + (RESOURCES / name).as_posix() for name in FIXTURES}, set(changes))

    def test_original_bytes_survive_fresh_checkouts_with_all_autocrlf_modes(self):
        entries = {name: (ROOT / RESOURCES / name).read_bytes() for name in EXPECTED_PINS}
        attributes = (ROOT / ".gitattributes").read_bytes()
        with tempfile.TemporaryDirectory() as temporary:
            for mode in ("false", "input", "true"):
                with self.subTest(core_autocrlf=mode):
                    root = Path(temporary).resolve() / mode
                    source, checkout = root / "source", root / "checkout"
                    source.mkdir(parents=True)
                    self.git(source, "init", "--quiet")
                    self.git(source, "config", "user.name", "Fixture")
                    self.git(source, "config", "user.email", "fixture@example.invalid")
                    self.git(source, "config", "core.autocrlf", mode)
                    (source / ".gitattributes").write_bytes(attributes)
                    (source / "adjacent.kt").write_bytes(b"// Ordinary Kotlin remains LF\r\n")
                    resources = source / RESOURCES
                    resources.mkdir(parents=True)
                    for name, data in entries.items():
                        (resources / name).write_bytes(data)
                    self.git(source, "add", ".")
                    self.git(source, "commit", "--quiet", "-m", "retained notice fixture")
                    for name, data in entries.items():
                        self.assertEqual(data, self.git(source, "show", "HEAD:" + (RESOURCES / name).as_posix()))
                    self.git(root, "clone", "--quiet", "--no-checkout", "--no-hardlinks", str(source), str(checkout))
                    self.git(checkout, "config", "core.autocrlf", mode)
                    self.git(checkout, "checkout", "--quiet", "--detach", "HEAD")
                    self.assertEqual(b"// Ordinary Kotlin remains LF\n", (checkout / "adjacent.kt").read_bytes())
                    self.assertEqual(b"", self.git(checkout, "status", "--porcelain=v1", "--untracked-files=all"))
                    before = {name: ((checkout / RESOURCES / name).read_bytes(),
                                     (checkout / RESOURCES / name).stat().st_mtime_ns) for name in entries}
                    self.assertEqual(entries, {name: data for name, (data, _) in before.items()})
                    with archive(entries) as zipped:
                        onnx.verify_retained_notices(checkout / RESOURCES, zipped)
                    self.assertEqual(before, {name: ((checkout / RESOURCES / name).read_bytes(),
                                                     (checkout / RESOURCES / name).stat().st_mtime_ns) for name in entries})
                    self.assertEqual(b"", self.git(checkout, "status", "--porcelain=v1", "--untracked-files=all"))


if __name__ == "__main__":
    unittest.main()
