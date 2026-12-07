"""Offline manual-install checks; never invokes a device, build, model or network."""

import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess
import tempfile
import unittest
from unittest import mock
import zipfile

import qwen_sample as runner


class Commands:
    def __init__(self, case):
        self.case = case
        self.calls = []
        self.preexisting = {runner.base.DEMO, runner.base.HOST, runner.base.TEST}
        self.installed = False
        self.checks = 0
        self.appear_before_install = False
        self.install_race = False
        self.lost_reply = False
        self.lost_reply_mode = "matching"
        self.lost_reply_exception = None
        self.lost_reply_happened = False
        self.uncertain_probe_error = False
        self.uncertain_apk_bytes = None
        self.locked = False
        self.lock_after_install = False
        self.lock_after_transfer = False
        self.transfer_exit = 0
        self.transfer_exception = None
        self.bad_sha = False
        self.truncated = False
        self.launches = 0
        self.launch_failure = False
        self.staging = {}
        self.published = {}
        self.descriptors = []
        self.internet = False
        self.package_name = runner.PACKAGE
        self.abi = "arm64-v8a"
        self.uninstall_failure = False

    def __call__(self, command, **options):
        self.calls.append((command, options))
        case = self.case
        case.assertFalse(options.get("shell", False))
        case.assertNotIn("input", options)
        case.assertTrue(0 < options["timeout"] <= 1200)
        if command[0] == "aapt":
            if command[2] == "badging":
                text = f"package: name='{self.package_name}'\nnative-code: '{self.abi}'\n"
            elif command[2] == "permissions":
                text = "uses-permission: name='android.permission.INTERNET'\n" if self.internet else ""
            else:
                case.fail("Unexpected aapt operation")
            return subprocess.CompletedProcess(command, 0, text, "")
        case.assertEqual(["adb", "-s", "AUTHORIZED-PHONE"], command[:3])
        args = command[3:]
        text, code = "", 0
        if args == ["get-state"]:
            text = "device\n"
        elif args == ["shell", "getprop", "ro.product.cpu.abilist"]:
            text = "arm64-v8a\n"
        elif args == ["shell", "dumpsys", "window", "policy"]:
            text = "showing=" + str(self.locked).lower() + "\n"
        elif args == ["shell", "dumpsys", "power"]:
            text = "mWakefulness=Awake\nmInteractive=true\n"
        elif args[:3] == ["shell", "pm", "path"]:
            case.assertEqual(runner.PACKAGE, args[-1])
            if self.uncertain_probe_error and self.lost_reply_happened:
                return subprocess.CompletedProcess(command, 1, "", "private package diagnostics")
            self.checks += 1
            if self.appear_before_install and self.checks == 2:
                self.preexisting.add(runner.PACKAGE)
            if self.installed or runner.PACKAGE in self.preexisting:
                text = "package:/data/app/manual/base.apk\n"
        elif args[0] == "install":
            case.assertEqual(["install", "-t", str(case.apk)], args)
            if self.install_race:
                self.preexisting.add(runner.PACKAGE)
                text = "Failure [INSTALL_FAILED_ALREADY_EXISTS]\n"
            else:
                self.installed = True
                self.locked = self.lock_after_install
                if self.lost_reply:
                    self.lost_reply_happened = True
                    self.uncertain_apk_bytes = case.apk.read_bytes()
                    if self.lost_reply_mode == "competing":
                        self.installed = False
                        self.preexisting.add(runner.PACKAGE)
                        self.uncertain_apk_bytes = b"different competing installation"
                    elif self.lost_reply_mode == "absent":
                        self.installed = False
                        self.uncertain_apk_bytes = None
                    raise self.lost_reply_exception or subprocess.TimeoutExpired(command, 180)
                text = "Success\n"
        elif args == ["shell", "am", "start", "-W", "-n", runner.ACTIVITY]:
            self.launches += 1
            text = "Status: timeout\n" if self.launch_failure else "Status: ok\n"
        elif args == ["shell", "run-as", runner.PACKAGE, "mkdir", "-p", runner.DEVICE_ROOT]:
            pass
        elif args[:5] == ["shell", "-T", "run-as", runner.PACKAGE, "dd"]:
            case.assertEqual(1, self.launches, "The missing-files window must precede all transfers.")
            source = options["stdin"]
            case.assertIsInstance(source.fileno(), int)
            self.descriptors.append(source)
            payload = source.read()
            self.staging[args[5].removeprefix("of=")] = payload[:-1] if self.truncated else payload
            if self.transfer_exception is not None:
                raise self.transfer_exception
            code = self.transfer_exit
        elif args[:6] == ["shell", "-T", "run-as", runner.PACKAGE, "wc", "-c"]:
            text = str(len(self.staging[args[-1]])) + " " + args[-1] + "\n"
        elif args[:5] == ["shell", "-T", "run-as", runner.PACKAGE, "sha256sum"]:
            checksum = "0" * 64 if self.bad_sha else hashlib.sha256(self.staging[args[-1]]).hexdigest()
            text = checksum + "  " + args[-1] + "\n"
        elif args[:4] == ["shell", "run-as", runner.PACKAGE, "mv"]:
            self.published[args[-1]] = self.staging.pop(args[-2])
            if args[-1].endswith("/LICENSE") and self.lock_after_transfer:
                self.locked = True
        elif args[:5] == ["shell", "run-as", runner.PACKAGE, "rm", "-f"]:
            self.staging.pop(args[-1], None)
        elif args == ["shell", "am", "force-stop", runner.PACKAGE]:
            pass
        elif args == ["uninstall", runner.PACKAGE]:
            if self.uninstall_failure:
                return subprocess.CompletedProcess(command, 1, "Failure\n", "")
            self.installed = False
            text = "Success\n"
        else:
            case.fail("Unexpected subprocess: " + repr(command))
        return subprocess.CompletedProcess(command, code, text, "")


class QwenSampleTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.here = self.root / "samples/android"
        self.here.mkdir(parents=True)
        self.directory = self.root / "models"
        self.directory.mkdir()
        lock = json.loads((runner.HERE.parents[1] / runner.model.LOCK_RELATIVE).read_text())
        self.payloads = {"model.litertlm": bytes(range(256)) * 3, "conversion-card.md": b"conversion",
                         "upstream-card.md": b"upstream", "LICENSE": b"license"}
        for asset in lock["assets"]:
            payload = self.payloads[asset["path"]]
            asset.update(sizeBytes=len(payload), sha256=hashlib.sha256(payload).hexdigest())
            (self.directory / asset["path"]).write_bytes(payload)
        self.raw_lock = json.dumps(lock).encode()
        lock_path = self.root / runner.model.LOCK_RELATIVE
        lock_path.parent.mkdir(parents=True)
        lock_path.write_bytes(self.raw_lock)
        patch = mock.patch.object(runner.model, "LOCK_SHA256", hashlib.sha256(self.raw_lock).hexdigest())
        patch.start()
        self.addCleanup(patch.stop)
        self.apk = self.here / "app/build/outputs/apk/qwen/debug/sample-android-qwen-debug.apk"
        self.apk.parent.mkdir(parents=True)
        self.write_apk()
        metadata = {"version": 3, "artifactType": {"type": "APK", "kind": "Directory"}, "applicationId": runner.PACKAGE,
                    "variantName": "qwenDebug", "elementType": "File",
                    "elements": [{"type": "SINGLE", "filters": [], "outputFile": self.apk.name}]}
        (self.apk.parent / "output-metadata.json").write_text(json.dumps(metadata))
        self.commands = Commands(self)
        self.builds = []
        self.counter = 0
        self.last_output = None
        self.during_build = None

    def write_apk(self, lock=None, extra=None):
        with zipfile.ZipFile(self.apk, "w") as archive:
            archive.writestr("AndroidManifest.xml", b"manifest fixture")
            archive.writestr(runner.model.LOCK_ASSET, self.raw_lock if lock is None else lock)
            archive.writestr("DebugProbesKt.bin", bytes(1728))
            for name, data in (extra or {}).items():
                archive.writestr(name, data)

    def build(self, command, timeout_seconds):
        self.builds.append(command)
        self.assertEqual(1200, timeout_seconds)
        if self.during_build:
            self.during_build()
        return 0

    def run_install(self, **overrides):
        self.counter += 1
        self.last_output = self.root / f"results-{self.counter}"
        args = dict(serial="AUTHORIZED-PHONE", model_dir=self.directory, output=self.last_output, here=self.here,
                    adb="adb", aapt="aapt", invoke=self.commands, build_runner=self.build)
        args.update(overrides)
        return runner.run(**args)

    def report(self):
        return json.loads((self.last_output / "report.json").read_text())

    def adb_calls(self):
        return [command[3:] for command, _ in self.commands.calls if command[0] == "adb"]

    def assert_other_packages_untouched(self):
        for args in self.adb_calls():
            for package in (runner.base.DEMO, runner.base.HOST, runner.base.TEST):
                self.assertNotIn(package, args)
            self.assertNotIn("instrument", args)
            self.assertNotIn("settings", args)
            self.assertNotIn("reboot", args)
        self.assertTrue({runner.base.DEMO, runner.base.HOST, runner.base.TEST} <= self.commands.preexisting)

    def test_success_leaves_only_new_manual_app_with_all_weights_and_fresh_launch(self):
        report = self.run_install()
        self.assertEqual("passed", report["status"])
        self.assertTrue(report["leaveInstalled"])
        self.assertFalse(report["inferenceAssessed"])
        self.assertEqual(runner.PACKAGE, report["package"])
        self.assertTrue(self.commands.installed)
        self.assertEqual(2, self.commands.launches)
        self.assertEqual(4, len(self.commands.published))
        self.assertTrue(all(source.closed for source in self.commands.descriptors))
        self.assertEqual(self.payloads["model.litertlm"], self.commands.published[runner.DEVICE_ROOT + "/model.litertlm"])
        self.assertFalse(self.commands.staging)
        self.assertFalse(any(args[0] == "uninstall" for args in self.adb_calls()))
        self.assert_other_packages_untouched()
        self.assertIn(":sample-android:assembleQwenDebug", self.builds[0])
        self.assertNotIn(":sample-android:assembleAutomationDebug", self.builds[0])
        self.assertEqual(["larger-model.lock.json"], [p.name for p in (self.here / "app/build/qwenAssets").iterdir()])
        receipt = json.dumps(report)
        self.assertNotIn("AUTHORIZED-PHONE", receipt)
        self.assertNotIn(str(self.directory), receipt)

    def test_existing_or_newly_appeared_manual_app_is_preserved(self):
        for appeared in (False, True):
            self.commands = Commands(self)
            if appeared:
                self.commands.appear_before_install = True
            else:
                self.commands.preexisting.add(runner.PACKAGE)
            with self.assertRaises(runner.RunnerError):
                self.run_install()
            self.assertFalse(any(args[0] in {"install", "uninstall"} for args in self.adb_calls()))
            self.assertIn(runner.PACKAGE, self.commands.preexisting)
            self.assert_other_packages_untouched()

    def test_competing_install_race_is_not_claimed_or_removed(self):
        self.commands.install_race = True
        with self.assertRaises(runner.RunnerError):
            self.run_install()
        self.assertFalse(any(args[0] == "uninstall" for args in self.adb_calls()))
        self.assertIn(runner.PACKAGE, self.commands.preexisting)
        self.assert_other_packages_untouched()

    def test_lost_install_reply_preserves_even_matching_manual_package(self):
        self.commands.lost_reply = True
        with self.assertRaisesRegex(runner.RunnerError, "left untouched"):
            self.run_install()
        self.assertEqual(self.report()["apk"]["sha256"], hashlib.sha256(self.commands.uncertain_apk_bytes).hexdigest())
        self.assertEqual([], self.report()["cleanup"]["removedPackages"])
        self.assertEqual(["unconfirmed-ownership:" + runner.PACKAGE], self.report()["cleanup"]["errors"])
        self.assertTrue(self.commands.installed)
        self.assertFalse(self.report()["leaveInstalled"])
        self.assertNotIn(["uninstall", runner.PACKAGE], self.adb_calls())
        self.assertNotIn(["shell", "am", "force-stop", runner.PACKAGE], self.adb_calls())
        self.assert_other_packages_untouched()

    def test_lost_reply_preserves_competing_manual_installation(self):
        self.commands.lost_reply = True
        self.commands.lost_reply_mode = "competing"
        with self.assertRaisesRegex(runner.RunnerError, "left untouched"):
            self.run_install()
        self.assertNotEqual(self.report()["apk"]["sha256"], hashlib.sha256(self.commands.uncertain_apk_bytes).hexdigest())
        self.assertEqual([], self.report()["cleanup"]["removedPackages"])
        self.assertNotIn(["uninstall", runner.PACKAGE], self.adb_calls())
        self.assertNotIn(["shell", "am", "force-stop", runner.PACKAGE], self.adb_calls())
        self.assert_other_packages_untouched()

    def test_manual_package_absent_after_lost_reply_is_not_claimed(self):
        self.commands.lost_reply = True
        self.commands.lost_reply_mode = "absent"
        with self.assertRaises(runner.RunnerError):
            self.run_install()
        self.assertEqual({"removedPackages": [], "errors": []}, self.report()["cleanup"])
        self.assertNotIn(["uninstall", runner.PACKAGE], self.adb_calls())
        self.assert_other_packages_untouched()

    def test_uncertain_manual_install_probe_failure_never_removes_package(self):
        self.commands.lost_reply = True
        self.commands.uncertain_probe_error = True
        with self.assertRaisesRegex(runner.RunnerError, "left untouched"):
            self.run_install()
        self.assertTrue(self.commands.installed)
        self.assertEqual(["install-state:" + runner.PACKAGE], self.report()["cleanup"]["errors"])
        self.assertNotIn(["uninstall", runner.PACKAGE], self.adb_calls())
        self.assertNotIn("private package diagnostics", json.dumps(self.report()))
        self.assert_other_packages_untouched()

    def test_interrupted_manual_install_preserves_unknown_package_and_signal(self):
        self.commands.lost_reply = True
        self.commands.lost_reply_exception = runner.base._Interrupted(signal.SIGTERM)
        with self.assertRaises(runner.base._Interrupted):
            self.run_install()
        self.assertTrue(self.commands.installed)
        self.assertEqual([], self.report()["cleanup"]["removedPackages"])
        self.assertNotIn(["uninstall", runner.PACKAGE], self.adb_calls())
        self.assert_other_packages_untouched()

    def test_lock_after_install_prevents_launch_and_transfer_and_removes_own_app(self):
        self.commands.lock_after_install = True
        with self.assertRaises(runner.RunnerError):
            self.run_install()
        self.assertEqual(0, self.commands.launches)
        self.assertFalse(self.commands.descriptors)
        self.assertFalse(self.commands.installed)
        self.assert_other_packages_untouched()

    def test_lock_after_transfer_fails_instead_of_leaving_partial_setup(self):
        self.commands.lock_after_transfer = True
        with self.assertRaises(runner.RunnerError):
            self.run_install()
        self.assertEqual(4, len(self.commands.published))
        self.assertEqual(1, self.commands.launches)
        self.assertFalse(self.commands.installed)
        self.assertFalse(self.report()["leaveInstalled"])
        self.assert_other_packages_untouched()

    def test_transfer_nonzero_size_mismatch_and_bad_hash_never_publish(self):
        for field, value in (("transfer_exit", 1), ("truncated", True), ("bad_sha", True)):
            self.commands = Commands(self)
            setattr(self.commands, field, value)
            with self.assertRaises(runner.RunnerError):
                self.run_install()
            self.assertFalse(self.commands.published)
            self.assertFalse(self.commands.staging)
            self.assertFalse(self.commands.installed)
            self.assertTrue(all(source.closed for source in self.commands.descriptors))
            self.assert_other_packages_untouched()

    def test_interrupted_transfer_closes_descriptor_and_cleans_new_app(self):
        self.commands.transfer_exception = runner.base._Interrupted(signal.SIGTERM)
        with self.assertRaises(runner.base._Interrupted):
            self.run_install()
        self.assertFalse(self.commands.installed)
        self.assertFalse(self.commands.staging)
        self.assertTrue(all(source.closed for source in self.commands.descriptors))
        self.assert_other_packages_untouched()

    def test_apk_identity_permissions_abi_lock_and_embedded_weights_are_checked(self):
        variants = ("package_name", "internet", "abi", "lock", "weights")
        for field in variants:
            self.commands = Commands(self)
            self.write_apk()
            if field == "lock":
                self.write_apk(lock=self.raw_lock + b" ")
            elif field == "weights":
                self.write_apk(extra={"assets/model.litertlm": b"not allowed"})
            else:
                setattr(self.commands, field, True if field == "internet" else "wrong.identity")
            with self.assertRaises(runner.RunnerError):
                self.run_install(skip_build=True)
            self.assertFalse(any(args[0] == "install" for args in self.adb_calls()))
            self.assert_other_packages_untouched()

    def test_source_swapped_to_symlink_or_fifo_after_build_cannot_reach_dd(self):
        source = self.directory / "model.litertlm"
        for kind in ("symlink", "fifo"):
            self.commands = Commands(self)
            source.unlink()
            source.write_bytes(self.payloads["model.litertlm"])

            def replace():
                source.unlink()
                if kind == "symlink":
                    source.symlink_to(self.directory / "LICENSE")
                else:
                    os.mkfifo(source)

            self.during_build = replace
            with self.assertRaises(runner.RunnerError):
                self.run_install()
            self.assertFalse(self.commands.descriptors)
            self.assertFalse(self.commands.installed)
            self.assert_other_packages_untouched()

    def test_failed_launch_is_cleaned_without_transfer(self):
        self.commands.launch_failure = True
        with self.assertRaises(runner.RunnerError):
            self.run_install()
        self.assertFalse(self.commands.descriptors)
        self.assertFalse(self.commands.installed)

    def test_skip_build_still_inspects_and_leaves_new_manual_install(self):
        self.assertTrue(self.run_install(skip_build=True)["leaveInstalled"])
        self.assertFalse(self.builds)

    def test_cleanup_failure_is_reported_without_touching_other_packages(self):
        self.commands.bad_sha = True
        self.commands.uninstall_failure = True
        with self.assertRaises(runner.RunnerError):
            self.run_install()
        self.assertEqual("failed", self.report()["status"])
        self.assertIn(runner.PACKAGE, self.report()["cleanup"]["errors"])
        self.assert_other_packages_untouched()

    def test_receipt_write_failure_removes_new_install_instead_of_leaving_unreported_success(self):
        original = Path.write_text

        def write(path, *args, **kwargs):
            if path.name == "report.json":
                raise OSError("simulated receipt failure")
            return original(path, *args, **kwargs)

        with mock.patch.object(Path, "write_text", write):
            with self.assertRaises(runner.RunnerError):
                self.run_install()
        self.assertFalse(self.commands.installed)
        self.assert_other_packages_untouched()


if __name__ == "__main__":
    unittest.main()
