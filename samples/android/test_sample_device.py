"""Offline orchestration checks: no SDK process, device, build, or network runs."""

import contextlib
import hashlib
import io
import json
from pathlib import Path
import signal
import struct
import subprocess
import tempfile
import unittest
from unittest import mock
import zipfile

import sample_device as runner


def passing_output(count=6):
    return (f"INSTRUMENTATION_STATUS: numtests={count}\nINSTRUMENTATION_STATUS_CODE: 0\n" * count
            + f"\nOK ({count} tests)\nINSTRUMENTATION_CODE: -1\n")


def phase_reports(expected):
    common = {"catalogSha256": expected["catalogSha256"], "modelAssetsSha256": expected["modelAssetsSha256"], "cleanupReservedBytes": 0}
    evidence = {
        "local-text": {"completeTurnPersisted": True, "secondStreamStarted": True,
                       "secondLoadReservationUnchanged": True, "reservedBytesAfterUnload": 0},
        "structured": {"typedObjectValidated": True, "requestedMode": "native_required"},
        "knowledge": {"firstMatchIsBicycle": True, "indexSurvivedActivityRecreation": True,
                      "reindexedAfterRecreation": False, "structuralCompletion": True},
        "system": {"generationAttempted": True, "downloadRequested": False,
                   "completeTurnPersisted": True, "readiness": "ready"},
    }
    return {phase: {"schemaVersion": 1, "status": "passed", "metrics": {**common, **evidence[phase]}}
            for phase in runner.PHASES}


class FakeCommands:
    def __init__(self, test):
        self.test = test
        self.calls = []
        self.installed = set()
        self.preexisting = {runner.DEMO}
        self.state = "device"
        self.locked = False
        self.wakefulness = "Awake"
        self.interactive = True
        self.lock_after_test_install = False
        self.wakefulness_after_test_install = None
        self.abi = "arm64-v8a"
        self.output = passing_output()
        self.instrument_code = 0
        self.package_override = None
        self.internet_packages = {runner.DEMO}
        self.target = runner.HOST
        self.test_runner = runner.RUNNER
        self.install_failure = None
        self.lost_install_reply = None
        self.uninstall_failure = None
        self.missing_phase = None
        self.phase_raw = {}
        self.reports = phase_reports(test.expected)
        self.bad_transfer_sha = False
        self.truncate_transfer = False
        self.transfer_exit = 0
        self.streamed_bytes = None
        self.interrupt_collect = None
        self.appear_on_recheck = None
        self.race_on_install = None
        self.package_checks = {}

    def __call__(self, command, **options):
        self.calls.append((command, options))
        self.test.assertFalse(options.get("shell", False))
        self.test.assertTrue(0 < options["timeout"] <= 1200)
        if command[0] == "aapt":
            apk = command[3]
            package = self.test.apk_package(apk)
            if command[2] == "badging":
                output = f"package: name='{self.package_override or package}'\n"
                if package != runner.TEST:
                    output += f"native-code: '{self.abi}'\n"
            elif command[2] == "permissions":
                output = f"package: {package}\n"
                if package in self.internet_packages:
                    output += "uses-permission: name='android.permission.INTERNET'\n"
            elif command[2] == "xmltree":
                output = ("E: manifest (line=2)\n  E: instrumentation (line=3)\n"
                          f'    A: android:name(0x01010003)="{self.test_runner}" (Raw: "ignored")\n'
                          f'    A: android:targetPackage(0x01010021)="{self.target}" (Raw: "ignored")\n'
                          '  E: application (line=4)\n    A: android:name="other.application"\n')
            else:
                self.test.fail("Unexpected aapt invocation")
            return subprocess.CompletedProcess(command, 0, output, "")
        self.test.assertEqual(["adb", "-s", "USB-SELECTED"], command[:3])
        arguments = command[3:]
        output, code = "", 0
        if arguments == ["get-state"]:
            output = self.state + "\n"
        elif arguments == ["shell", "getprop", "ro.product.cpu.abilist"]:
            output = self.abi + ",armeabi-v7a\n"
        elif arguments == ["shell", "dumpsys", "window", "policy"]:
            output = "  KeyguardServiceDelegate\n    showing=" + str(self.locked).lower() + "\n"
        elif arguments == ["shell", "dumpsys", "power"]:
            output = "  mWakefulness=" + self.wakefulness + "\n  mInteractive=" + str(self.interactive).lower() + "\n"
        elif arguments[:3] == ["shell", "pm", "path"]:
            package = arguments[-1]
            self.package_checks[package] = self.package_checks.get(package, 0) + 1
            if self.appear_on_recheck == package and self.package_checks[package] == 2:
                self.preexisting.add(package)
            output = f"package:/data/app/{package}/base.apk\n" if package in self.installed | self.preexisting else ""
        elif arguments[0] == "install":
            package = self.test.apk_package(arguments[-1])
            if self.race_on_install == package:
                self.preexisting.add(package)
                return subprocess.CompletedProcess(command, 0, "Failure [INSTALL_FAILED_ALREADY_EXISTS]\n", "")
            if self.install_failure == package:
                return subprocess.CompletedProcess(command, 1, "Failure\n", "private diagnostics")
            self.installed.add(package)
            if package == runner.TEST:
                if self.lock_after_test_install:
                    self.locked = True
                if self.wakefulness_after_test_install is not None:
                    self.wakefulness = self.wakefulness_after_test_install
            if self.lost_install_reply == package:
                raise subprocess.TimeoutExpired(command, 180, output="private diagnostics")
            output = "Performing Streamed Install\nSuccess\n"
        elif arguments[:3] == ["shell", "am", "instrument"]:
            output, code = self.output, self.instrument_code
        elif arguments[:4] == ["exec-out", "run-as", runner.HOST, "cat"]:
            phase = Path(arguments[-1]).stem
            if self.interrupt_collect == phase:
                self.interrupt_collect = None
                raise runner._Interrupted(signal.SIGTERM)
            if self.missing_phase == phase:
                return subprocess.CompletedProcess(command, 1, "", "missing")
            output = self.phase_raw.get(phase, json.dumps(self.reports[phase]))
        elif arguments == ["shell", "am", "force-stop", runner.HOST]:
            pass
        elif arguments[0] == "uninstall":
            package = arguments[-1]
            if self.uninstall_failure == package:
                return subprocess.CompletedProcess(command, 1, "Failure\n", "")
            self.installed.discard(package)
            output = "Success\n"
        elif arguments[:5] == ["shell", "-T", "run-as", runner.DEMO, "dd"]:
            self.test.assertIn("stdin", options)
            self.streamed_bytes = options["stdin"].read()
            if self.truncate_transfer:
                self.streamed_bytes = self.streamed_bytes[:-1]
            code = self.transfer_exit
        elif arguments[:6] == ["shell", "-T", "run-as", runner.DEMO, "wc", "-c"]:
            output = "  " + str(len(self.streamed_bytes)) + " " + runner.STAGING + "\n"
        elif arguments[:5] == ["shell", "-T", "run-as", runner.DEMO, "sha256sum"]:
            digest = "0" * 64 if self.bad_transfer_sha else hashlib.sha256(self.streamed_bytes).hexdigest()
            output = digest + "  " + runner.STAGING + "\n"
        elif arguments[:3] == ["shell", "run-as", runner.DEMO] and arguments[3] in {"mkdir", "mv", "rm"}:
            pass
        else:
            self.test.fail("Unexpected subprocess: " + repr(command))
        return subprocess.CompletedProcess(command, code, output, "")


class SampleDeviceTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.here = self.root / "samples/android"
        self.here.mkdir(parents=True)
        self.output = self.root / "results"
        self.assets = {"text/model.litertlm": b"tiny text fixture", "text/MODEL_CARD.md": b"text license",
                       "search/model.onnx": b"tiny graph fixture", "search/vocab.txt": b"vocabulary",
                       "search/MODEL_CARD.md": b"search license"}
        self.catalog = {"assets": [{"entry": name, "sizeBytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
                                   for name, data in self.assets.items()]}
        self.catalog_path = self.here / "app/src/main/assets/model-catalog.json"
        self.catalog_path.parent.mkdir(parents=True)
        self.catalog_path.write_text(json.dumps(self.catalog), encoding="utf-8")
        self.pack = self.root / "models.zip"
        self.write_pack()
        self.expected = runner._verify_pack(self.pack, self.catalog)
        self.expected["catalogSha256"] = runner._digest(self.catalog_path)
        self.apks = {
            runner.DEMO: self.here / "app/build/outputs/apk/demo/debug/sample-android-demo-debug.apk",
            runner.HOST: self.here / "app/build/outputs/apk/automation/debug/sample-android-automation-debug.apk",
            runner.TEST: self.here / "app/build/outputs/apk/androidTest/automation/debug/sample-android-automation-debug-androidTest.apk",
        }
        self.metadata = {}
        for package, apk in self.apks.items():
            apk.parent.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("AndroidManifest.xml", b"aapt fixture")
                if package == runner.TEST:
                    archive.writestr("assets/demo-models-v1.zip", self.pack.read_bytes())
                else:
                    archive.writestr("assets/model-catalog.json", self.catalog_path.read_bytes())
            variant = {runner.DEMO: "demoDebug", runner.HOST: "automationDebug", runner.TEST: "automationDebugAndroidTest"}[package]
            self.metadata[package] = {
                "version": 3, "artifactType": {"type": "APK", "kind": "Directory"}, "applicationId": package,
                "variantName": variant, "elements": [{"type": "SINGLE", "filters": [], "attributes": [], "outputFile": apk.name}],
                "elementType": "File", "minSdkVersionForDexing": 26,
            }
            self.write_metadata(package)
        self.commands = FakeCommands(self)
        self.builds = []
        self.catalog_patch = mock.patch.object(runner, "load_catalog", return_value=self.catalog)
        self.catalog_patch.start()
        self.addCleanup(self.catalog_patch.stop)

    def write_pack(self, assets=None):
        with zipfile.ZipFile(self.pack, "w", compression=zipfile.ZIP_STORED) as archive:
            for name, data in (self.assets if assets is None else assets).items():
                archive.writestr(name, data)

    def write_metadata(self, package):
        path = self.apks[package].parent / "output-metadata.json"
        path.write_text(json.dumps(self.metadata[package]), encoding="utf-8")

    def apk_package(self, path):
        return next(package for package, apk in self.apks.items() if str(apk) == str(path))

    def build(self, command, timeout_seconds):
        self.builds.append((command, timeout_seconds))
        return 0

    def run_action(self, action="test", **overrides):
        arguments = dict(action=action, serial="USB-SELECTED", output=self.output, here=self.here,
                         adb="adb", aapt="aapt", invoke=self.commands, build_runner=self.build)
        arguments.update(overrides)
        if arguments.get("with_models"):
            self.commands.output = passing_output(10)
        return runner.run(**arguments)

    def report(self):
        return json.loads((self.output / "report.json").read_text())

    def adb_arguments(self):
        return [command[3:] for command, _ in self.commands.calls if command[0] == "adb"]

    def assert_demo_untouched(self):
        for arguments in self.adb_arguments():
            self.assertNotIn(runner.DEMO, arguments)
            if arguments[0] == "install":
                self.assertNotEqual(runner.DEMO, self.apk_package(arguments[-1]))

    def test_pack_entry_count_is_rejected_before_zipfile_index_allocation(self):
        data = bytearray(self.pack.read_bytes())
        struct.pack_into("<HH", data, len(data) - 14, 65535, 65535)
        self.pack.write_bytes(data)
        with mock.patch.object(runner.zipfile, "ZipFile") as constructor:
            with self.assertRaisesRegex(runner.RunnerError, "directory"):
                runner._verify_pack(self.pack, self.catalog)
            constructor.assert_not_called()

    def test_pack_directory_bounds_and_shape_are_checked_before_zipfile_allocation(self):
        original = self.pack.read_bytes()
        oversized = bytearray(original)
        struct.pack_into("<L", oversized, len(oversized) - 10, 65537)
        wrong_offset = bytearray(original)
        struct.pack_into("<L", wrong_offset, len(wrong_offset) - 6, 0)
        multi_disk = bytearray(original)
        struct.pack_into("<H", multi_disk, len(multi_disk) - 18, 1)
        for data in (oversized, wrong_offset, multi_disk, original + b"comment", original[:-1], b"PK"):
            with self.subTest(size=len(data)):
                self.pack.write_bytes(data)
                with mock.patch.object(runner.zipfile, "ZipFile") as constructor:
                    with self.assertRaisesRegex(runner.RunnerError, "directory"):
                        runner._verify_pack(self.pack, self.catalog)
                    constructor.assert_not_called()

    def test_default_runs_exactly_six_ui_tests_and_cleans_only_owned_packages(self):
        result = self.run_action()
        self.assertEqual("passed", result["status"])
        self.assertEqual(6, result["passingTests"])
        self.assertEqual({}, result["phases"])
        self.assertEqual([runner.TEST, runner.HOST], result["cleanup"]["removedPackages"])
        self.assertFalse(self.commands.installed)
        self.assertEqual({runner.DEMO}, self.commands.preexisting)
        self.assert_demo_untouched()
        command, timeout = self.builds[0]
        self.assertEqual(1200, timeout)
        self.assertEqual([str(self.root / "gradlew"), "-p", str(self.root)], command[:3])
        self.assertEqual([":sample-android:assembleAutomationDebug", ":sample-android:assembleAutomationDebugAndroidTest"],
                         [argument for argument in command if argument.startswith(":")])
        self.assertIn("-PsampleAbi=arm64-v8a", command)
        self.assertIn("-PsampleModelTests=false", command)
        instrumentation = next(args for args in self.adb_arguments() if "instrument" in args)
        self.assertEqual(["-w", "-r", "-e", "disableAnalytics", "true", "-e", "class",
                          runner.BASIC_UI_CLASS + "," + runner.UI_CLASS, runner.TEST + "/" + runner.RUNNER], instrumentation[3:])
        self.assertNotIn("USB-SELECTED", (self.output / "report.json").read_text())
        self.assertTrue(all("-r" not in item for item in self.adb_arguments() if item[0] == "install"))

    def test_metadata_selects_new_module_apks_and_ignores_stale_old_prefix_files(self):
        for package, apk in self.apks.items():
            old = apk.with_name(apk.name.replace("sample-android-", "app-", 1))
            old.write_bytes(b"stale APK from the old project name")
        self.run_action()
        installed = [item[-1] for item in self.adb_arguments() if item[0] == "install"]
        self.assertEqual([str(self.apks[runner.HOST]), str(self.apks[runner.TEST])], installed)

    def test_metadata_rejects_paths_outside_fixed_variant_directory_before_apk_inspection(self):
        outside = self.root / "outside.apk"
        outside.write_bytes(b"must never be inspected or installed")
        names = ("../outside.apk", "../../outside.apk", str(outside), "nested/model.apk", "nested\\model.apk", "..apk", "model.zip")
        for index, name in enumerate(names):
            with self.subTest(name=name), mock.patch.object(runner, "_inspect_apk") as inspect:
                self.metadata[runner.HOST]["elements"][0]["outputFile"] = name
                self.write_metadata(runner.HOST)
                with self.assertRaisesRegex(runner.RunnerError, "basename"):
                    self.run_action(output=self.root / f"invalid-output-{index}")
                inspect.assert_not_called()
        self.assertFalse(any(item[0] == "install" for item in self.adb_arguments()))

    def test_metadata_rejects_multiple_outputs_even_when_both_are_valid_apks(self):
        element = self.metadata[runner.HOST]["elements"][0]
        self.metadata[runner.HOST]["elements"] = [element, dict(element)]
        self.write_metadata(runner.HOST)
        with self.assertRaisesRegex(runner.RunnerError, "exactly one"):
            self.run_action()
        self.assertFalse(any(item[0] == "install" for item in self.adb_arguments()))

    def test_metadata_requires_correct_package_variant_supported_schema_and_existing_regular_apk(self):
        original = self.metadata[runner.HOST]
        cases = (("applicationId", runner.DEMO), ("variantName", "demoDebug"), ("version", True),
                 ("version", 2), ("elements", []), ("artifactType", {"type": "AAR", "kind": "Directory"}))
        for index, (key, value) in enumerate(cases):
            with self.subTest(key=key, value=value):
                self.metadata[runner.HOST] = {**original, key: value}
                self.write_metadata(runner.HOST)
                with self.assertRaises(runner.RunnerError):
                    self.run_action(output=self.root / f"bad-metadata-{index}")
        self.metadata[runner.HOST] = original
        self.write_metadata(runner.HOST)
        self.apks[runner.HOST].unlink()
        self.apks[runner.HOST].symlink_to(self.apks[runner.DEMO])
        with self.assertRaises(runner.RunnerError):
            self.run_action(output=self.root / "linked-apk")
        self.apks[runner.HOST].unlink()
        with self.assertRaisesRegex(runner.RunnerError, "missing"):
            self.run_action(output=self.root / "missing-apk")
        self.assertFalse(any(item[0] == "install" for item in self.adb_arguments()))

    def test_models_are_verified_staged_embedded_and_all_four_reports_collected_before_cleanup(self):
        result = self.run_action(with_models=True, model_pack=self.pack)
        self.assertEqual(10, result["passingTests"])
        self.assertEqual(set(runner.PHASES), set(result["phases"]))
        self.assertEqual(self.pack.read_bytes(), (self.here / "app/build/deviceTestAssets/demo-models-v1.zip").read_bytes())
        self.assertEqual([str(self.root / "gradlew"), "-p", str(self.root)], self.builds[0][0][:3])
        self.assertIn("-PsampleModelTests=true", self.builds[0][0])
        args = self.adb_arguments()
        instrumentation = next(item for item in args if "instrument" in item)
        classes = instrumentation[instrumentation.index("class") + 1]
        self.assertEqual(runner.BASIC_UI_CLASS + "," + runner.UI_CLASS + "," + runner.MODEL_CLASS, classes)
        stop = args.index(["shell", "am", "force-stop", runner.HOST])
        collect = next(index for index, item in enumerate(args) if item[:2] == ["exec-out", "run-as"])
        remove = next(index for index, item in enumerate(args) if item[0] == "uninstall")
        self.assertLess(stop, collect)
        self.assertLess(collect, remove)
        self.assertEqual(self.expected, result["modelPack"])
        for phase in runner.PHASES:
            self.assertTrue((self.output / f"{phase}.json").is_file())
        self.assert_demo_untouched()

    def test_install_preserves_demo_data_leaves_it_installed_and_streams_a_verified_pack(self):
        result = self.run_action("install", model_pack=self.pack)
        self.assertEqual(runner.DEMO, result["installedPackage"])
        self.assertEqual({runner.DEMO}, self.commands.installed)
        self.assertEqual([], result["cleanup"]["removedPackages"])
        self.assertEqual(self.pack.read_bytes(), self.commands.streamed_bytes)
        self.assertEqual({"sizeBytes": self.pack.stat().st_size, "sha256": runner._digest(self.pack),
                          "transport": "adb-shell-no-pty"}, result["modelPackTransfer"])
        self.assertEqual(self.pack.stat().st_size, result["modelPack"]["sizeBytes"])
        args = self.adb_arguments()
        transfer = next(index for index, item in enumerate(args) if item[:5] == ["shell", "-T", "run-as", runner.DEMO, "dd"])
        measured = args.index(["shell", "-T", "run-as", runner.DEMO, "wc", "-c", runner.STAGING])
        hashed = args.index(["shell", "-T", "run-as", runner.DEMO, "sha256sum", runner.STAGING])
        published = args.index(["shell", "run-as", runner.DEMO, "mv", runner.STAGING, runner.INBOX])
        self.assertLess(transfer, measured)
        self.assertLess(measured, hashed)
        self.assertLess(hashed, published)
        self.assertFalse(any(item[0] == "exec-in" for item in args))
        self.assertIn(["shell", "run-as", runner.DEMO, "mv", runner.STAGING, runner.INBOX], args)
        self.assertFalse(any("uninstall" in item or "force-stop" in item or "instrument" in item for item in args))
        self.assertIn("-r", next(item for item in args if item[0] == "install"))
        command = self.builds[0][0]
        self.assertEqual([str(self.root / "gradlew"), "-p", str(self.root)], command[:3])
        self.assertEqual([":sample-android:assembleDemoDebug"], [argument for argument in command if argument.startswith(":")])

    def test_install_without_models_does_not_read_catalog_or_stream_files(self):
        self.run_action("install")
        runner.load_catalog.assert_not_called()
        self.assertIsNone(self.commands.streamed_bytes)

    def test_bad_transfer_is_not_published_and_does_not_uninstall_demo(self):
        self.commands.bad_transfer_sha = True
        with self.assertRaisesRegex(runner.RunnerError, "checksum differs"):
            self.run_action("install", model_pack=self.pack)
        self.assertFalse(any("mv" in item for item in self.adb_arguments()))
        self.assertIn(["shell", "run-as", runner.DEMO, "rm", "-f", runner.STAGING], self.adb_arguments())
        self.assertEqual({runner.DEMO}, self.commands.installed)
        self.assertNotIn("modelPackTransfer", self.report())

    def test_truncated_transfer_with_zero_exit_is_rejected_by_size_before_hash_or_publish(self):
        self.commands.truncate_transfer = True
        with self.assertRaisesRegex(runner.RunnerError, "size differs"):
            self.run_action("install", model_pack=self.pack)
        args = self.adb_arguments()
        self.assertFalse(any("sha256sum" in item or "mv" in item for item in args))
        self.assertIn(["shell", "run-as", runner.DEMO, "rm", "-f", runner.STAGING], args)
        self.assertNotIn("modelPackTransfer", self.report())
        self.assertEqual({runner.DEMO}, self.commands.installed)

    def test_remote_transfer_failure_is_not_mistaken_for_completed_stdin_delivery(self):
        self.commands.transfer_exit = 1
        with self.assertRaisesRegex(runner.RunnerError, "Could not stream"):
            self.run_action("install", model_pack=self.pack)
        args = self.adb_arguments()
        self.assertFalse(any("wc" in item or "sha256sum" in item or "mv" in item for item in args))
        self.assertIn(["shell", "run-as", runner.DEMO, "rm", "-f", runner.STAGING], args)
        self.assertNotIn("modelPackTransfer", self.report())

    def test_preexisting_host_or_test_package_is_never_modified(self):
        for package in (runner.HOST, runner.TEST):
            with self.subTest(package=package):
                self.commands.preexisting = {runner.DEMO, package}
                with self.assertRaisesRegex(runner.RunnerError, "already exists"):
                    self.run_action(output=self.root / package)
                self.assertFalse(any(item[0] in {"install", "uninstall"} for item in self.adb_arguments()))
                self.assertFalse(self.builds)

    def test_locked_or_unavailable_device_is_rejected_without_changing_settings(self):
        self.commands.locked = True
        with self.assertRaisesRegex(runner.RunnerError, "Unlock"):
            self.run_action()
        self.assertFalse(any(item[0] in {"install", "uninstall"} for item in self.adb_arguments()))
        self.assertFalse(self.builds)

    def test_sleeping_noninteractive_or_unknown_power_is_rejected_before_build(self):
        for index, (wakefulness, interactive) in enumerate((("Dozing", True), ("Dreaming", True),
                                                           ("Asleep", False), ("Awake", False), ("", True))):
            with self.subTest(wakefulness=wakefulness, interactive=interactive):
                self.commands.wakefulness = wakefulness
                self.commands.interactive = interactive
                with self.assertRaisesRegex(runner.RunnerError, "awake and interactive"):
                    self.run_action(output=self.root / f"power-{index}")
                self.assertFalse(any(item[0] in {"install", "uninstall"} or "instrument" in item for item in self.adb_arguments()))
                self.assertFalse(self.builds)
                self.assert_demo_untouched()

    def test_device_locking_during_install_prevents_instrumentation_and_cleans_owned_packages(self):
        self.commands.lock_after_test_install = True
        with self.assertRaisesRegex(runner.RunnerError, "Unlock"):
            self.run_action(with_models=True, model_pack=self.pack)
        arguments = self.adb_arguments()
        self.assertEqual(2, sum(item[0] == "install" for item in arguments))
        self.assertFalse(any("instrument" in item for item in arguments))
        policy_checks = [index for index, item in enumerate(arguments) if item == ["shell", "dumpsys", "window", "policy"]]
        self.assertEqual(2, len(policy_checks))
        self.assertGreater(policy_checks[-1], max(index for index, item in enumerate(arguments) if item[0] == "install"))
        self.assertEqual([runner.TEST, runner.HOST], self.report()["cleanup"]["removedPackages"])
        self.assertFalse(self.commands.installed)
        self.assertEqual("failed", self.report()["status"])
        self.assertEqual({}, self.report()["phases"])
        self.assert_demo_untouched()

    def test_device_dozing_after_install_prevents_instrumentation_and_cleans_owned_packages(self):
        self.commands.wakefulness_after_test_install = "Dozing"
        with self.assertRaisesRegex(runner.RunnerError, "awake and interactive"):
            self.run_action()
        arguments = self.adb_arguments()
        self.assertEqual(2, sum(item[0] == "install" for item in arguments))
        self.assertFalse(any("instrument" in item for item in arguments))
        power_checks = [index for index, item in enumerate(arguments) if item == ["shell", "dumpsys", "power"]]
        self.assertEqual(2, len(power_checks))
        self.assertGreater(power_checks[-1], max(index for index, item in enumerate(arguments) if item[0] == "install"))
        self.assertEqual([runner.TEST, runner.HOST], self.report()["cleanup"]["removedPackages"])
        self.assertFalse(self.commands.installed)
        self.assertEqual("failed", self.report()["status"])
        self.assert_demo_untouched()

    def test_install_action_needs_no_unlocked_or_awake_device(self):
        self.commands.locked = True
        self.commands.wakefulness = "Dozing"
        result = self.run_action("install")
        self.assertEqual("passed", result["status"])
        self.assertFalse(any(item[:2] == ["shell", "dumpsys"] for item in self.adb_arguments()))
        self.assertEqual({runner.DEMO}, self.commands.installed)

    def test_host_installed_during_build_is_not_replaced_or_removed(self):
        self.commands.appear_on_recheck = runner.HOST
        with self.assertRaisesRegex(runner.RunnerError, "appeared before"):
            self.run_action()
        self.assertIn(runner.HOST, self.commands.preexisting)
        self.assertFalse(any(item[0] in {"install", "uninstall"} for item in self.adb_arguments()))

    def test_already_exists_during_install_is_not_owned_or_removed(self):
        self.commands.race_on_install = runner.TEST
        with self.assertRaisesRegex(runner.RunnerError, "concurrently"):
            self.run_action()
        self.assertIn(runner.TEST, self.commands.preexisting)
        self.assertEqual([runner.HOST], self.report()["cleanup"]["removedPackages"])
        self.assertNotIn(["uninstall", runner.TEST], self.adb_arguments())
        self.assertFalse(self.commands.installed)

    def test_apk_identity_network_permission_abi_and_runner_target_are_checked_before_install(self):
        for field, value in (("package_override", "different.app"), ("internet_packages", {runner.DEMO, runner.HOST}),
                             ("abi", "x86_64"), ("target", runner.DEMO), ("test_runner", "different.Runner")):
            with self.subTest(field=field):
                original = getattr(self.commands, field)
                setattr(self.commands, field, value)
                with self.assertRaises(runner.RunnerError):
                    self.run_action(output=self.root / field)
                setattr(self.commands, field, original)
        self.assertFalse(any(item[0] == "install" for item in self.adb_arguments()))

    def test_demo_requires_internet_and_both_isolated_packages_reject_it(self):
        self.commands.internet_packages.clear()
        with self.assertRaisesRegex(runner.RunnerError, "demo APK must request INTERNET"):
            self.run_action("install")
        self.assertFalse(any(item[0] == "install" for item in self.adb_arguments()))
        self.commands.internet_packages = {runner.DEMO}
        runner._inspect_apk(self.commands, "aapt", self.apks[runner.DEMO], runner.DEMO, "arm64-v8a")
        for package in (runner.HOST, runner.TEST):
            with self.subTest(package=package):
                self.commands.internet_packages = {runner.DEMO, package}
                with self.assertRaisesRegex(runner.RunnerError, "Isolated test APKs must not request INTERNET"):
                    runner._inspect_apk(self.commands, "aapt", self.apks[package], package, "arm64-v8a")

    def test_skip_build_still_verifies_apks_and_embedded_model_pack(self):
        with zipfile.ZipFile(self.apks[runner.TEST], "w") as archive:
            archive.writestr("assets/demo-models-v1.zip", b"outdated pack")
        with self.assertRaisesRegex(runner.RunnerError, "different model pack"):
            self.run_action(skip_build=True, with_models=True, model_pack=self.pack)
        self.assertFalse(self.builds)
        self.assertFalse(any(item[0] == "install" for item in self.adb_arguments()))

    def test_stale_host_catalog_is_rejected_before_installation(self):
        with zipfile.ZipFile(self.apks[runner.HOST], "w") as archive:
            archive.writestr("assets/model-catalog.json", b"stale catalog")
        with self.assertRaisesRegex(runner.RunnerError, "catalog differs"):
            self.run_action(skip_build=True, with_models=True, model_pack=self.pack)
        self.assertFalse(any(item[0] == "install" for item in self.adb_arguments()))

    def test_instrumentation_failure_despite_zero_exit_cleans_packages(self):
        self.commands.output = passing_output() + "FAILURES!!!\n"
        with self.assertRaisesRegex(runner.RunnerError, "exactly 6"):
            self.run_action()
        self.assertFalse(self.commands.installed)
        self.assertEqual("failed", self.report()["status"])
        self.assert_demo_untouched()

    def test_lost_install_reply_is_reconciled_and_only_new_packages_are_removed(self):
        self.commands.lost_install_reply = runner.TEST
        with self.assertRaises(runner.RunnerError):
            self.run_action()
        self.assertFalse(self.commands.installed)
        self.assertEqual([runner.TEST, runner.HOST], self.report()["cleanup"]["removedPackages"])
        self.assertNotIn("private diagnostics", (self.output / "report.json").read_text())

    def test_partial_install_failure_removes_only_the_successful_install(self):
        self.commands.install_failure = runner.TEST
        with self.assertRaises(runner.RunnerError):
            self.run_action()
        self.assertEqual([runner.HOST], self.report()["cleanup"]["removedPackages"])
        self.assertFalse(self.commands.installed)

    def test_cleanup_failure_cannot_report_success(self):
        self.commands.uninstall_failure = runner.HOST
        with self.assertRaises(runner.RunnerError):
            self.run_action()
        self.assertEqual("failed", self.report()["status"])
        self.assertEqual([runner.HOST], self.report()["cleanup"]["errors"])

    def test_unavailable_system_is_an_observation_only_without_generation_or_download(self):
        report = self.commands.reports["system"]
        report["status"] = "observed_unavailable"
        report["metrics"].update(generationAttempted=False, downloadRequested=False, generationPassed=False, readiness="unsupported_device")
        result = self.run_action(with_models=True, model_pack=self.pack)
        self.assertEqual("passed", result["status"])
        self.assertEqual("observed_unavailable", result["phases"]["system"]["status"])

    def test_false_system_observation_invalidates_otherwise_passing_instrumentation(self):
        report = self.commands.reports["system"]
        report["status"] = "observed_unavailable"
        report["metrics"].update(generationAttempted=True, generationPassed=False)
        with self.assertRaises(runner.RunnerError):
            self.run_action(with_models=True, model_pack=self.pack)
        self.assertEqual(["system"], self.report()["reportErrors"])
        self.assertFalse(self.commands.installed)

    def test_missing_report_failed_phase_wrong_provenance_and_cleanup_are_failures(self):
        cases = ("missing", "failed", "checksum", "cleanup", "boolean-version", "private-field", "duplicate", "nonfinite")
        for case in cases:
            with self.subTest(case=case):
                self.commands.reports = phase_reports(self.expected)
                self.commands.missing_phase = "structured" if case == "missing" else None
                self.commands.phase_raw = {}
                report = self.commands.reports["structured"]
                if case == "failed":
                    report["status"] = "failed"
                elif case == "checksum":
                    report["metrics"]["catalogSha256"] = "0" * 64
                elif case == "cleanup":
                    report["metrics"]["cleanupReservedBytes"] = 1
                elif case == "boolean-version":
                    report["schemaVersion"] = True
                elif case == "private-field":
                    report["metrics"]["android_id"] = "private"
                elif case == "duplicate":
                    self.commands.phase_raw["structured"] = '{"status":"passed","status":"failed"}'
                elif case == "nonfinite":
                    self.commands.phase_raw["structured"] = '{"schemaVersion":NaN}'
                output = self.root / case
                with self.assertRaises(runner.RunnerError):
                    self.run_action(with_models=True, model_pack=self.pack, output=output)
                evidence = json.loads((output / "report.json").read_text())
                self.assertIn("structured", evidence["reportErrors"])
                self.assertFalse(self.commands.installed)

    def test_interruption_during_report_collection_still_cleans_both_packages(self):
        self.commands.interrupt_collect = "structured"
        with self.assertRaises(runner._Interrupted):
            self.run_action(with_models=True, model_pack=self.pack)
        self.assertFalse(self.commands.installed)
        self.assertEqual("failed", self.report()["status"])
        self.assert_demo_untouched()

    def test_invalid_selector_and_model_opt_in_are_rejected_before_subprocesses(self):
        for values in ({"serial": ""}, {"serial": "--all"}, {"serial": "device;command"},
                       {"with_models": True}, {"model_pack": self.pack}):
            with self.subTest(values=values), self.assertRaises(runner.RunnerError):
                self.run_action(**values)
        self.assertFalse(self.commands.calls)

    def test_invalid_pack_cannot_install_or_build(self):
        self.write_pack({**self.assets, "unexpected.txt": b"extra"})
        with self.assertRaises(runner.RunnerError):
            self.run_action("install", model_pack=self.pack)
        self.assertFalse(self.commands.calls)
        self.assertFalse(self.builds)

    def test_existing_output_is_not_overwritten(self):
        self.output.mkdir()
        marker = self.output / "report.json"
        marker.write_text("keep existing results")
        with self.assertRaises(runner.RunnerError):
            self.run_action()
        self.assertEqual("keep existing results", marker.read_text())
        self.assertFalse(self.commands.calls)

    def test_cli_requires_an_explicit_serial(self):
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as failure:
            runner.main(["test"])
        self.assertEqual(2, failure.exception.code)
        self.assertFalse(self.commands.calls)

    def test_pack_rejects_modified_content_missing_and_traversal_members(self):
        candidates = ({**self.assets, "search/vocab.txt": b"WRONG TEXT"},
                      {key: value for key, value in self.assets.items() if key != "search/vocab.txt"},
                      {**self.assets, "../outside": b"extra"})
        for assets in candidates:
            with self.subTest(entries=list(assets)):
                self.write_pack(assets)
                with self.assertRaises(runner.RunnerError):
                    runner._verify_pack(self.pack, self.catalog)

    def test_pack_rejects_symlink_paths_and_symlink_zip_members(self):
        link = self.root / "pack-link.zip"
        link.symlink_to(self.pack)
        with self.assertRaises(runner.RunnerError):
            runner._verify_pack(link, self.catalog)
        with zipfile.ZipFile(self.pack, "w") as archive:
            for name, value in self.assets.items():
                info = zipfile.ZipInfo(name)
                info.create_system = 3
                info.external_attr = 0o120777 << 16
                archive.writestr(info, value)
        with self.assertRaises(runner.RunnerError):
            runner._verify_pack(self.pack, self.catalog)

    def test_stage_detects_model_change_after_verification(self):
        self.pack.write_bytes(b"changed")
        with self.assertRaisesRegex(runner.RunnerError, "changed"):
            runner._stage_pack(self.pack, self.here, self.expected)
        self.assertFalse((self.here / "app/build/deviceTestAssets/demo-models-v1.zip").exists())

    def test_instrumentation_parser_requires_exact_completion_not_only_adb_exit(self):
        self.assertTrue(runner._instrumentation_passed(passing_output(), 6))
        self.assertTrue(runner._instrumentation_passed(passing_output(10), 10))
        for output in (passing_output(4), passing_output(8), passing_output(10), passing_output().replace("-1", "0"),
                       passing_output().replace("numtests=6", "numtests=10"),
                       passing_output().replace("STATUS_CODE: 0", "STATUS_CODE: -2", 1),
                       passing_output() + "INSTRUMENTATION_CODE: -1\n", passing_output() + "shortMsg=Process crashed\n"):
            with self.subTest(output=output):
                self.assertFalse(runner._instrumentation_passed(output, 6))


if __name__ == "__main__":
    unittest.main()
