"""Hosted health policy tests use fake command results only, never CoreSimulator."""

import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import unittest
from unittest import mock

import hosted_simulator as health


OWNED = "11111111-2222-3333-4444-555555555555"
OTHER = "AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEEE"
RUNTIME = "com.apple.CoreSimulator.SimRuntime.iOS-27-2"
DEVICE = "com.apple.CoreSimulator.SimDeviceType.iPhone-17"
RUNTIMES = {"runtimes": [{"identifier": RUNTIME, "isAvailable": True, "bundlePath": "PRIVATE-PATH"},
                          {"identifier": "unavailable-runtime", "isAvailable": False}]}
DEVICES = {"devices": {RUNTIME: [{"udid": OTHER, "state": "Shutdown", "name": "PRIVATE-DEVICE-NAME"}]}}
SELECTION = {"runtimeIdentifier": RUNTIME, "deviceTypeIdentifier": DEVICE,
             "sdkVersion": "27.2", "runtimeVersion": "27.2"}


class FakeRunner:
    def __init__(self, responses=None, failures=None, exceptions=None, hook=None):
        self.responses = {"runtime-inventory": json.dumps(RUNTIMES), "device-inventory": json.dumps(DEVICES),
                          "selection": json.dumps(SELECTION), "create": OWNED + "\n", **(responses or {})}
        self.failures = failures or {}
        self.exceptions = exceptions or {}
        self.hook = hook
        self.events = []

    def __call__(self, arguments, seconds):
        if Path(arguments[0]).name.startswith("python") or arguments[0] == sys.executable:
            phase = "selection"
        elif arguments[2] == "list":
            phase = "runtime-inventory" if arguments[3] == "runtimes" else "device-inventory"
        else:
            phase = "shutdown-all" if arguments[2:] == ["shutdown", "all"] else arguments[2]
        self.events.append((phase, list(arguments), seconds))
        if self.hook is not None:
            self.hook(phase)
        if phase in self.exceptions:
            raise self.exceptions[phase]
        return subprocess.CompletedProcess(arguments, self.failures.get(phase, 0),
                                           self.responses.get(phase, "PRIVATE-COMMAND-OUTPUT"))


