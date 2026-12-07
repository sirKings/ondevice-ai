"""Offline safety checks: tiny binary fixtures; no SDK, device, build or network runs."""

import copy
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

import larger_model_device as runner


def passing_output(count=1):
    noun = "test" if count == 1 else "tests"
    return (f"INSTRUMENTATION_STATUS: numtests={count}\nINSTRUMENTATION_STATUS_CODE: 0\n" * count
            + f"OK ({count} {noun})\nINSTRUMENTATION_CODE: -1\n")


def passing_phase(lock):
    metrics = {**runner.POSITIVE, "lockSha256": runner.LOCK_SHA256, "modelId": runner.MODEL_ID,
               "modelSha256": lock["assets"][0]["sha256"],
               "verifiedAssetSha256": {runner.ASSET_ROLES[a["path"]]: a["sha256"] for a in lock["assets"]},
               "loadMillis": 10, "inputTokenCount": 20, "firstVisibleMillis": 3,
               "generationMillis": 15, "outputCharacters": 40, "durationMillis": 100,
               "nativeCancelToAcknowledgementMillis": 0.25, "nativeUsageKnown": False,
               "memoryPreflight": {"availableBytes": 5 * 1024**3, "totalBytes": 12 * 1024**3,
                                   "minimumAvailableBytes": 3 * 1024**3, "lowMemory": False},
               "memorySnapshots": {name: {"processPssKb": 1234, "nativeHeapAllocatedBytes": 5678,
                                          "scope": "process_snapshot_not_peak"}
                                   for name in ("beforeLoad", "afterLoad", "afterGeneration", "afterUnload")}}
    return {"schemaVersion": 1, "status": "passed", "metrics": metrics}


