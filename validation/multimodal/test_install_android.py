"""Offline installer checks; no devices, builds, network, or trained weights."""

import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock
import zipfile

import install_android as runner


class Commands:
    def __init__(self, case):
        self.case = case
        self.calls = []
        self.installed = False
        self.preexisting = False
        self.race = False
        self.lost_install_reply = False
        self.transfer_failure = False
        self.interrupt_transfer = False
        self.bad_sha = False
        self.truncated = False
        self.internet = False
        self.launch_failure = False
        self.uninstall_failure = False
        self.package_name = runner.PACKAGE
        self.checks = 0
        self.appear_before_install = False
        self.disk_output = "Filesystem 1024-blocks Used Available Capacity Mounted on\n/dev/block/dm-1 20000000 1000000 19000000 5% /data\n"
        self.staging = {}
        self.published = {}
        self.descriptors = []

    def __call__(self, command, **options):
        self.calls.append(command)
        case = self.case
        case.assertFalse(options.get("shell", False))
        case.assertTrue(0 < options["timeout"] <= 1200)
        if command[0] == "aapt":
            if command[2] == "badging":
                text = f"package: name='{self.package_name}'\nnative-code: 'arm64-v8a'\n"
            elif command[2] == "permissions":
                text = "uses-permission: name='android.permission.INTERNET'\n" if self.internet else ""
            else:
                case.fail("Unexpected APK inspection")
            return subprocess.CompletedProcess(command, 0, text, "")
        case.assertEqual(["adb", "-s", "AUTHORIZED-PHONE"], command[:3])
        args, text, code = command[3:], "", 0
        if args == ["get-state"]:
            text = "device\n"
        elif args == ["shell", "getprop", "ro.product.cpu.abilist"]:
            text = "arm64-v8a\n"
        elif args == ["shell", "dumpsys", "window", "policy"]:
            text = "showing=false\n"
        elif args == ["shell", "dumpsys", "power"]:
            text = "mWakefulness=Awake\nmInteractive=true\n"
        elif args == ["shell", "df", "-Pk", "/data"]:
            text = self.disk_output
        elif args == ["shell", "pm", "path", runner.PACKAGE]:
            self.checks += 1
            if self.appear_before_install and self.checks == 2:
                self.preexisting = True
            if self.installed or self.preexisting:
                text = "package:/data/app/vision/base.apk\n"
        elif args[0] == "install":
            case.assertEqual(["install", "-t", str(case.apk)], args)
            if self.race:
                self.preexisting = True
                text = "Failure [INSTALL_FAILED_ALREADY_EXISTS]\n"
            else:
                self.installed = True
                if self.lost_install_reply:
                    raise subprocess.TimeoutExpired(command, 180)
                text = "Success\n"
        elif args == ["shell", "run-as", runner.PACKAGE, "mkdir", "-p", runner.DEVICE_ROOT]:
            pass
        elif args[:5] == ["shell", "-T", "run-as", runner.PACKAGE, "dd"]:
            source = options["stdin"]
            self.descriptors.append(source)
            case.assertIsInstance(source.fileno(), int)
            payload = source.read()
            self.staging[args[5].removeprefix("of=")] = payload[:-1] if self.truncated else payload
            if self.interrupt_transfer:
                raise KeyboardInterrupt()
            if self.transfer_failure:
                code = 1
        elif args[:6] == ["shell", "-T", "run-as", runner.PACKAGE, "wc", "-c"]:
            text = str(len(self.staging[args[-1]])) + " " + args[-1] + "\n"
        elif args[:5] == ["shell", "-T", "run-as", runner.PACKAGE, "sha256sum"]:
            checksum = "0" * 64 if self.bad_sha else hashlib.sha256(self.staging[args[-1]]).hexdigest()
            text = checksum + "  " + args[-1] + "\n"
        elif args[:4] == ["shell", "run-as", runner.PACKAGE, "mv"]:
            self.published[args[-1]] = self.staging.pop(args[-2])
        elif args == ["shell", "am", "start", "-W", "-n", runner.ACTIVITY]:
            text = "Status: timeout\n" if self.launch_failure else "Status: ok\n"
        elif args == ["shell", "am", "force-stop", runner.PACKAGE]:
            pass
        elif args == ["uninstall", runner.PACKAGE]:
            if self.uninstall_failure:
                code = 1
            else:
                self.installed = False
                self.staging.clear()
                self.published.clear()
                text = "Success\n"
        else:
            case.fail("Unexpected command: " + repr(command))
        return subprocess.CompletedProcess(command, code, text, "private diagnostics must not escape" if code else "")


class VisionInstallerTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.model_file = self.root / "trusted.litertlm"
        self.weights = bytes(range(256)) * 3  # Authored bytes, not a model.
        self.model_file.write_bytes(self.weights)
        self.sha256 = hashlib.sha256(self.weights).hexdigest()
        self.apk = self.root / "validation/multimodal/android/build/outputs/apk/debug/experiment-vision-android-debug.apk"
        self.apk.parent.mkdir(parents=True)
        self.write_apk()
        (self.apk.parent / "output-metadata.json").write_text(json.dumps({
            "version": 3, "artifactType": {"type": "APK", "kind": "Directory"},
            "applicationId": runner.PACKAGE, "variantName": "debug", "elementType": "File",
            "elements": [{"type": "SINGLE", "filters": [], "outputFile": self.apk.name}],
        }))
        self.commands = Commands(self)
        self.builds = []
        self.counter = 0
        self.during_build = None

    def write_apk(self, extra=None):
        with zipfile.ZipFile(self.apk, "w") as archive:
            archive.writestr("AndroidManifest.xml", b"authored fixture")
            archive.writestr("DebugProbesKt.bin", bytes(1728))
            for name, content in (extra or {}).items():
                archive.writestr(name, content)

    def build(self, command, timeout_seconds):
        self.builds.append(command)
        self.assertEqual(1200, timeout_seconds)
        if self.during_build is not None:
            self.during_build()
        return 0

    def run_install(self, **changes):
        self.counter += 1
        self.output = self.root / f"results-{self.counter}"
        args = dict(serial="AUTHORIZED-PHONE", model_file=self.model_file, model_sha256=self.sha256,
                    output=self.output, root=self.root, adb="adb", aapt="aapt",
                    invoke=self.commands, build_runner=self.build)
        args.update(changes)
        return runner.run(**args)

    def report(self):
        return json.loads((self.output / "report.json").read_text())

    def adb_calls(self):
        return [command[3:] for command in self.commands.calls if command[0] == "adb"]

    def assert_scope(self):
        for args in self.adb_calls():
            for package in (runner.base.DEMO, runner.base.HOST, runner.base.TEST, "dev.ondevice.ai.sample.qwen"):
                self.assertNotIn(package, args)
            self.assertNotIn("instrument", args)
            self.assertNotIn("settings", args)
            self.assertNotIn("reboot", args)
        for command in self.commands.calls:
            self.assertFalse(any(str(argument).startswith(("http://", "https://")) for argument in command))

    def test_success_installs_new_app_publishes_profile_last_and_leaves_open(self):
        report = self.run_install()
        self.assertEqual("passed", report["status"])
        self.assertTrue(report["leaveInstalled"])
        self.assertFalse(report["inferenceAssessed"])
        self.assertTrue(self.commands.installed)
        published = self.commands.published
        self.assertEqual([runner.DEVICE_ROOT + "/model.litertlm", runner.DEVICE_ROOT + "/model.json"], list(published))
        self.assertEqual(self.weights, published[runner.DEVICE_ROOT + "/model.litertlm"])
        self.assertEqual({"schemaVersion": 1, "modelSizeBytes": len(self.weights), "modelSha256": self.sha256,
                          "runtimeVersion": "0.20.0"}, json.loads(published[runner.DEVICE_ROOT + "/model.json"]))
        self.assertTrue(all(source.closed for source in self.commands.descriptors))
        self.assertFalse(self.commands.staging)
        self.assertEqual(len(self.weights) + self.apk.stat().st_size + 1024 ** 3,
                         report["deviceStorage"]["requiredBytes"])
        self.assertGreaterEqual(report["deviceStorage"]["availableBytes"], report["deviceStorage"]["requiredBytes"])
        self.assertNotIn(["uninstall", runner.PACKAGE], self.adb_calls())
        self.assertEqual(["shell", "am", "start", "-W", "-n", runner.ACTIVITY], self.adb_calls()[-1])
        self.assertIn(":experiment-vision-android:assembleDebug", self.builds[0])
        receipt = json.dumps(report)
        self.assertNotIn("AUTHORIZED-PHONE", receipt)
        self.assertNotIn(str(self.model_file), receipt)
        self.assertNotIn("private diagnostics", receipt)
        self.assert_scope()

    def test_checksum_mismatch_or_invalid_checksum_prevents_all_device_access(self):
        for checksum in ("0" * 64, "INVALID", "a" * 63):
            with self.subTest(checksum=checksum):
                with self.assertRaises(runner.RunnerError):
                    self.run_install(model_sha256=checksum)
                self.assertEqual([], self.commands.calls)
                self.assertEqual([], self.builds)
                self.assertEqual("failed", self.report()["status"])

    def test_invalid_serial_is_rejected_before_build_and_device_access(self):
        for serial in ("", "-other-device", "phone;other", "phone\n"):
            with self.subTest(serial=serial):
                with self.assertRaises(runner.RunnerError):
                    self.run_install(serial=serial)
        self.assertEqual([], self.commands.calls)
        self.assertEqual([], self.builds)

    def test_existing_or_appearing_package_is_preserved(self):
        for appeared in (False, True):
            with self.subTest(appeared=appeared):
                self.commands = Commands(self)
                self.commands.preexisting = not appeared
                self.commands.appear_before_install = appeared
                with self.assertRaisesRegex(runner.RunnerError, "left untouched"):
                    self.run_install()
                self.assertFalse(any(args[0] in {"install", "uninstall"} for args in self.adb_calls()))
                self.assertTrue(self.commands.preexisting)
                self.assert_scope()

    def test_install_race_or_lost_acknowledgement_never_claims_or_removes_install(self):
        for scenario in ("race", "lost_install_reply"):
            with self.subTest(scenario=scenario):
                self.commands = Commands(self)
                setattr(self.commands, scenario, True)
                with self.assertRaisesRegex(runner.RunnerError, "left untouched"):
                    self.run_install()
                self.assertNotIn(["uninstall", runner.PACKAGE], self.adb_calls())
                self.assertNotIn(["shell", "am", "force-stop", runner.PACKAGE], self.adb_calls())
                self.assertEqual([], self.report()["cleanup"]["removedPackages"])
                self.assertFalse(self.report()["leaveInstalled"])

    def test_transfer_failures_remove_only_the_confirmed_new_install(self):
        for scenario in ("transfer_failure", "bad_sha", "truncated", "launch_failure"):
            with self.subTest(scenario=scenario):
                self.commands = Commands(self)
                setattr(self.commands, scenario, True)
                with self.assertRaises(runner.RunnerError):
                    self.run_install()
                self.assertFalse(self.commands.installed)
                self.assertIn(["uninstall", runner.PACKAGE], self.adb_calls())
                self.assertEqual([runner.PACKAGE], self.report()["cleanup"]["removedPackages"])
                self.assertFalse(self.report()["leaveInstalled"])
                self.assert_scope()

    def test_keyboard_interrupt_drains_transfer_source_and_attempts_owned_cleanup(self):
        self.commands.interrupt_transfer = True
        with self.assertRaises(KeyboardInterrupt):
            self.run_install()
        self.assertFalse(self.commands.installed)
        self.assertTrue(all(source.closed for source in self.commands.descriptors))
        self.assertEqual("failed", self.report()["status"])
        self.assert_scope()

    def test_model_change_after_verification_is_caught_on_device(self):
        self.during_build = lambda: self.model_file.write_bytes(b"x" * len(self.weights))
        with self.assertRaisesRegex(runner.RunnerError, "checksum differs"):
            self.run_install()
        self.assertFalse(self.commands.installed)
        self.assertNotIn(runner.DEVICE_ROOT + "/model.json", self.commands.published)
        self.assert_scope()

    def test_uninstall_failure_is_recorded_and_not_reported_as_success(self):
        self.commands.bad_sha = True
        self.commands.uninstall_failure = True
        with self.assertRaises(runner.RunnerError):
            self.run_install()
        report = self.report()
        self.assertEqual("failed", report["status"])
        self.assertEqual([runner.PACKAGE], report["cleanup"]["errors"])
        self.assertFalse(report["leaveInstalled"])
        self.assertTrue(self.commands.installed)

    def test_wrong_apk_identity_internet_or_embedded_weights_prevents_install(self):
        for scenario in ("identity", "internet", "weights"):
            with self.subTest(scenario=scenario):
                self.commands = Commands(self)
                self.commands.package_name = "wrong.package" if scenario == "identity" else runner.PACKAGE
                self.commands.internet = scenario == "internet"
                self.write_apk({"assets/model.litertlm": b"fixture"} if scenario == "weights" else None)
                with self.assertRaises(runner.RunnerError):
                    self.run_install()
                self.assertFalse(any(args[0] in {"install", "uninstall"} for args in self.adb_calls()))
                self.assert_scope()

    def test_symlink_non_model_empty_and_oversized_sources_prevent_device_access(self):
        linked = self.root / "linked.litertlm"
        linked.symlink_to(self.model_file)
        with self.assertRaises(runner.RunnerError):
            self.run_install(model_file=linked)
        with mock.patch.object(runner, "MAX_MODEL_BYTES", len(self.weights) - 1):
            with self.assertRaises(runner.RunnerError):
                self.run_install()
        self.model_file.write_bytes(b"")
        with self.assertRaises(runner.RunnerError):
            self.run_install(model_sha256=hashlib.sha256(b"").hexdigest())
        with self.assertRaises(runner.RunnerError):
            self.run_install(model_file=self.root / "model.bin")
        self.assertEqual([], self.commands.calls)

    def test_existing_receipt_directory_is_preserved(self):
        output = self.root / "existing-results"
        output.mkdir()
        marker = output / "report.json"
        marker.write_text("preserve")
        with self.assertRaises(runner.RunnerError):
            self.run_install(output=output)
        self.assertEqual("preserve", marker.read_text())
        self.assertEqual([], self.commands.calls)

    def test_insufficient_device_storage_is_rejected_before_any_install_or_transfer(self):
        required = len(self.weights) + self.apk.stat().st_size + runner.DEVICE_HEADROOM_BYTES
        available = (required - 1) // 1024
        self.commands.disk_output = f"Filesystem 1K-blocks Used Available Use% Mounted on\n/dev/block/dm-1 20000000 1000000 {available} 5% /data\n"
        with self.assertRaisesRegex(runner.RunnerError, "Insufficient device storage"):
            self.run_install()
        self.assertFalse(any(args[0] in {"install", "uninstall"} or "run-as" in args for args in self.adb_calls()))
        self.assertEqual("failed", self.report()["status"])
        self.assertFalse(self.report()["leaveInstalled"])

    def test_unknown_or_malformed_device_storage_is_rejected_without_mutation(self):
        for output in ("private diagnostic", "", self.commands.disk_output + "/dev/other 10 1 9 10% /data\n",
                       self.commands.disk_output.replace(" /data", " /other"),
                       self.commands.disk_output.replace("19000000", "-1"),
                       self.commands.disk_output.replace("19000000", "21000000"),
                       self.commands.disk_output.replace("5%", "101%"), "x" * 8193):
            with self.subTest(output=output[:80]):
                self.commands = Commands(self)
                self.commands.disk_output = output
                with self.assertRaises(runner.RunnerError):
                    self.run_install()
                self.assertFalse(any(args[0] in {"install", "uninstall"} or "run-as" in args for args in self.adb_calls()))
                self.assertNotIn("private diagnostic", json.dumps(self.report()))

    def test_sufficient_storage_in_posix_or_android_header_formats_is_accepted(self):
        required = len(self.weights) + self.apk.stat().st_size + runner.DEVICE_HEADROOM_BYTES
        available = (required + 1023) // 1024
        for header in ("Filesystem 1024-blocks Used Available Capacity Mounted on",
                       "Filesystem 1K-blocks Used Available Use% Mounted on"):
            with self.subTest(header=header):
                self.commands = Commands(self)
                self.commands.disk_output = f"{header}\n/dev/block/dm-1 20000000 1000000 {available} 5% /data\n"
                report = self.run_install()
                self.assertEqual("passed", report["status"])
                self.assertEqual(available * 1024, report["deviceStorage"]["availableBytes"])

    def test_cli_requires_device_model_digest_and_output(self):
        for args in ([], ["--serial", "AUTHORIZED-PHONE"],
                     ["--serial", "AUTHORIZED-PHONE", "--model-file", str(self.model_file), "--output", "unused"]):
            with mock.patch("sys.stderr"), self.assertRaises(SystemExit) as failure:
                runner.main(args)
            self.assertEqual(2, failure.exception.code)

    def test_android_user_data_mount_is_accepted(self):
        self.commands.disk_output = self.commands.disk_output.replace(" /data", " /data/user/0")
        report = self.run_install()
        self.assertEqual("passed", report["status"])
        self.assertEqual(19_000_000 * 1024, report["deviceStorage"]["availableBytes"])


if __name__ == "__main__":
    unittest.main()
