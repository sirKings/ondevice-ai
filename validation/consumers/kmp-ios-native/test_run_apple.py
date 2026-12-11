import hashlib
import importlib.util
import json
import plistlib
import shutil
import signal
from pathlib import Path
import tempfile
import types
import unittest
from unittest import mock


SPEC = importlib.util.spec_from_file_location("run_apple", Path(__file__).parent / "acceptance/apple-model/run_apple.py")
runner = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(runner)


def status(probe, availability, elapsed=0):
    return "APPLE_NATIVE_STATUS " + json.dumps({"probe": probe, "elapsedMillis": elapsed,
                                               "availability": availability, "contextWindowTokens": 4096})


def positive_output():
    lines = [status(1, "NOT_READY"), status(2, "AVAILABLE", 500), *reversed(runner.MARKERS)]
    for name, counts in (("APPLE_MODEL_STREAM", {"attempts": 1, "updates": 3, "characters": 18}),
                         ("APPLE_MODEL_REUSE", {"characters": 12}), ("APPLE_MODEL_NATIVE_JSON", {"characters": 18})):
        lines.append(name + " " + json.dumps({**counts, "providerId": "apple-on-device", "location": "ON_DEVICE"}))
    return "\n".join(lines) + "\n"


class StrictAppleRunnerTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)

    def consumer(self):
        rows = []
        for index in range(13):
            path = self.root / f"input-{index}.txt"
            path.write_text("declared input")
            rows.append({"path": path.name, "sizeBytes": path.stat().st_size, "sha256": runner.sha256(path)})
        for name, raw in (("ios-app/Info.plist", plistlib.dumps({"CFBundleIdentifier": runner.BUNDLE_ID,
                           "CFBundleExecutable": runner.APP_NAME, "CFBundlePackageType": "APPL",
                           "UIApplicationSceneManifest": {}})), ("assets/tokens.onnx", b"authored tiny graph")):
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(raw)
            rows.append({"path": name, "sizeBytes": path.stat().st_size, "sha256": runner.sha256(path)})
        plan = self.root / "consumer-inputs.json"
        plan.write_text(json.dumps({"appleModelAcceptance": True, "trainedLiteRtAcceptance": False, "files": rows}))
        framework = self.root / "build/bin/iosSimulatorArm64/debugFramework/ConsumerCore.framework"
        framework.mkdir(parents=True)
        (framework / "ConsumerCore").write_text("mocked framework binary")
        output = self.root / "build/ios-app/iosSimulatorArm64"
        app = output / (runner.APP_NAME + ".app")
        app.mkdir(parents=True)
        (app / runner.APP_NAME).write_text("mocked app binary")
        shutil.copy2(self.root / "ios-app/Info.plist", app / "Info.plist")
        shutil.copy2(self.root / "assets/tokens.onnx", app / "tokens.onnx")
        (app / "Frameworks").mkdir()
        shutil.copytree(framework, app / "Frameworks/ConsumerCore.framework")
        proof = {"kind": "ordinary-uikit-consumer-app", "target": "iosSimulatorArm64",
                 "planSha256": runner.sha256(plan), "bundleIdentifier": runner.BUNDLE_ID,
                 "appFiles": runner.inventory(app), "frameworkOriginal": runner.inventory(framework)}
        (output / "app-provenance.json").write_text(json.dumps(proof))
        return runner.sha256(plan)

    def test_success_requires_real_stream_reuse_native_json_and_typed_readiness(self):
        result = runner.assess(positive_output())
        self.assertTrue(result["passed"])
        self.assertEqual([row["availability"] for row in result["nativeTransitions"]], ["NOT_READY", "AVAILABLE"])
        self.assertEqual(result["outputCounts"]["APPLE_MODEL_STREAM"]["updates"], 3)

    def test_terminal_unavailable_reasons_never_skip_or_pass_even_with_success_markers(self):
        for reason in ("NOT_ENABLED", "UNSUPPORTED_DEVICE", "MISSING_ENTITLEMENT", "QUOTA_EXHAUSTED", "NOT_READY"):
            with self.subTest(reason=reason):
                text = positive_output().replace(status(2, "AVAILABLE", 500), status(2, reason, 500))
                self.assertFalse(runner.assess(text)["passed"])

    def test_remote_identity_missing_visible_updates_duplicate_or_missing_marker_fails(self):
        for text in (positive_output().replace('"apple-on-device"', '"apple-pcc"'),
                     positive_output().replace('"updates": 3', '"updates": 0'),
                     positive_output() + runner.MARKERS[0] + "\n",
                     positive_output().replace(runner.MARKERS[-1] + "\n", "")):
            with self.subTest(text=text[:40]):
                self.assertFalse(runner.assess(text)["passed"])

    def test_extra_or_changed_consumer_input_is_rejected(self):
        plan = self.consumer()
        (self.root / "unexpected.kt").write_text("class Unreviewed")
        with self.assertRaisesRegex(ValueError, "Unexpected consumer"):
            runner.checked_inputs(self.root, plan)
        (self.root / "unexpected.kt").unlink()
        (self.root / "input-0.txt").write_text("changed")
        with self.assertRaisesRegex(ValueError, "input changed"):
            runner.checked_inputs(self.root, plan)

    def test_success_records_hashes_and_cleans_exact_owned_simulator(self):
        self.exercise(positive_output(), 0)

    def test_unavailable_app_is_failure_and_still_cleans_exact_owned_simulator(self):
        text = status(1, "NOT_ENABLED") + "\nKMP_IOS_APPLE_MODEL_CONSUMER_FAIL\n"
        self.exercise(text, 1)

    def test_explicit_failure_diagnostic_rejects_otherwise_positive_output(self):
        for diagnostic in ("APPLE_MODEL_FAILURE phase=stream type=IllegalStateException reason=UNKNOWN",
                           "APPLE_MODEL_FAILURE malformed"):
            self.assertFalse(runner.assess(positive_output() + diagnostic + "\n")["passed"])

    def test_packaged_resource_mutation_is_rejected_before_simulator_creation(self):
        plan = self.consumer()
        app = self.root / "build/ios-app/iosSimulatorArm64/AppleModelConsumer.app"
        (app / "tokens.onnx").write_text("changed graph")
        with mock.patch.object(runner.subprocess, "check_output") as process:
            with self.assertRaisesRegex(ValueError, "packaged application"):
                runner.run(self.root, plan, runner.RUNTIMES[0], "tampered")
            process.assert_not_called()

    def test_termination_signal_cleans_owned_simulator_and_restores_handlers(self):
        before = signal.getsignal(signal.SIGTERM)
        self.exercise(positive_output(), 1, interrupt=True)
        self.assertEqual(signal.getsignal(signal.SIGTERM), before)

    def exercise(self, text, exit_code, interrupt=False):
        plan = self.consumer()
        uid = "A706D9AC-BD12-47DB-8ADF-B981777A7BD2"
        calls = []

        def process(arguments, **kwargs):
            calls.append(arguments)
            if arguments[2] == "launch":
                if interrupt:
                    signal.getsignal(signal.SIGTERM)(signal.SIGTERM, None)
                kwargs["stdout"].write(text.encode())
                return types.SimpleNamespace(returncode=exit_code)
            if arguments[2] in ("shutdown", "delete"):
                self.assertEqual(signal.getsignal(signal.SIGTERM), signal.SIG_IGN)
            return types.SimpleNamespace(returncode=0)

        def captured(arguments, **kwargs):
            return json.dumps({"devices": {runner.RUNTIMES[0]: []}}) if arguments[2] == "list" else uid

        with mock.patch.object(runner.subprocess, "check_output", side_effect=captured), \
             mock.patch.object(runner.subprocess, "run", side_effect=process), \
             mock.patch.object(runner.shutil, "disk_usage", return_value=types.SimpleNamespace(free=8 * 1024**3)):
            result = runner.run(self.root, plan, runner.RUNTIMES[0], "test-run")
        self.assertEqual(result, 0 if exit_code == 0 else 1)
        report = json.loads((self.root / "build/acceptance/test-run.json").read_text())
        self.assertEqual(report["cleanup"], {"shutdownExit": 0, "deleteExit": 0, "confirmedAbsent": True})
        self.assertEqual(calls[-2:], [["xcrun", "simctl", "shutdown", uid], ["xcrun", "simctl", "delete", uid]])
        self.assertTrue(any(call[2] == "install" for call in calls))
        if interrupt:
            self.assertEqual(report["interruptedSignal"], signal.SIGTERM)
        else:
            self.assertEqual(report["inputHashesBefore"], report["inputHashesAfter"])
            self.assertEqual(report["assessment"]["passed"], exit_code == 0)
        self.assertEqual(report["hostKind"], "ordinary-uikit-application")


if __name__ == "__main__":
    unittest.main()