class HostedSimulatorTests(unittest.TestCase):
    def setUp(self):
        environment = mock.patch.dict(os.environ, health.HOST_ENVIRONMENT)
        platform = mock.patch.object(health.sys, "platform", "darwin")
        environment.start()
        platform.start()
        self.addCleanup(environment.stop)
        self.addCleanup(platform.stop)

    def run_mode(self, mode="probe", **fault):
        runner = FakeRunner(**fault)
        return health.run(mode, runner), runner.events

    def assert_owned_cleanup(self, events):
        cleanup = [(phase, arguments, seconds) for phase, arguments, seconds in events if phase in {"shutdown", "delete"}]
        self.assertEqual(cleanup, [("shutdown", ["xcrun", "simctl", "shutdown", OWNED], 90),
                                   ("delete", ["xcrun", "simctl", "delete", OWNED], 30)])

    def test_host_guard_blocks_every_command_for_local_self_hosted_wrong_os_and_missing_flags(self):
        for key, value in [("GITHUB_ACTIONS", "false"), ("RUNNER_ENVIRONMENT", "self-hosted"),
                           ("RUNNER_OS", "Linux"), ("RUNNER_ENVIRONMENT", None)]:
            for mode in ("isolate", "probe"):
                with self.subTest(key=key, value=value, mode=mode), mock.patch.dict(os.environ):
                    if value is None:
                        os.environ.pop(key, None)
                    else:
                        os.environ[key] = value
                    report, events = self.run_mode(mode)
                    self.assertEqual("github-hosted-macos-required", report["phase"])
                    self.assertFalse(report["hostedRunnerVerified"])
                    self.assertEqual([], events)
        with mock.patch.object(health.sys, "platform", "linux"):
            report, events = self.run_mode()
            self.assertEqual("github-hosted-macos-required", report["phase"])
            self.assertEqual([], events)

    def test_isolation_shutdown_precedes_bounded_inventory_and_prints_only_counts(self):
        report, events = self.run_mode("isolate")
        self.assertEqual("passed", report["status"])
        self.assertEqual(events, [("shutdown-all", ["xcrun", "simctl", "shutdown", "all"], 60),
                                  ("runtime-inventory", ["xcrun", "simctl", "list", "runtimes", "--json"], 15),
                                  ("device-inventory", ["xcrun", "simctl", "list", "devices", "--json"], 15)])
        self.assertEqual(report["inventory"], {"runtimeCount": 2, "availableRuntimeCount": 1, "deviceCount": 1,
                                               "deviceStateCounts": {"Shutdown": 1, "Booted": 0, "Booting": 0, "Shutting Down": 0}})
        self.assertFalse(report["ownedDeviceCreated"])
        self.assertFalse(report["ownedDeviceBootReady"])
        self.assertEqual([], report["cleanup"])
        for private in (OWNED, OTHER, RUNTIME, "PRIVATE-"):
            self.assertNotIn(private, json.dumps(report))

    def test_global_shutdown_failure_stops_before_inventory_or_probe(self):
        report, events = self.run_mode(failures={"shutdown-all": 124})
        self.assertEqual(("shutdown-all", 124), (report["phase"], report["exitCode"]))
        self.assertEqual(["shutdown-all"], [event[0] for event in events])

    def test_unresponsive_inventory_stops_before_selection(self):
        for phase in ("runtime-inventory", "device-inventory"):
            with self.subTest(phase=phase):
                report, events = self.run_mode(failures={phase: 124})
                self.assertEqual((phase, 124), (report["phase"], report["exitCode"]))
                self.assertNotIn("selection", [event[0] for event in events])
                self.assertEqual([], report["cleanup"])

    def test_malformed_inventory_fails_without_exposing_data_or_creating_devices(self):
        invalid = [("runtime-inventory", "PRIVATE-INVALID-JSON"), ("runtime-inventory", json.dumps([])),
                   ("runtime-inventory", json.dumps({"runtimes": [None]})),
                   ("runtime-inventory", json.dumps({"runtimes": [{"identifier": RUNTIME, "isAvailable": "yes"}]})),
                   ("device-inventory", json.dumps({"devices": []})),
                   ("device-inventory", json.dumps({"devices": {RUNTIME: {}}})),
                   ("device-inventory", json.dumps({"devices": {RUNTIME: [{"state": []}]}})),
                   ("device-inventory", json.dumps({"devices": {RUNTIME: [{"state": "Shutdown", "udid": "all"}]}})),
                   ("device-inventory", json.dumps({"devices": {RUNTIME: [{"state": "PRIVATE-STATE", "udid": OTHER}]}}))]
        for phase, raw in invalid:
            with self.subTest(phase=phase, raw=raw):
                report, events = self.run_mode(responses={phase: raw})
                self.assertEqual("failed", report["status"])
                self.assertEqual("invalid-" + phase, report["phase"])
                self.assertNotIn("PRIVATE-", json.dumps(report))
                self.assertNotIn("create", [event[0] for event in events])

    def test_isolation_rejects_remaining_booted_booting_or_shutting_down_devices(self):
        for state in ("Booted", "Booting", "Shutting Down"):
            with self.subTest(state=state):
                devices = {"devices": {RUNTIME: [{"udid": OTHER, "state": state}]}}
                report, events = self.run_mode(responses={"device-inventory": json.dumps(devices)})
                self.assertEqual("isolation-left-running-devices", report["phase"])
                self.assertEqual(1, report["inventory"]["deviceStateCounts"][state])
                self.assertNotIn("selection", [event[0] for event in events])

    def test_isolation_rejects_an_inventory_without_available_runtimes(self):
        for runtimes in ([], [{"identifier": RUNTIME, "isAvailable": False}]):
            with self.subTest(runtimes=runtimes):
                report, events = self.run_mode("isolate", responses={"runtime-inventory": json.dumps({"runtimes": runtimes})})
                self.assertEqual("no-available-runtimes", report["phase"])
                self.assertEqual(0, report["inventory"]["availableRuntimeCount"])
                self.assertEqual("device-inventory", events[-1][0])

    def test_probe_has_bounded_lifecycle_and_cleans_only_owned_uuid(self):
        report, events = self.run_mode()
        self.assertEqual(("passed", "complete", 0), (report["status"], report["phase"], report["exitCode"]))
        self.assertTrue(report["ownedDeviceCreated"])
        self.assertTrue(report["ownedDeviceBootReady"])
        self.assertEqual([(phase, seconds) for phase, _, seconds in events],
                         [("shutdown-all", 60), ("runtime-inventory", 15), ("device-inventory", 15),
                          ("selection", 60), ("create", 60), ("boot", 60), ("bootstatus", 180),
                          ("shutdown", 90), ("delete", 30)])
        self.assertEqual(events[3][1], [sys.executable, str(health.SCRIPTS / "select_simulator.py")])
        self.assertEqual(events[4][1], ["xcrun", "simctl", "create", "OnDeviceAI Hosted Simulator Probe", DEVICE, RUNTIME])
        self.assertEqual(events[6][1], ["xcrun", "simctl", "bootstatus", OWNED, "-b"])
        self.assert_owned_cleanup(events)
        self.assertEqual(["shutdown", "delete"], [entry["phase"] for entry in report["cleanup"]])
        self.assertNotIn("PRIVATE-", json.dumps(report))

    def test_readiness_failure_keeps_original_error_and_still_attempts_both_owned_cleanups(self):
        report, events = self.run_mode(failures={"bootstatus": 124, "shutdown": 11, "delete": 12})
        self.assertEqual(("bootstatus", 124), (report["phase"], report["exitCode"]))
        self.assertFalse(report["ownedDeviceBootReady"])
        self.assert_owned_cleanup(events)
        self.assertEqual([11, 12], [entry["exitCode"] for entry in report["cleanup"]])
        self.assertEqual(1, sum(phase == "shutdown-all" for phase, _, _ in events))

    def test_boot_failure_does_not_retry_or_run_readiness(self):
        report, events = self.run_mode(failures={"boot": 17})
        self.assertEqual(("boot", 17), (report["phase"], report["exitCode"]))
        self.assertNotIn("bootstatus", [event[0] for event in events])
        self.assertEqual(1, sum(phase == "boot" for phase, _, _ in events))
        self.assert_owned_cleanup(events)

    def test_failed_or_invalid_create_output_is_never_used_as_cleanup_target(self):
        for value in ("all", "urn:uuid:" + OWNED, OWNED.replace("-", ""), OWNED + "\n" + OTHER):
            with self.subTest(value=value):
                report, events = self.run_mode(responses={"create": value})
                self.assertEqual("invalid-created-uuid", report["phase"])
                self.assertEqual("create", events[-1][0])
                self.assertEqual([], report["cleanup"])
        report, events = self.run_mode(failures={"create": 124})
        self.assertEqual(("create", 124), (report["phase"], report["exitCode"]))
        self.assertEqual("create", events[-1][0])

    def test_invalid_selection_never_creates_a_device(self):
        for selected in ({}, {**SELECTION, "runtimeIdentifier": "all"}, {**SELECTION, "deviceTypeIdentifier": "all"},
                         {**SELECTION, "runtimeIdentifier": RUNTIME + "\n"}, {**SELECTION, "runtimeIdentifier": []},
                         {**SELECTION, "deviceTypeIdentifier": DEVICE + "\n"}, {**SELECTION, "deviceTypeIdentifier": None}):
            with self.subTest(selected=selected):
                report, events = self.run_mode(responses={"selection": json.dumps(selected)})
                self.assertEqual("invalid-selection", report["phase"])
                self.assertEqual("selection", events[-1][0])

    def test_probe_reuses_a_well_formed_fallback_selected_by_the_existing_selector(self):
        selected = {**SELECTION, "runtimeIdentifier": "com.apple.CoreSimulator.SimRuntime.iOS-27-1",
                    "deviceTypeIdentifier": "com.apple.CoreSimulator.SimDeviceType.iPhone-17-Pro"}
        report, events = self.run_mode(responses={"selection": json.dumps(selected)})
        self.assertEqual("passed", report["status"])
        create = next(arguments for phase, arguments, _ in events if phase == "create")
        self.assertEqual(create[-2:], [selected["deviceTypeIdentifier"], selected["runtimeIdentifier"]])
        self.assert_owned_cleanup(events)

    def test_cleanup_failure_turns_an_otherwise_healthy_probe_into_failure(self):
        for phase in ("shutdown", "delete"):
            with self.subTest(phase=phase):
                report, events = self.run_mode(failures={phase: 23})
                self.assertEqual(("failed", phase, 23), (report["status"], report["phase"], report["exitCode"]))
                self.assertTrue(report["ownedDeviceBootReady"])
                self.assert_owned_cleanup(events)

    def test_command_exceptions_are_sanitized_and_cleanup_is_retained(self):
        for failure in (OSError("PRIVATE-FAILURE"), UnicodeError("PRIVATE-INVALID-ENCODING")):
            with self.subTest(failure=type(failure).__name__):
                report, events = self.run_mode(exceptions={"bootstatus": failure})
                self.assertEqual(("bootstatus", 2), (report["phase"], report["exitCode"]))
                self.assertNotIn("PRIVATE-", json.dumps(report))
                self.assert_owned_cleanup(events)

    def test_host_guard_is_rechecked_before_every_command(self):
        def revoke(phase):
            if phase == "shutdown-all":
                os.environ["RUNNER_ENVIRONMENT"] = "self-hosted"
        report, events = self.run_mode(hook=revoke)
        self.assertEqual("github-hosted-macos-required", report["phase"])
        self.assertEqual(["shutdown-all"], [event[0] for event in events])

    def test_production_adapter_uses_existing_timeout_wrapper_without_forwarding_raw_logs(self):
        def capture(arguments, **options):
            options["stdout"].write(b"fixture\r\n")
            return subprocess.CompletedProcess(arguments, 0)
        with mock.patch.object(health.subprocess, "run", side_effect=capture) as run:
            completed = health.command(["xcrun", "simctl", "bootstatus", OWNED, "-b"], 180)
        self.assertEqual((0, "fixture\r\n"), (completed.returncode, completed.stdout))
        self.assertEqual(run.call_args.args[0], [sys.executable, str(health.SCRIPTS / "run_with_timeout.py"),
                                               "--timeout-seconds", "180", "--", "xcrun", "simctl", "bootstatus", OWNED, "-b"])
        self.assertTrue(run.call_args.kwargs["stdout"].closed)
        self.assertEqual({key: value for key, value in run.call_args.kwargs.items() if key != "stdout"},
                         {"stderr": subprocess.DEVNULL, "check": False})

    def test_production_capture_rejects_oversize_or_invalid_encoding_without_raw_errors(self):
        for data, phase in ((b"oversized", "command-output-too-large"), (b"\xff", "runtime-inventory")):
            def capture(arguments, **options):
                options["stdout"].write(data)
                return subprocess.CompletedProcess(arguments, 0)
            with self.subTest(phase=phase), mock.patch.object(health, "MAX_JSON_BYTES", 8), \
                    mock.patch.object(health.subprocess, "run", side_effect=capture):
                with self.assertRaises(health.HealthError) as failure:
                    health.invoke(health.command, ["xcrun", "simctl", "list", "runtimes", "--json"], 15, "runtime-inventory")
                self.assertEqual(phase, failure.exception.phase)

    def test_production_capture_preserves_failed_command_code_without_reading_its_output(self):
        def capture(arguments, **options):
            options["stdout"].write(b"\xff" * 20)
            return subprocess.CompletedProcess(arguments, 124)
        with mock.patch.object(health, "MAX_JSON_BYTES", 8), \
                mock.patch.object(health.subprocess, "run", side_effect=capture):
            with self.assertRaises(health.HealthError) as failure:
                health.invoke(health.command, ["xcrun", "simctl", "bootstatus", OWNED, "-b"], 180, "bootstatus")
        self.assertEqual(("bootstatus", 124), (failure.exception.phase, failure.exception.exit_code))

    def test_production_adapter_has_no_side_effect_on_a_non_hosted_machine(self):
        with mock.patch.dict(os.environ, {"GITHUB_ACTIONS": "false"}), \
                mock.patch.object(health.subprocess, "run") as run:
            with self.assertRaises(health.HealthError):
                health.command(["xcrun", "simctl", "shutdown", "all"], 60)
        run.assert_not_called()

    def test_cli_reports_sanitized_json_and_runs_no_tests_models_or_builds(self):
        output = io.StringIO()
        runner = FakeRunner()
        with mock.patch.object(health, "command", side_effect=runner), contextlib.redirect_stdout(output):
            self.assertEqual(0, health.main(["probe"]))
        report = json.loads(output.getvalue())
        self.assertEqual("passed", report["status"])
        self.assertNotIn("PRIVATE-", output.getvalue())
        for _, arguments, _ in runner.events:
            self.assertNotIn("xcodebuild", arguments)
            self.assertNotIn("test", arguments)
            self.assertNotIn("gradlew", arguments)
        self.assertEqual(1, len(output.getvalue().splitlines()))


if __name__ == "__main__":
    unittest.main()
