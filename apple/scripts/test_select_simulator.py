import contextlib
import io
import json
import subprocess
import unittest
from unittest.mock import patch

import select_simulator as selector


PHONE = "com.apple.CoreSimulator.SimDeviceType.iPhone-17"


def runtime(version, **metadata):
    return {"identifier": "com.apple.CoreSimulator.SimRuntime.iOS-" + version.replace(".", "-"),
            "version": version, "isAvailable": True, **metadata}


def device(**metadata):
    return {"name": "iPhone 17", "identifier": PHONE, **metadata}


def choose(sdk, runtimes, devices=None):
    return selector.select(sdk, {"runtimes": runtimes},
                           {"devicetypes": [device()] if devices is None else devices})


def packed(major, minor=0, patch_version=0):
    return (major << 16) | (minor << 8) | patch_version


class SimulatorSelectionTests(unittest.TestCase):
    def test_sdk_27_1_rejects_newer_installed_27_2(self):
        result = choose("27.1", [runtime("27.0"), runtime("27.2"), runtime("27.1")])
        self.assertEqual(result["runtimeVersion"], "27.1")
        self.assertEqual(result["deviceTypeIdentifier"], PHONE)

    def test_runtime_patch_is_allowed_within_sdk_major_minor(self):
        result = choose("27.1", [runtime("27.1.1"), runtime("27.1.3"), runtime("27.2")])
        self.assertEqual(result["runtimeVersion"], "27.1.3")

    def test_older_available_27_runtime_can_match_sdk(self):
        result = choose("27.1", [runtime("27.0"), runtime("27.1", isAvailable=False)])
        self.assertEqual(result["runtimeVersion"], "27.0")

    def test_no_available_pair_fails_instead_of_lowering_below_27(self):
        for runtimes in [[runtime("26.6")], [runtime("27.1", isAvailable=False)], []]:
            with self.subTest(runtimes=runtimes), self.assertRaises(selector.SelectionError):
                choose("27.1", runtimes)

    def test_only_newer_runtime_fails(self):
        with self.assertRaises(selector.SelectionError):
            choose("27.1", [runtime("27.2")])

    def test_active_sdk_below_27_fails_even_if_27_is_installed(self):
        with self.assertRaises(selector.SelectionError):
            choose("26.6", [runtime("27.0")])

    def test_explicit_runtime_device_support_filters_the_pair(self):
        result = choose("27.1", [runtime("27.0", supportedDeviceTypes=[{"identifier": PHONE}]),
                                 runtime("27.1", supportedDeviceTypes=["different-device"])])
        self.assertEqual(result["runtimeVersion"], "27.0")

    def test_explicit_empty_support_list_does_not_mean_unknown(self):
        with self.assertRaises(selector.SelectionError):
            choose("27.1", [runtime("27.1", supportedDeviceTypes=[])])

    def test_device_numeric_minimum_excludes_older_runtime(self):
        with self.assertRaises(selector.SelectionError):
            choose("27.1", [runtime("27.1")], [device(minRuntimeVersion=packed(27, 2))])

    def test_device_numeric_maximum_is_respected(self):
        result = choose("27.1", [runtime("27.0"), runtime("27.1")],
                        [device(minRuntimeVersion=packed(27), maxRuntimeVersion=packed(27))])
        self.assertEqual(result["runtimeVersion"], "27.0")

    def test_device_string_patch_bounds_are_respected(self):
        result = choose("27.1", [runtime("27.1.1"), runtime("27.1.3")],
                        [device(minRuntimeVersionString="27.1.0", maxRuntimeVersionString="27.1.2")])
        self.assertEqual(result["runtimeVersion"], "27.1.1")

    def test_compatible_device_metadata_wins_over_first_matching_name(self):
        result = choose("27.1", [runtime("27.1")],
                        [device(minRuntimeVersion=packed(27, 2)), device(minRuntimeVersion=packed(27))])
        self.assertEqual(result["runtimeVersion"], "27.1")

    def test_no_other_phone_or_platform_is_substituted(self):
        with self.assertRaises(selector.SelectionError):
            choose("27.1", [runtime("27.1")], [device(name="iPhone 18 Pro")])
        with self.assertRaises(selector.SelectionError):
            choose("27.1", [{**runtime("27.1"),
                             "identifier": "com.apple.CoreSimulator.SimRuntime.tvOS-27-1"}])

    def test_missing_optional_bounds_and_support_metadata_are_supported(self):
        result = choose("27.0", [runtime("27.0")])
        self.assertEqual(result["sdkVersion"], "27.0")
        self.assertEqual(result["runtimeIdentifier"], "com.apple.CoreSimulator.SimRuntime.iOS-27-0")

    def test_malformed_compatibility_metadata_fails_closed(self):
        for candidate, phone in [(runtime("27.1", supportedDeviceTypes="all"), device()),
                                  (runtime("27.1"), device(maxRuntimeVersion=True)),
                                  (runtime("27.1"), device(minRuntimeVersionString="unknown"))]:
            with self.subTest(candidate=candidate, phone=phone), self.assertRaises(selector.SelectionError):
                choose("27.1", [candidate], [phone])

    def test_cli_only_queries_inventory_and_prints_the_selected_pair(self):
        responses = ["27.1\n", json.dumps({"runtimes": [runtime("27.0"), runtime("27.1"), runtime("27.2")]}),
                     json.dumps({"devicetypes": [device()]})]
        output = io.StringIO()
        with patch.object(selector, "_query", side_effect=responses) as query, contextlib.redirect_stdout(output):
            self.assertEqual(selector.main(), 0)
        self.assertEqual(query.call_args_list[0].args[0], ["--sdk", "iphonesimulator", "--show-sdk-version"])
        self.assertEqual(query.call_args_list[1].args[0], ["simctl", "list", "runtimes", "--json"])
        self.assertEqual(query.call_args_list[2].args[0], ["simctl", "list", "devicetypes", "--json"])
        self.assertEqual(json.loads(output.getvalue())["runtimeVersion"], "27.1")

    def test_inventory_query_failure_is_not_replaced_with_a_guess(self):
        output, errors = io.StringIO(), io.StringIO()
        with patch.object(selector, "_query", side_effect=subprocess.CalledProcessError(147, ["xcrun"])), \
                contextlib.redirect_stdout(output), contextlib.redirect_stderr(errors):
            self.assertEqual(selector.main(), 147)
        self.assertEqual(output.getvalue(), "")
        self.assertIn("exit 147", errors.getvalue())


if __name__ == "__main__":
    unittest.main()