class FakeCommands:
    def __init__(self, case):
        self.case = case
        self.calls = []
        self.installed = set()
        self.preexisting = {runner.base.DEMO}
        self.checks = {}
        self.appear_on_check = None
        self.race_on_install = None
        self.lost_install_reply = None
        self.lost_reply_mode = "matching"
        self.lost_reply_exception = None
        self.lost_reply_happened = False
        self.uncertain_probe_error = False
        self.uncertain_apk_bytes = None
        self.install_error = None
        self.locked = False
        self.awake = True
        self.lock_after_install = False
        self.lock_after_transfer = False
        self.prelaunched = False
        self.prelaunch_ok = True
        self.staged = {}
        self.published = {}
        self.descriptors = []
        self.transfer_exit = 0
        self.transfer_exception = None
        self.truncate_transfer = False
        self.bad_transfer_sha = False
        self.bad_transfer_path = False
        self.internet = set()
        self.package_override = None
        self.abi = "arm64-v8a"
        self.device_abi = "arm64-v8a"
        self.manifest_target = runner.HOST
        self.manifest_runner = runner.RUNNER
        self.output = passing_output()
        self.instrumentation_code = 0
        self.phase = passing_phase(case.lock)
        self.phase_raw = None
        self.missing_phase = False
        self.uninstall_failure = None
        self.force_stop_failure = False

    def __call__(self, command, **options):
        self.calls.append((command, options))
        case = self.case
        case.assertFalse(options.get("shell", False))
        case.assertNotIn("input", options)
        case.assertTrue(0 < options["timeout"] <= 1200)
        if command[0] == "aapt":
            package = case.apk_package(command[3])
            if command[2] == "badging":
                output = f"package: name='{self.package_override or package}'\n"
                if package == runner.HOST:
                    output += f"native-code: '{self.abi}'\n"
            elif command[2] == "permissions":
                output = "uses-permission: name='android.permission.INTERNET'\n" if package in self.internet else ""
            elif command[2] == "xmltree":
                output = ("E: manifest\n  E: instrumentation\n"
                          f'    A: android:name="{self.manifest_runner}"\n'
                          f'    A: android:targetPackage="{self.manifest_target}"\n'
                          '  E: application\n    A: android:name="unrelated.application"\n')
            else:
                case.fail("Unexpected aapt operation")
            return subprocess.CompletedProcess(command, 0, output, "")
        case.assertEqual(["adb", "-s", "USB-AUTHORIZED"], command[:3])
        args = command[3:]
        output, code = "", 0
        if args == ["get-state"]:
            output = "device\n"
        elif args == ["shell", "getprop", "ro.product.cpu.abilist"]:
            output = self.device_abi + "\n"
        elif args == ["shell", "dumpsys", "window", "policy"]:
            output = "  showing=" + str(self.locked).lower() + "\n"
        elif args == ["shell", "dumpsys", "power"]:
            output = "  mWakefulness=" + ("Awake" if self.awake else "Asleep") + "\n  mInteractive=" + str(self.awake).lower() + "\n"
        elif args[:3] == ["shell", "pm", "path"]:
            package = args[-1]
            if self.uncertain_probe_error and self.lost_reply_happened and package == self.lost_install_reply:
                return subprocess.CompletedProcess(command, 1, "", "private package diagnostics")
            self.checks[package] = self.checks.get(package, 0) + 1
            if self.appear_on_check == (package, self.checks[package]):
                self.preexisting.add(package)
            if package in self.installed | self.preexisting:
                output = f"package:/data/app/{package}/base.apk\n"
        elif args[0] == "install":
            case.assertEqual(["install", "-t"], args[:2])
            package = case.apk_package(args[-1])
            if self.race_on_install == package:
                self.preexisting.add(package)
                return subprocess.CompletedProcess(command, 0, "Failure [INSTALL_FAILED_ALREADY_EXISTS]\n", "")
            if self.install_error == package:
                return subprocess.CompletedProcess(command, 1, "Failure\n", "private install diagnostic")
            self.installed.add(package)
            if package == runner.TEST and self.lock_after_install:
                self.locked = True
            if self.lost_install_reply == package:
                self.lost_reply_happened = True
                self.uncertain_apk_bytes = Path(args[-1]).read_bytes()
                if self.lost_reply_mode == "competing":
                    self.installed.discard(package)
                    self.preexisting.add(package)
                    self.uncertain_apk_bytes = b"different competing installation"
                elif self.lost_reply_mode == "absent":
                    self.installed.discard(package)
                    self.uncertain_apk_bytes = None
                raise self.lost_reply_exception or subprocess.TimeoutExpired(command, 180, output="private installation diagnostic")
            output = "Success\n"
        elif args[:4] == ["shell", "am", "start", "-W"]:
            case.assertEqual(["-n", runner.HOST + "/dev.ondevice.ai.sample.MainActivity"], args[4:])
            self.prelaunched = self.prelaunch_ok
            output = "Status: ok\n" if self.prelaunch_ok else "Status: timeout\n"
        elif args == ["shell", "run-as", runner.HOST, "mkdir", "-p", runner.DEVICE_ROOT]:
            pass
        elif args[:5] == ["shell", "-T", "run-as", runner.HOST, "dd"]:
            case.assertTrue(self.prelaunched, "The owned visible window must precede the long transfer.")
            source = options["stdin"]
            case.assertFalse(source.closed)
            case.assertIsInstance(source.fileno(), int)
            self.descriptors.append(source)
            staging = args[5].removeprefix("of=")
            case.assertEqual("bs=1048576", args[6])
            payload = source.read()
            self.staged[staging] = payload[:-1] if self.truncate_transfer else payload
            if self.transfer_exception is not None:
                raise self.transfer_exception
            code = self.transfer_exit
        elif args[:6] == ["shell", "-T", "run-as", runner.HOST, "wc", "-c"]:
            staging = args[-1]
            output = str(len(self.staged[staging])) + " " + ("wrong-path" if self.bad_transfer_path else staging) + "\n"
        elif args[:5] == ["shell", "-T", "run-as", runner.HOST, "sha256sum"]:
            staging = args[-1]
            output = ("0" * 64 if self.bad_transfer_sha else hashlib.sha256(self.staged[staging]).hexdigest()) + "  " + staging + "\n"
        elif args[:4] == ["shell", "run-as", runner.HOST, "mv"]:
            staging, final = args[-2:]
            self.published[final] = self.staged.pop(staging)
            if final.endswith("/LICENSE") and self.lock_after_transfer:
                self.locked = True
        elif args[:5] == ["shell", "run-as", runner.HOST, "rm", "-f"]:
            self.staged.pop(args[-1], None)
        elif args[:3] == ["shell", "am", "instrument"]:
            case.assertEqual(runner.TEST_CLASS, args[args.index("class") + 1])
            case.assertEqual(runner.TEST + "/" + runner.RUNNER, args[-1])
            output, code = self.output, self.instrumentation_code
        elif args == ["exec-out", "run-as", runner.HOST, "head", "-c", "65537", runner.REPORT_FILE]:
            if self.missing_phase:
                return subprocess.CompletedProcess(command, 1, "", "missing")
            output = self.phase_raw if self.phase_raw is not None else json.dumps(self.phase)
        elif args == ["shell", "am", "force-stop", runner.HOST]:
            code = 1 if self.force_stop_failure else 0
        elif args[0] == "uninstall":
            if self.uninstall_failure == args[-1]:
                return subprocess.CompletedProcess(command, 1, "Failure\n", "")
            self.installed.discard(args[-1])
            output = "Success\n"
        else:
            case.fail("Unexpected subprocess: " + repr(command))
        return subprocess.CompletedProcess(command, code, output, "")


class LargerModelDeviceTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.here = self.root / "samples/android"
        self.here.mkdir(parents=True)
        self.directory = self.root / "models"
        self.directory.mkdir()
        self.payloads = {"model.litertlm": bytes(range(256)) * 9, "conversion-card.md": b"conversion fixture",
                         "upstream-card.md": b"upstream fixture", "LICENSE": b"license fixture"}
        self.lock = json.loads((runner.HERE.parents[1] / runner.LOCK_RELATIVE).read_text())
        for asset in self.lock["assets"]:
            payload = self.payloads[asset["path"]]
            (self.directory / asset["path"]).write_bytes(payload)
            asset["sizeBytes"] = len(payload)
            asset["sha256"] = hashlib.sha256(payload).hexdigest()
        self.raw_lock = json.dumps(self.lock, indent=2).encode()
        self.lock_path = self.root / runner.LOCK_RELATIVE
        self.lock_path.parent.mkdir(parents=True)
        self.lock_path.write_bytes(self.raw_lock)
        patch = mock.patch.object(runner, "LOCK_SHA256", hashlib.sha256(self.raw_lock).hexdigest())
        patch.start()
        self.addCleanup(patch.stop)
        self.apks = {
            runner.HOST: self.here / "app/build/outputs/apk/automation/debug/sample-android-automation-debug.apk",
            runner.TEST: self.here / "app/build/outputs/apk/androidTest/automation/debug/sample-android-automation-debug-androidTest.apk",
        }
        for package, apk in self.apks.items():
            self.write_apk(package)
            metadata = {"version": 3, "artifactType": {"type": "APK", "kind": "Directory"}, "applicationId": package,
                        "variantName": "automationDebug" if package == runner.HOST else "automationDebugAndroidTest",
                        "elementType": "File", "elements": [{"type": "SINGLE", "filters": [], "outputFile": apk.name}]}
            (apk.parent / "output-metadata.json").write_text(json.dumps(metadata))
        self.commands = FakeCommands(self)
        self.builds = []
        self.output_counter = 0
        self.last_output = None
        self.during_build = None

    def write_apk(self, package, extra=None, lock=None):
        apk = self.apks[package]
        apk.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr("AndroidManifest.xml", b"aapt fixture")
            if package == runner.TEST:
                archive.writestr(runner.LOCK_ASSET, self.raw_lock if lock is None else lock)
            for name, payload in (extra or {}).items():
                archive.writestr(name, payload)

    def apk_package(self, path):
        return next(package for package, apk in self.apks.items() if str(apk) == str(path))

    def build(self, command, timeout_seconds):
        self.builds.append((command, timeout_seconds))
        if self.during_build is not None:
            self.during_build()
        return 0

    def run_device(self, **overrides):
        self.output_counter += 1
        self.last_output = self.root / f"result-{self.output_counter}"
        args = dict(serial="USB-AUTHORIZED", model_dir=self.directory, here=self.here, output=self.last_output,
                    adb="adb", aapt="aapt", invoke=self.commands, build_runner=self.build)
        args.update(overrides)
        return runner.run(**args)

    def report(self):
        return json.loads((self.last_output / "report.json").read_text())

    def adb_calls(self):
        return [command[3:] for command, _ in self.commands.calls if command[0] == "adb"]

    def assert_no_personal_app_calls(self):
        for args in self.adb_calls():
            self.assertNotIn(runner.base.DEMO, args)
            if args[0] == "install":
                self.assertIn(self.apk_package(args[-1]), {runner.HOST, runner.TEST})
            self.assertNotIn("settings", args)
            self.assertNotIn("reboot", args)

    def assert_no_instrumentation(self):
        self.assertFalse(any(args[:3] == ["shell", "am", "instrument"] for args in self.adb_calls()))

    def test_success_streams_binary_descriptors_publishes_only_verified_files_and_cleans_owned_packages(self):
        report = self.run_device()
        self.assertEqual("passed", report["status"])
        self.assertEqual(1, report["passingTests"])
        self.assertEqual(set(self.payloads), {Path(name).name for name in self.commands.published})
        self.assertEqual(self.payloads["model.litertlm"], self.commands.published[runner.DEVICE_ROOT + "/model.litertlm"])
        self.assertEqual(4, len(self.commands.descriptors))
        self.assertTrue(all(source.closed for source in self.commands.descriptors))
        self.assertFalse(self.commands.staged)
        self.assertFalse(self.commands.installed)
        self.assertEqual([runner.TEST, runner.HOST], report["cleanup"]["removedPackages"])
        self.assertIn(["shell", "am", "start", "-W", "-n", runner.HOST + "/dev.ondevice.ai.sample.MainActivity"], self.adb_calls())
        self.assert_no_personal_app_calls()
        self.assertEqual(["larger-model.lock.json"], [p.name for p in (self.here / "app/build/largerModelTestAssets").iterdir()])
        self.assertEqual(self.raw_lock, (self.here / "app/build/largerModelTestAssets/larger-model.lock.json").read_bytes())
        command, timeout = self.builds[0]
        for flag in ("-PsampleLargerModelTests=true", "-PsampleModelTests=false", "-PsampleAbi=arm64-v8a"):
            self.assertIn(flag, command)
        self.assertEqual(1200, timeout)
        self.assertNotIn(":sample-android:assembleDemoDebug", command)
        raw = json.dumps(report)
        self.assertNotIn("USB-AUTHORIZED", raw)
        self.assertNotIn(str(self.directory), raw)

    def test_skip_build_still_verifies_bundled_lock_and_all_apks(self):
        self.run_device(skip_build=True)
        self.assertFalse(self.builds)
        self.assertTrue(any(command[0] == "aapt" for command, _ in self.commands.calls))

    def test_preexisting_host_or_test_is_preserved_without_install(self):
        for package in (runner.HOST, runner.TEST):
            with self.subTest(package=package):
                self.commands = FakeCommands(self)
                self.commands.preexisting.add(package)
                with self.assertRaises(runner.RunnerError):
                    self.run_device()
                self.assertFalse(any(args[0] in {"install", "uninstall"} for args in self.adb_calls()))
                self.assertIn(package, self.commands.preexisting)

    def test_package_appearing_during_build_is_not_overwritten_or_removed(self):
        self.commands.appear_on_check = (runner.TEST, 2)
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(any(args[0] in {"install", "uninstall"} for args in self.adb_calls()))
        self.assertIn(runner.TEST, self.commands.preexisting)

    def test_package_appearing_between_installations_leaves_competing_test_and_removes_owned_host(self):
        self.commands.appear_on_check = (runner.TEST, 3)
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual([runner.HOST], self.report()["cleanup"]["removedPackages"])
        self.assertIn(runner.TEST, self.commands.preexisting)
        self.assert_no_instrumentation()

    def test_zero_exit_already_exists_race_never_claims_competing_installation(self):
        self.commands.race_on_install = runner.TEST
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual([runner.HOST], self.report()["cleanup"]["removedPackages"])
        self.assertNotIn(["uninstall", runner.TEST], self.adb_calls())

    def test_lost_install_reply_preserves_matching_apk_and_cleans_only_confirmed_packages(self):
        for package in (runner.HOST, runner.TEST):
            with self.subTest(package=package):
                self.commands = FakeCommands(self)
                self.commands.lost_install_reply = package
                with self.assertRaisesRegex(runner.RunnerError, "left untouched"):
                    self.run_device()
                self.assertEqual(self.report()["apks"][package]["sha256"], hashlib.sha256(self.commands.uncertain_apk_bytes).hexdigest())
                self.assertIn(package, self.commands.installed)
                self.assertNotIn(["uninstall", package], self.adb_calls())
                self.assertNotIn(["shell", "am", "force-stop", package], self.adb_calls())
                self.assertEqual([runner.HOST] if package == runner.TEST else [], self.report()["cleanup"]["removedPackages"])
                self.assertIn("unconfirmed-ownership:" + package, self.report()["cleanup"]["errors"])
                self.assert_no_personal_app_calls()

    def test_lost_reply_preserves_competing_artifact_and_only_removes_confirmed_host(self):
        self.commands.lost_install_reply = runner.TEST
        self.commands.lost_reply_mode = "competing"
        with self.assertRaisesRegex(runner.RunnerError, "left untouched"):
            self.run_device()
        self.assertNotEqual(self.report()["apks"][runner.TEST]["sha256"], hashlib.sha256(self.commands.uncertain_apk_bytes).hexdigest())
        self.assertNotIn(["uninstall", runner.TEST], self.adb_calls())
        self.assertNotIn(["shell", "am", "force-stop", runner.TEST], self.adb_calls())
        self.assertEqual([runner.HOST], self.report()["cleanup"]["removedPackages"])
        self.assert_no_personal_app_calls()

    def test_absent_package_after_lost_reply_is_not_owned_or_removed(self):
        self.commands.lost_install_reply = runner.TEST
        self.commands.lost_reply_mode = "absent"
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual([], self.report()["cleanup"]["errors"])
        self.assertEqual([runner.HOST], self.report()["cleanup"]["removedPackages"])
        self.assertNotIn(["uninstall", runner.TEST], self.adb_calls())
        self.assertFalse(self.commands.installed)
        self.assert_no_personal_app_calls()

    def test_uncertain_installation_probe_failure_preserves_package_without_private_diagnostics(self):
        self.commands.lost_install_reply = runner.TEST
        self.commands.uncertain_probe_error = True
        with self.assertRaisesRegex(runner.RunnerError, "left untouched"):
            self.run_device()
        self.assertIn(runner.TEST, self.commands.installed)
        self.assertEqual(["install-state:" + runner.TEST], self.report()["cleanup"]["errors"])
        self.assertNotIn(["uninstall", runner.TEST], self.adb_calls())
        self.assertNotIn("private package diagnostics", json.dumps(self.report()))
        self.assert_no_personal_app_calls()

    def test_interrupted_install_preserves_unknown_package_and_propagates_signal(self):
        self.commands.lost_install_reply = runner.TEST
        self.commands.lost_reply_exception = runner.base._Interrupted(signal.SIGTERM)
        with self.assertRaises(runner.base._Interrupted):
            self.run_device()
        self.assertIn(runner.TEST, self.commands.installed)
        self.assertEqual([runner.HOST], self.report()["cleanup"]["removedPackages"])
        self.assertIn("unconfirmed-ownership:" + runner.TEST, self.report()["cleanup"]["errors"])
        self.assert_no_personal_app_calls()

    def test_install_failure_cleans_already_owned_host(self):
        self.commands.install_error = runner.TEST
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual([runner.HOST], self.report()["cleanup"]["removedPackages"])

    def test_locked_or_asleep_device_never_installs(self):
        for state in ("locked", "asleep"):
            with self.subTest(state=state):
                self.commands = FakeCommands(self)
                self.commands.locked = state == "locked"
                self.commands.awake = state != "asleep"
                with self.assertRaises(runner.RunnerError):
                    self.run_device()
                self.assertFalse(any(args[0] == "install" for args in self.adb_calls()))

    def test_lock_after_install_is_checked_before_prelaunch_or_transfer(self):
        self.commands.lock_after_install = True
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(self.commands.prelaunched)
        self.assertFalse(self.commands.descriptors)
        self.assertFalse(self.commands.installed)

    def test_lock_after_transfer_prevents_instrumentation_and_cleans_packages(self):
        self.commands.lock_after_transfer = True
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual(4, len(self.commands.published))
        self.assert_no_instrumentation()
        self.assertFalse(self.commands.installed)

    def test_failed_window_launch_prevents_transfer(self):
        self.commands.prelaunch_ok = False
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(self.commands.descriptors)
        self.assertFalse(self.commands.installed)

    def test_nonzero_remote_dd_exit_never_publishes_even_when_all_bytes_were_written(self):
        self.commands.transfer_exit = 1
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(self.commands.published)
        self.assertFalse(self.commands.staged)
        self.assertTrue(all(source.closed for source in self.commands.descriptors))
        self.assert_no_instrumentation()

    def test_transfer_timeout_closes_descriptor_removes_staging_and_cleans_owned_packages(self):
        self.commands.transfer_exception = subprocess.TimeoutExpired("private-command", 900)
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(self.commands.published)
        self.assertFalse(self.commands.staged)
        self.assertTrue(all(source.closed for source in self.commands.descriptors))
        self.assertFalse(self.commands.installed)

    def test_interrupted_binary_transfer_still_cleans_and_propagates_interrupt(self):
        self.commands.transfer_exception = runner.base._Interrupted(signal.SIGTERM)
        with self.assertRaises(runner.base._Interrupted):
            self.run_device()
        self.assertFalse(self.commands.staged)
        self.assertFalse(self.commands.installed)
        self.assertEqual("failed", self.report()["status"])

    def test_truncation_wrong_remote_path_or_checksum_never_publishes(self):
        for field in ("truncate_transfer", "bad_transfer_path", "bad_transfer_sha"):
            with self.subTest(field=field):
                self.commands = FakeCommands(self)
                setattr(self.commands, field, True)
                with self.assertRaises(runner.RunnerError):
                    self.run_device()
                self.assertFalse(self.commands.published)
                self.assertFalse(self.commands.staged)
                self.assert_no_instrumentation()

    def test_local_changed_asset_fails_before_any_device_command(self):
        (self.directory / "model.litertlm").write_bytes(b"invalid")
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(self.commands.calls)

    def test_same_size_source_change_after_verification_is_rejected_by_remote_hash(self):
        self.during_build = lambda: (self.directory / "model.litertlm").write_bytes(b"x" * len(self.payloads["model.litertlm"]))
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(self.commands.published)
        self.assert_no_instrumentation()

    def test_post_verification_symlink_swap_fails_before_dd_and_cleans_owned_packages(self):
        source = self.directory / "model.litertlm"

        def replace():
            source.unlink()
            source.symlink_to(self.directory / "upstream-card.md")

        self.during_build = replace
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(self.commands.descriptors)
        self.assertFalse(self.commands.published)
        self.assertFalse(self.commands.installed)
        self.assert_no_instrumentation()

    def test_post_verification_fifo_swap_is_nonblocking_rejected_and_descriptor_is_closed(self):
        source = self.directory / "model.litertlm"

        def replace():
            source.unlink()
            os.mkfifo(source)

        self.during_build = replace
        original_open = os.open
        descriptors = []

        def tracked_open(path, flags, *args, **kwargs):
            descriptor = original_open(path, flags, *args, **kwargs)
            if Path(path) == source:
                self.assertEqual(os.O_NOFOLLOW | os.O_NONBLOCK, flags & (os.O_NOFOLLOW | os.O_NONBLOCK))
                descriptors.append(descriptor)
            return descriptor

        with mock.patch.object(runner.os, "open", side_effect=tracked_open):
            with self.assertRaises(runner.RunnerError):
                self.run_device()
        self.assertEqual(1, len(descriptors))
        with self.assertRaises(OSError):
            os.fstat(descriptors[0])
        self.assertFalse(self.commands.descriptors)
        self.assertFalse(self.commands.published)
        self.assertFalse(self.commands.installed)
        self.assert_no_instrumentation()

    def test_source_symlink_or_fifo_is_not_opened(self):
        path = self.directory / "LICENSE"
        path.unlink()
        path.symlink_to(self.directory / "upstream-card.md")
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(self.commands.calls)
        path.unlink()
        os.mkfifo(path)
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(self.commands.calls)

    def test_lock_checksum_and_runtime_drift_are_rejected(self):
        self.lock_path.write_bytes(self.raw_lock + b" ")
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        changed = copy.deepcopy(self.lock)
        changed["runtime"]["maxOutputTokens"] = 128
        raw = json.dumps(changed).encode()
        self.lock_path.write_bytes(raw)
        with mock.patch.object(runner, "LOCK_SHA256", hashlib.sha256(raw).hexdigest()):
            with self.assertRaises(runner.RunnerError):
                self.run_device()
        self.assertFalse(self.commands.calls)

    def test_staging_refuses_unexpected_existing_asset_without_deleting_it(self):
        directory = self.here / "app/build/largerModelTestAssets"
        directory.mkdir(parents=True)
        unexpected = directory / "weights.dat"
        unexpected.write_bytes(b"do not remove")
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual(b"do not remove", unexpected.read_bytes())
        self.assertFalse(self.builds)

    def test_apk_internet_package_abi_and_instrumentation_manifest_are_checked_before_install(self):
        variants = ("internet", "package_override", "abi", "manifest_target", "manifest_runner")
        for field in variants:
            with self.subTest(field=field):
                self.commands = FakeCommands(self)
                if field == "internet":
                    self.commands.internet = {runner.TEST}
                else:
                    setattr(self.commands, field, "untrusted.value")
                with self.assertRaises(runner.RunnerError):
                    self.run_device()
                self.assertFalse(any(args[0] == "install" for args in self.adb_calls()))

    def test_test_apk_lock_mismatch_rejects_stale_skip_build(self):
        self.write_apk(runner.TEST, lock=self.raw_lock + b" ")
        with self.assertRaises(runner.RunnerError):
            self.run_device(skip_build=True)
        self.assertFalse(any(args[0] == "install" for args in self.adb_calls()))

    def test_standard_root_coroutine_debug_metadata_is_allowed_in_both_apks(self):
        for package in (runner.HOST, runner.TEST):
            self.write_apk(package, extra={"DebugProbesKt.bin": bytes(1728)})
        self.assertEqual("passed", self.run_device()["status"])

    def test_debug_metadata_allowance_requires_exact_root_name_and_bounded_size(self):
        for name, size in (("DebugProbesKt.bin", 65537), ("DebugProbesKt.bin", 0),
                           ("assets/DebugProbesKt.bin", 1728), ("debugprobeskt.bin", 1728),
                           ("other.bin", 1728)):
            with self.subTest(name=name, size=size):
                self.commands = FakeCommands(self)
                self.write_apk(runner.TEST, extra={name: bytes(size)})
                with self.assertRaises(runner.RunnerError):
                    self.run_device()
                self.assertFalse(any(args[0] == "install" for args in self.adb_calls()))

    def test_embedded_weights_zip_oversized_assets_and_foreign_native_abi_are_rejected(self):
        for name, payload in (("assets/model.litertlm", b"weights"), ("assets/model.onnx", b"weights"),
                              ("assets/demo-models-v1.zip", b"zip"), ("assets/disguised.txt", bytes(262145)),
                              ("lib/x86_64/foreign.so", b"native")):
            with self.subTest(name=name):
                self.commands = FakeCommands(self)
                self.write_apk(runner.TEST, extra={name: payload})
                with self.assertRaises(runner.RunnerError):
                    self.run_device()
                self.assertFalse(any(args[0] == "install" for args in self.adb_calls()))

    def test_false_completion_cancellation_provenance_and_cleanup_metrics_never_pass(self):
        bad = {"completed": False, "nativeRequiredTypedObjectValidated": False,
               "activeVisibleCancellationAcknowledged": False, "nativeTerminalBeforeCollectorJoin": False,
               "realReuseCompleted": False, "reloadCompleted": False, "cleanupReservedBytes": 1,
               "structuredCorrections": 1, "structuredRepaired": True, "nativeStructuredCalls": 0,
               "lateNativeCallbacks": 1, "nativeLoadCalls": 1, "lockSha256": "0" * 64,
               "modelId": "other-model", "inputTokenCount": 0, "loadMillis": True,
               "nativeUsageKnown": True}
        for key, value in bad.items():
            with self.subTest(key=key):
                self.commands = FakeCommands(self)
                self.commands.phase["metrics"][key] = value
                with self.assertRaises(runner.RunnerError):
                    self.run_device()
                self.assertEqual("failed", self.report()["status"])
                self.assertFalse(self.commands.installed)

    def test_missing_phase_cannot_be_replaced_by_junit_pass(self):
        self.commands.missing_phase = True
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual("failed", self.report()["status"])
        self.assertFalse(self.commands.installed)

    def test_wrong_junit_count_or_failure_cannot_be_replaced_by_passing_phase_json(self):
        for output in (passing_output(2), passing_output() + "FAILURES!!!\n", "OK (1 tests)\nINSTRUMENTATION_CODE: -1\n"):
            self.commands = FakeCommands(self)
            self.commands.output = output
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assertEqual("failed", self.report()["status"])

    def test_unknown_private_duplicate_nonfinite_and_oversized_phase_reports_are_rejected(self):
        variants = [json.dumps({**self.commands.phase, "serial": "private"}),
                    json.dumps({**self.commands.phase, "status": "passed", "failureReason": "TIMEOUT"}),
                    '{"schemaVersion":1,"schemaVersion":1,"status":"passed","metrics":{}}',
                    json.dumps(self.commands.phase).replace('"loadMillis": 10', '"loadMillis": NaN'),
                    " " * 65537,
                    json.dumps(self.commands.phase).replace('"modelId": "qwen2.5-1.5b-int8"', '"modelId": "USB-AUTHORIZED"')]
        for raw in variants:
            self.commands = FakeCommands(self)
            self.commands.phase_raw = raw
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assertFalse((self.last_output / "larger-model.json").exists())
            self.assertFalse(self.commands.installed)

    def test_memory_scope_preflight_and_native_usage_are_precise(self):
        variants = []
        for edit in (lambda m: m["memoryPreflight"].update(lowMemory=True),
                     lambda m: m["memoryPreflight"].update(availableBytes=3221225471),
                     lambda m: m["memoryPreflight"].update(minimumAvailableBytes=1),
                     lambda m: m["memorySnapshots"]["afterLoad"].update(scope="peak"),
                     lambda m: m.update(nativeOutputTokens=64),
                     lambda m: m.update(nativeCancelToAcknowledgementMillis=float("inf"))):
            metrics = copy.deepcopy(passing_phase(self.lock)["metrics"])
            edit(metrics)
            variants.append(metrics)
        for metrics in variants:
            with self.subTest():
                self.commands = FakeCommands(self)
                self.commands.phase["metrics"] = metrics
                with self.assertRaises(runner.RunnerError):
                    self.run_device()

    def test_actual_known_native_usage_is_accepted_with_bounded_token_count(self):
        self.commands.phase["metrics"].update(nativeUsageKnown=True, nativeOutputTokens=32)
        self.assertEqual("passed", self.run_device()["status"])

    def test_failed_safe_partial_receipt_is_retained_without_claiming_pass(self):
        self.commands.phase = {"schemaVersion": 1, "status": "failed", "metrics": {}, "failureReason": "MODEL_LOAD_FAILED"}
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual("MODEL_LOAD_FAILED", self.report()["phases"]["larger-model"]["failureReason"])
        self.assertEqual("failed", self.report()["status"])

    def test_failed_receipt_cannot_hide_private_strings_in_memory_snapshot(self):
        self.commands.phase["status"] = "failed"
        self.commands.phase["failureReason"] = "TIMEOUT"
        self.commands.phase["metrics"]["memorySnapshots"]["afterLoad"]["scope"] = "/private/local/path"
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertNotIn("/private/local/path", json.dumps(self.report()))

    def test_cleanup_failure_prevents_pass_and_attempts_both_package_removals(self):
        self.commands.uninstall_failure = runner.TEST
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual("failed", self.report()["status"])
        self.assertIn(["uninstall", runner.HOST], self.adb_calls())
        self.assertIn(runner.TEST, self.report()["cleanup"]["errors"])

    def test_force_stop_failure_still_removes_owned_packages_and_fails(self):
        self.commands.force_stop_failure = True
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(self.commands.installed)
        self.assertEqual("failed", self.report()["status"])

    def test_existing_output_is_not_overwritten(self):
        output = self.root / "existing"
        output.mkdir()
        sentinel = output / "report.json"
        sentinel.write_text("preserve")
        with self.assertRaises(runner.RunnerError):
            self.run_device(output=output)
        self.assertEqual("preserve", sentinel.read_text())
        self.assertFalse(self.commands.calls)

    def test_arm64_and_explicit_selector_are_required(self):
        self.commands.device_abi = "x86_64"
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(any(args[0] == "install" for args in self.adb_calls()))
        with self.assertRaises(runner.RunnerError):
            self.run_device(serial="invalid selector")


if __name__ == "__main__":
    unittest.main()
