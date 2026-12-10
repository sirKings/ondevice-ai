"""Execute the shell callers against isolated commands, without Apple tooling.

Timeouts use the real timeout engine with scaled deadlines so held lifecycle
commands exercise termination and exit-status preservation without long sleeps.
"""

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest


ROOT = Path(__file__).resolve().parents[2]
OWNED = "11111111-2222-3333-4444-555555555555"
OTHER = "AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE"
RUNTIME = "com.apple.CoreSimulator.SimRuntime.iOS-27-0"

BRIDGE = r'''
import importlib.util
import json
import os
from pathlib import Path
import sys

args = sys.argv[1:]
if args and args[0].endswith("/run_with_timeout.py"):
    command = args[args.index("--") + 1:]
    phase = command[2] if command[0] == "xcrun" else "xcodebuild"
    if phase == "list": phase += "-" + command[3]
    with open(os.environ["EVENTS"], "a") as output:
        output.write(json.dumps({"kind": "budget", "phase": phase,
                                 "seconds": int(args[args.index("--timeout-seconds") + 1])}) + "\n")
    spec = importlib.util.spec_from_file_location("deadline", args[0])
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    sys.exit(module.run(command, timeout_seconds=0.8, termination_grace=0.01))
os.execv(sys.executable, [sys.executable, *args])
'''

COMMAND = r'''
import json
import os
from pathlib import Path
import sys
import time

args = sys.argv[1:]
phase = "xcodebuild" if Path(sys.argv[0]).name == "xcodebuild" else args[1]
if phase == "list": phase += "-" + args[2]
with open(os.environ["EVENTS"], "a") as output:
    output.write(json.dumps({"kind": "command", "phase": phase, "args": args}) + "\n")
if phase == "create":
    print(os.environ.get("CREATE_OUTPUT", os.environ["OWNED"]), flush=True)
if phase in os.environ.get("HANG_ACTIONS", "").split(","):
    time.sleep(60)
failure = json.loads(os.environ.get("FAIL_ACTIONS", "{}" )).get(phase, 0)
if failure: sys.exit(failure)
if phase == "list-runtimes":
    print(json.dumps({"runtimes": [{"identifier": os.environ["RUNTIME"],
                                  "isAvailable": True, "bundlePath": "PRIVATE-FIXTURE-PATH"}]}))
if phase == "list-devices":
    print(json.dumps({"devices": {os.environ["RUNTIME"]: [
        {"udid": os.environ["OWNED"], "state": "Booting", "name": "PRIVATE-OWNED-NAME"},
        {"udid": os.environ["OTHER"], "state": "Booted", "name": "PRIVATE-OTHER-NAME"}]}}))
'''


