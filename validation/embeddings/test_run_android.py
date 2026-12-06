"""Offline orchestration tests: no adb, device, build, or model inference is executed."""

import contextlib
import io
import json
from pathlib import Path
import signal
import subprocess
import tempfile
import unittest
from unittest import mock

import run_android as runner


def passing_output():
    return "INSTRUMENTATION_STATUS_CODE: 0\n" * 4 + "\nOK (4 tests)\nINSTRUMENTATION_CODE: -1\n"


class FakeCommands:
    def __init__(self, test):
        self.test = test
        self.calls = []
        self.installed = set()
        self.preexisting = set()
        self.state = "device"
        self.emulator = "0"
        self.install_failure = None
        self.lost_install_reply = None
        self.uninstall_failure = None
        self.interrupt_collect = None
        self.missing_phase = None
        self.output = passing_output()
        self.instrument_code = 0
        self.package_override = None
        self.reports = {
            phase: {"schemaVersion": 1, "phase": phase, "status": "passed", **runner._provenance(test.here), "metrics": {"checks": 1}}
            for phase in runner.PHASES
        }

    def __call__(self, command, **options):
        self.calls.append((command, options))
        self.test.assertFalse(options.get("shell", False))
        if command[0] == "aapt":
            package = runner.TEST_APP if "androidTest" in command[-1] else runner.APP
            return subprocess.CompletedProcess(command, 0, f"package: name='{self.package_override or package}'\n", "")
        if command[0] == "git":
            output = "1" * 40 + "\n" if "rev-parse" in command else ""
            return subprocess.CompletedProcess(command, 0, output, "")
        self.test.assertEqual(["adb", "-s", "USB-SELECTED"], command[:3])
        arguments = command[3:]
        if arguments == ["get-state"]:
            return subprocess.CompletedProcess(command, 0, self.state + "\n", "")
        if arguments == ["shell", "getprop", "ro.kernel.qemu"]:
            return subprocess.CompletedProcess(command, 0, self.emulator + "\n", "")
        if arguments[:3] == ["shell", "pm", "path"]:
            package = arguments[-1]
            output = f"package:/data/app/{package}/base.apk\n" if package in self.installed | self.preexisting else ""
            return subprocess.CompletedProcess(command, 0, output, "")
        if arguments[0] == "install":
            package = runner.TEST_APP if "androidTest" in arguments[-1] else runner.APP
            if self.install_failure == package:
                return subprocess.CompletedProcess(command, 1, "Failure\n", "secret device diagnostics")
            self.installed.add(package)
            if self.lost_install_reply == package:
                raise subprocess.TimeoutExpired(command, 120, output="secret device diagnostics")
            return subprocess.CompletedProcess(command, 0, "Performing Streamed Install\nSuccess\n", "")
        if arguments[:3] == ["shell", "am", "instrument"]:
            return subprocess.CompletedProcess(command, self.instrument_code, self.output, "")
        if arguments[:4] == ["exec-out", "run-as", runner.APP, "cat"]:
            phase = Path(arguments[-1]).stem
            if self.interrupt_collect == phase:
                self.interrupt_collect = None
                raise runner._Interrupted(signal.SIGTERM)
            if phase == self.missing_phase:
                return subprocess.CompletedProcess(command, 1, "", "No such file")
            return subprocess.CompletedProcess(command, 0, json.dumps(self.reports[phase]), "")
        if arguments == ["shell", "am", "force-stop", runner.APP]:
            return subprocess.CompletedProcess(command, 0, "", "")
        if arguments[0] == "uninstall":
            package = arguments[-1]
            if self.uninstall_failure == package:
                return subprocess.CompletedProcess(command, 1, "Failure\n", "")
            self.installed.discard(package)
            return subprocess.CompletedProcess(command, 0, "Success\n", "")
        self.test.fail("Unexpected subprocess: " + repr(command))


class AndroidRunnerTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.here = self.root / "validation/embeddings"
        self.here.mkdir(parents=True)
        self.output = self.root / "results"
        self.lock = {"files": [{"path": "onnx/model.onnx", "sha256": "a" * 64}]}
        (self.here / "assets.lock.json").write_text(json.dumps(self.lock))
        (self.here / "corpus.json").write_text('{"schemaVersion":1}')
        (self.here / "reference.json").write_text(json.dumps({"model": {"graphSha256": "a" * 64}, "reference": {"onnxRuntime": "1.24.3"}}))
        for relative in ["debug/app-debug.apk", "androidTest/debug/app-debug-androidTest.apk"]:
            path = self.here / "android/app/build/outputs/apk" / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"authored APK fixture")
        self.commands = FakeCommands(self)
        self.prepared = []
        self.builds = []

    def build(self, command, timeout_seconds):
        self.builds.append((command, timeout_seconds))
        return 0

    def run_validation(self, **overrides):
        arguments = dict(serial="USB-SELECTED", output=self.output, here=self.here, adb="adb", aapt="aapt",
                         invoke=self.commands, build_runner=self.build, prepare_assets=lambda path: self.prepared.append(path))
        arguments.update(overrides)
        return runner.run(**arguments)

    def report(self):
        return json.loads((self.output / "report.json").read_text())

    def adb_arguments(self):
        return [command[3:] for command, _ in self.commands.calls if command[0] == "adb"]

    def test_success_uses_only_explicit_selector_collects_four_phases_and_removes_owned_packages(self):
        result = self.run_validation()
        self.assertEqual("passed", result["status"])
        self.assertEqual(set(runner.PHASES), set(result["phases"]))
        self.assertFalse(self.commands.installed)
        self.assertEqual([runner.TEST_APP, runner.APP], result["cleanup"]["removedPackages"])
        self.assertEqual(self.here, self.prepared[0])
        self.assertEqual(1200, self.builds[0][1])
        self.assertIn(":app:assembleDebugAndroidTest", self.builds[0][0])
        self.assertNotIn(["devices"], self.adb_arguments())
        arguments = self.adb_arguments()
        stop = arguments.index(["shell", "am", "force-stop", runner.APP])
        collect = next(index for index, args in enumerate(arguments) if args[0] == "exec-out")
        remove = next(index for index, args in enumerate(arguments) if args[0] == "uninstall")
        self.assertLess(stop, collect)
        self.assertLess(collect, remove)
        self.assertNotIn("USB-SELECTED", (self.output / "report.json").read_text())
        self.assertEqual("1" * 40, result["hostSourceCommit"])
        self.assertFalse(result["hostSourceDirty"])
        for command, options in self.commands.calls:
            if command[0] == "adb":
                expected = 900 if "instrument" in command else 120 if "install" in command else 30
                self.assertEqual(expected, options["timeout"])

    def test_skip_build_is_explicit_and_still_verifies_assets_apk_identity_and_phase_provenance(self):
        self.run_validation(skip_build=True)
        self.assertEqual([], self.builds)
        self.assertEqual([self.here], self.prepared)
        self.assertEqual(2, sum(command[0] == "aapt" for command, _ in self.commands.calls))

    def test_unavailable_unauthorized_and_emulator_targets_never_prepare_or_install(self):
        for state, emulator in [("unknown", "0"), ("unauthorized", "0"), ("device", "1")]:
            with self.subTest(state=state, emulator=emulator):
                self.output = self.root / ("result-" + state + emulator)
                self.commands.state, self.commands.emulator = state, emulator
                with self.assertRaises(runner.RunnerError):
                    self.run_validation()
                self.assertEqual("failed", self.report()["status"])
        self.assertEqual([], self.prepared)
        self.assertFalse(any(args[0] == "install" for args in self.adb_arguments()))

    def test_existing_app_or_test_package_is_never_changed(self):
        for package in [runner.APP, runner.TEST_APP]:
            with self.subTest(package=package):
                self.output = self.root / package
                self.commands.preexisting = {package}
                with self.assertRaisesRegex(runner.RunnerError, "already exists"):
                    self.run_validation()
        self.assertFalse(any(args[0] in {"install", "uninstall"} or "force-stop" in args for args in self.adb_arguments()))

    def test_build_failure_and_wrong_apk_identity_do_not_install_anything(self):
        with self.assertRaisesRegex(runner.RunnerError, "build failed"):
            self.run_validation(build_runner=lambda *args, **kwargs: 124)
        self.output = self.root / "wrong-apk"
        self.commands.package_override = "another.application"
        with self.assertRaisesRegex(runner.RunnerError, "identity differs"):
            self.run_validation()
        self.assertFalse(any(args[0] == "install" for args in self.adb_arguments()))

    def test_partial_install_failure_removes_only_the_app_that_succeeded(self):
        self.commands.install_failure = runner.TEST_APP
        with self.assertRaisesRegex(runner.RunnerError, "install"):
            self.run_validation()
        self.assertEqual([["uninstall", runner.APP]], [args for args in self.adb_arguments() if args[0] == "uninstall"])
        self.assertFalse(self.commands.installed)

    def test_lost_success_reply_is_confirmed_and_newly_installed_package_is_cleaned(self):
        self.commands.lost_install_reply = runner.TEST_APP
        with self.assertRaises(runner.RunnerError):
            self.run_validation()
        self.assertFalse(self.commands.installed)
        self.assertEqual([runner.TEST_APP, runner.APP], self.report()["cleanup"]["removedPackages"])

    def test_exit_zero_instrumentation_failure_still_collects_reports_and_cleans(self):
        self.commands.output = passing_output() + "INSTRUMENTATION_FAILED: secret diagnostics\n"
        with self.assertRaisesRegex(runner.RunnerError, "four passing"):
            self.run_validation()
        self.assertEqual(4, len(self.report()["phases"]))
        self.assertFalse(self.commands.installed)
        self.assertTrue((self.output / "instrumentation.txt").exists())

    def test_parser_rejects_skips_wrong_counts_abort_and_false_success(self):
        for output in [passing_output().replace("OK (4 tests)", "OK (3 tests)"),
                       passing_output() + "INSTRUMENTATION_STATUS_CODE: -3\n",
                       passing_output() + "INSTRUMENTATION_STATUS_CODE: -4\n",
                       passing_output().replace("INSTRUMENTATION_CODE: -1", "INSTRUMENTATION_CODE: 0"),
                       passing_output().replace("INSTRUMENTATION_STATUS_CODE: 0\n", "", 1),
                       passing_output() + "FAILURES!!!\n", "OK (4 tests)\n"]:
            self.assertFalse(runner._instrumentation_passed(output))

    def test_failed_missing_and_stale_phase_reports_fail_even_when_junit_passed(self):
        for label in ["failed", "missing", "stale"]:
            with self.subTest(label=label):
                self.output = self.root / label
                self.commands = FakeCommands(self)
                if label == "failed":
                    self.commands.reports["golden"]["status"] = "failed"
                elif label == "missing":
                    self.commands.missing_phase = "lifecycle"
                else:
                    self.commands.reports["golden"]["referenceSha256"] = "b" * 64
                with self.assertRaisesRegex(runner.RunnerError, "phase reports"):
                    self.run_validation()
                self.assertFalse(self.commands.installed)

    def test_private_identifier_fields_and_selected_identifier_values_are_not_saved(self):
        for value in [{"androidId": "secret"}, {"nested": {"device_name": "private"}}, {"text": "USB-SELECTED"}]:
            self.output = self.root / ("private-" + str(len(list(self.root.glob("private-*")))))
            self.commands = FakeCommands(self)
            self.commands.reports["golden"]["metrics"] = value
            with self.assertRaises(runner.RunnerError):
                self.run_validation()
            saved = (self.output / "report.json").read_text()
            self.assertNotIn("secret", saved)
            self.assertNotIn("USB-SELECTED", saved)

    def test_phase_name_must_match_its_requested_private_report_path(self):
        self.commands.reports["golden"]["phase"] = "retrieval"
        with self.assertRaisesRegex(runner.RunnerError, "phase reports"):
            self.run_validation()
        self.assertEqual(["golden"], self.report()["reportErrors"])
        self.assertFalse(self.commands.installed)

    def test_cleanup_failure_is_reported_without_hiding_the_original_test_failure(self):
        self.commands.output = "INSTRUMENTATION_FAILED\n"
        self.commands.uninstall_failure = runner.TEST_APP
        with self.assertRaisesRegex(runner.RunnerError, "four passing"):
            self.run_validation()
        self.assertIn(runner.TEST_APP, self.report()["cleanup"]["errors"])
        self.assertNotIn(runner.APP, self.commands.installed)

    def test_interrupt_during_collection_does_not_bypass_owned_package_cleanup(self):
        self.commands.interrupt_collect = "golden"
        with self.assertRaises(runner._Interrupted):
            self.run_validation()
        self.assertFalse(self.commands.installed)
        self.assertEqual("failed", self.report()["status"])

    def test_invalid_selector_and_existing_output_are_rejected_before_device_operations(self):
        for selector in ["", "two devices", "-option", "line\nend", "x" * 257]:
            with self.assertRaises(runner.RunnerError):
                self.run_validation(serial=selector)
        self.assertEqual([], self.commands.calls)
        self.output.mkdir()
        (self.output / "report.json").write_text("preserve")
        with self.assertRaises(runner.RunnerError):
            self.run_validation()
        self.assertEqual("preserve", (self.output / "report.json").read_text())

    def test_cli_requires_selector_and_never_calls_the_runner_for_missing_configuration(self):
        with mock.patch.object(runner, "run") as execute, contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as result:
                runner.main([])
            self.assertEqual(2, result.exception.code)
            execute.assert_not_called()


if __name__ == "__main__":
    unittest.main()
