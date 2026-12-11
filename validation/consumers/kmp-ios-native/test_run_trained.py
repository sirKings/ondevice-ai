import hashlib
import importlib.util
import json
from pathlib import Path
import tempfile
import types
import unittest
from unittest import mock


SPEC = importlib.util.spec_from_file_location("run_trained", Path(__file__).parent / "acceptance/litert/run_trained.py")
runner = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(runner)


class TrainedRunnerTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)
        self.model = self.root / "external-model.litertlm"
        self.model.write_bytes(b"small authored model-pin fixture")
        self.pin = {"role": "model", "sizeBytes": self.model.stat().st_size, "sha256": runner.sha256(self.model)}

    def consumer(self):
        files = {"assets/qwen2.5-1.5b-int8.lock.json": json.dumps({"id": "qwen2.5-1.5b-int8", "assets": [self.pin]}),
                 **{f"input-{index}.txt": "declared input" for index in range(14)}}
        rows = []
        for name, text in files.items():
            path = self.root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text)
            rows.append({"path": name, "sizeBytes": path.stat().st_size, "sha256": runner.sha256(path)})
        plan = self.root / "consumer-inputs.json"
        plan.write_text(json.dumps({"trainedLiteRtAcceptance": True, "files": rows}))
        executable = self.root / "build/ConsumerApp-iosSimulatorArm64"
        executable.parent.mkdir()
        executable.write_text("not an executable; every process is mocked")
        return runner.sha256(plan)

    def test_model_pin_checks_actual_bytes_and_rejects_same_size_substitution(self):
        self.assertEqual(runner.checked_model(self.model, self.pin), {key: self.pin[key] for key in ("sizeBytes", "sha256")})
        self.model.write_bytes(b"x" * self.pin["sizeBytes"])
        with self.assertRaisesRegex(ValueError, "checksum"):
            runner.checked_model(self.model, self.pin)

    def test_marker_order_is_not_a_cross_runtime_stdout_contract(self):
        self.assertTrue(runner.markers_pass("\n".join(reversed(runner.MARKERS))))
        self.assertFalse(runner.markers_pass("\n".join(runner.MARKERS[:-1])))
        self.assertFalse(runner.markers_pass("\n".join((*runner.MARKERS, runner.MARKERS[0]))))

    def test_changed_declared_input_is_rejected_before_any_process(self):
        plan = self.consumer()
        (self.root / "input-0.txt").write_text("tampered")
        with mock.patch.object(runner.subprocess, "run") as process, self.assertRaisesRegex(ValueError, "input changed"):
            runner.checked_inputs(self.root, plan)
        process.assert_not_called()

    def test_success_hashes_before_after_and_cleans_only_its_created_uuid(self):
        self.exercise_process(0)

    def test_failed_app_still_cleans_only_its_created_uuid(self):
        self.exercise_process(1)

    def exercise_process(self, exit_code):
        plan = self.consumer()
        uid = "A706D9AC-BD12-47DB-8ADF-B981777A7BD2"
        calls = []

        def process(arguments, **kwargs):
            calls.append(arguments)
            if arguments[2] == "spawn":
                kwargs["stdout"].write(("\n".join(reversed(runner.MARKERS)) + "\n").encode())
                return types.SimpleNamespace(returncode=exit_code)
            return types.SimpleNamespace(returncode=0)

        with mock.patch.object(runner.subprocess, "check_output", return_value=uid), \
             mock.patch.object(runner.subprocess, "run", side_effect=process), \
             mock.patch.object(runner.shutil, "disk_usage", return_value=types.SimpleNamespace(free=8 * 1024**3)):
            observed = runner.run(self.root, self.model, plan, "com.apple.CoreSimulator.SimRuntime.iOS-18-5", "test-run")
        self.assertEqual(observed, 0 if exit_code == 0 else 1)
        report = json.loads((self.root / "build/acceptance/test-run.json").read_text())
        self.assertEqual(report["modelBefore"], report["modelAfter"])
        self.assertEqual(report["inputHashesBefore"], report["inputHashesAfter"])
        self.assertEqual(report["cleanup"], {"shutdownExit": 0, "deleteExit": 0})
        self.assertEqual(calls[-2:], [["xcrun", "simctl", "shutdown", uid], ["xcrun", "simctl", "delete", uid]])
        self.assertTrue(report["adjacentCachesUnchanged"])


if __name__ == "__main__":
    unittest.main()