class SimulatorLifecycleTests(unittest.TestCase):
    def run_caller(self, caller, *, hang=(), failures=None, create_output=OWNED, locked_resolution=False):
        with tempfile.TemporaryDirectory(prefix="simulator-lifecycle-test-") as temporary:
            root = Path(temporary)
            scripts = root / "apple/scripts"
            scripts.mkdir(parents=True)
            sample_scripts = root / "samples/scripts"
            sample_scripts.mkdir(parents=True)
            for relative in ["apple/scripts/test.sh", "apple/scripts/run_with_timeout.py",
                             "samples/scripts/test-apple-samples.sh"]:
                shutil.copyfile(ROOT / relative, root / relative)
            (root / "apple/Package.swift").write_text("// Shell fixture, never compiled.\n")
            (root / "apple/Frameworks/OnDeviceAI.xcframework").mkdir(parents=True)
            (root / "samples/cmp/shared/build/bin/iosSimulatorArm64/debugFramework/CmpSample.framework").mkdir(parents=True)
            selection = {"sdkVersion": "27.1", "runtimeVersion": "27.0", "runtimeIdentifier": RUNTIME,
                         "deviceTypeIdentifier": "com.apple.CoreSimulator.SimDeviceType.iPhone-17"}
            (scripts / "select_simulator.py").write_text("print(" + repr(json.dumps(selection)) + ")\n")
            binary = root / "bin"
            binary.mkdir()
            for name, source in [("python3", BRIDGE), ("xcrun", COMMAND), ("xcodebuild", COMMAND)]:
                path = binary / name
                path.write_text("#!" + sys.executable + "\n" + textwrap.dedent(source))
                path.chmod(0o755)
            events = root / "events.jsonl"
            environment = dict(os.environ, PATH=str(binary) + os.pathsep + os.environ["PATH"],
                               EVENTS=str(events), OWNED=OWNED, OTHER=OTHER, RUNTIME=RUNTIME,
                               HANG_ACTIONS=",".join(hang), FAIL_ACTIONS=json.dumps(failures or {}),
                               CREATE_OUTPUT=create_output, TMPDIR=str(root))
            command = ["/bin/sh", str(root / caller)]
            if locked_resolution:
                command += [str(root / "apple"), "HostedConsumer-Package", "--locked-resolution"]
            result = subprocess.run(command, env=environment,
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=15)
            records = [json.loads(line) for line in events.read_text().splitlines()] if events.exists() else []
            return result, records

    def callers(self):
        return ["apple/scripts/test.sh", "samples/scripts/test-apple-samples.sh"]

    def assert_owned_cleanup(self, records):
        cleanup = [row for row in records if row["kind"] == "command" and row["phase"] in {"shutdown", "delete"}]
        self.assertEqual([row["phase"] for row in cleanup], ["shutdown", "delete"])
        self.assertTrue(all(row["args"] == ["simctl", row["phase"], OWNED] for row in cleanup))

    def test_success_keeps_expected_bounds_and_cleans_only_its_created_device(self):
        for caller in self.callers():
            with self.subTest(caller=caller):
                result, records = self.run_caller(caller)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assert_owned_cleanup(records)
                budgets = {row["phase"]: row["seconds"] for row in records if row["kind"] == "budget"}
                test_budget = 900 if caller == "apple/scripts/test.sh" else 1200
                self.assertEqual(budgets, {"create": 60, "boot": 60, "bootstatus": 180,
                                           "xcodebuild": test_budget, "shutdown": 30, "delete": 30})

    def test_hosted_consumer_uses_locked_resolution_without_changing_simulator_ownership(self):
        result, records = self.run_caller("apple/scripts/test.sh", locked_resolution=True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assert_owned_cleanup(records)
        invocation = next(row["args"] for row in records if row["kind"] == "command" and row["phase"] == "xcodebuild")
        for flag in ("-disableAutomaticPackageResolution", "-onlyUsePackageVersionsFromResolvedFile", "-skipPackageUpdates"):
            self.assertIn(flag, invocation)

    def test_readiness_timeout_and_held_cleanup_preserve_timeout_and_sanitize_diagnostics(self):
        for caller in self.callers():
            with self.subTest(caller=caller):
                result, records = self.run_caller(caller, hang=("bootstatus", "shutdown", "delete"))
                self.assertEqual(result.returncode, 124, result.stderr)
                self.assert_owned_cleanup(records)
                self.assertNotIn("xcodebuild", [row["phase"] for row in records])
                self.assertIn('"ownedDeviceState": "Booting"', result.stdout)
                self.assertIn('"otherBootedDeviceCount": 1', result.stdout)
                self.assertNotIn(OTHER, result.stdout + result.stderr)
                self.assertNotIn("PRIVATE-", result.stdout + result.stderr)
                self.assertIn("shutdown failed (exit 124)", result.stderr)
                self.assertIn("deletion failed (exit 124)", result.stderr)
                self.assertEqual({row["seconds"] for row in records if row["kind"] == "budget"
                                  and row["phase"].startswith("list-")}, {15})

    def test_boot_command_timeout_never_reaches_readiness_or_tests(self):
        for caller in self.callers():
            with self.subTest(caller=caller):
                result, records = self.run_caller(caller, hang=("boot",))
                self.assertEqual(result.returncode, 124, result.stderr)
                self.assert_owned_cleanup(records)
                self.assertNotIn("bootstatus", [row["phase"] for row in records])
                self.assertNotIn("xcodebuild", [row["phase"] for row in records])

    def test_failed_create_output_does_not_claim_or_delete_an_unconfirmed_device(self):
        for caller in self.callers():
            for fault in [dict(hang=("create",)), dict(failures={"create": 17})]:
                with self.subTest(caller=caller, fault=fault):
                    result, records = self.run_caller(caller, **fault)
                    self.assertEqual(result.returncode, 124 if "hang" in fault else 17, result.stderr)
                    self.assertEqual([row["phase"] for row in records if row["kind"] == "command"], ["create"])

    def test_invalid_create_identifier_is_never_used_as_a_cleanup_target(self):
        for caller in self.callers():
            with self.subTest(caller=caller):
                result, records = self.run_caller(caller, create_output="all")
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual([row["phase"] for row in records if row["kind"] == "command"], ["create"])

    def test_test_failure_wins_over_cleanup_failure(self):
        for caller in self.callers():
            with self.subTest(caller=caller):
                result, records = self.run_caller(caller, failures={"xcodebuild": 23, "shutdown": 11, "delete": 12})
                self.assertEqual(result.returncode, 23, result.stderr)
                self.assert_owned_cleanup(records)
                self.assertIn("shutdown failed (exit 11)", result.stderr)
                self.assertIn("deletion failed (exit 12)", result.stderr)

    def test_held_diagnostics_do_not_replace_the_readiness_error(self):
        for caller in self.callers():
            with self.subTest(caller=caller):
                result, records = self.run_caller(caller, failures={"bootstatus": 147},
                                                  hang=("list-runtimes", "list-devices"))
                self.assertEqual(result.returncode, 147, result.stderr)
                self.assert_owned_cleanup(records)
                self.assertIn("Runtime diagnostic unavailable", result.stderr)
                self.assertIn("Device diagnostic unavailable", result.stderr)
                self.assertNotIn("xcodebuild", [row["phase"] for row in records])


if __name__ == "__main__":
    unittest.main()
