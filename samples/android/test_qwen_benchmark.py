"""Offline benchmark safety/receipt checks; tiny files and mocked processes only."""

import copy
import hashlib
import json
import re
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock
import zipfile

import qwen_benchmark as runner


def passing_phase(lock):
    metrics = copy.deepcopy(runner.FIXED)
    metrics.update(runner._provenance(lock))
    metrics.update({"measuredDurationMillis": 300100, "measuredRequestCount": 300,
                    "requests": [[500, 1000, 40] for _ in range(300)],
                    "samples": [[index * 1000, 1, 1800000, 500000000, 310, 2, 100000, None] for index in range(301)],
                    "firstVisibleP95Millis": 500, "completionP95Millis": 1000,
                    "rssHighWaterBytes": 2 * 1024**3, "maximumThermalStatus": 1,
                    "nativeStreamCalls": 301, "durationMillis": 320000,
                    "assetPermissionProbeCount": 1,
                    "memoryPreflight": {"availableBytes": 5 * 1024**3, "totalBytes": 12 * 1024**3,
                                        "minimumAvailableBytes": 3 * 1024**3, "lowMemory": False}})
    return {"schemaVersion": 1, "status": "passed", "metrics": metrics}


def instrumentation(phase, passed=True, count=1):
    return ("INSTRUMENTATION_STATUS: qwenBenchmarkJson=" + json.dumps(phase, separators=(",", ":")) +
            "\nINSTRUMENTATION_STATUS_CODE: 2\n" +
            (f"INSTRUMENTATION_STATUS: numtests={count}\nINSTRUMENTATION_STATUS_CODE: 0\n" * count) +
            (f"OK ({count} {'test' if count == 1 else 'tests'})\n" if passed else "FAILURES!!!\n") +
            "INSTRUMENTATION_CODE: -1\n")


class FakeCommands:
    def __init__(self, case):
        self.case = case
        self.calls = []
        self.installed = set()
        self.preexisting = {runner.base.DEMO, runner.base.DEMO + ".qwen"}
        self.checks = {}
        self.appear_on_check = None
        self.race_on_install = None
        self.lost_reply = None
        self.lost_reply_committed = True
        self.unconfirmed_hash = False
        self.locked = False
        self.awake = True
        self.lock_after_install = False
        self.lock_after_transfer = False
        self.prelaunched = False
        self.staged = {}
        self.published = {}
        self.descriptors = []
        self.truncate_transfer = False
        self.bad_checksum = False
        self.transfer_exception = None
        self.debuggable = {runner.HOST: False, runner.TEST: True}
        self.certificates = {runner.HOST: "a" * 64, runner.TEST: "a" * 64}
        self.certificate_name = "CN=Android Debug, O=Android, C=US"
        self.signature_failure = False
        self.signer_format = "legacy"
        self.internet = set()
        self.abi = "arm64-v8a"
        self.authority = runner.AUTHORITY
        self.provider_exported = True
        self.grant_uri_permissions = False
        self.provider_class = runner.PROVIDER
        self.provider_process = ":benchmark_assets"
        self.read_permission = runner.READ_PERMISSION
        self.write_permission = runner.READ_PERMISSION
        self.permission_protection = "(type 0x11)0x2"
        self.target_read_permission = True
        self.phase = passing_phase(case.lock)
        self.output = None
        self.junit_pass = True
        self.junit_count = 1
        self.instrumentation_code = 0
        self.uninstall_failure = None
        self.diagnostic = ""

    def result(self, command, output="", code=0, stderr=""):
        return subprocess.CompletedProcess(command, code, output, stderr)

    def __call__(self, command, **options):
        self.calls.append((command, options))
        case = self.case
        case.assertFalse(options.get("shell", False))
        case.assertNotIn("input", options)
        case.assertTrue(0 < options["timeout"] <= 1200)
        if command[0] == "apksigner":
            package = case.apk_package(command[-1])
            prefix = "Signer #1" if self.signer_format == "legacy" else "V2 Signer:"
            return self.result(command, "Verifies\nVerified using v2 scheme (APK Signature Scheme v2): true\nNumber of signers: 1\n"
                               f"{prefix} certificate DN: {self.certificate_name}\n"
                               f"{prefix} certificate SHA-256 digest: {self.certificates[package]}\n",
                               1 if self.signature_failure else 0, "private signature diagnostic")
        if command[0] == "aapt":
            package = case.apk_package(command[3])
            if command[2] == "badging":
                output = f"package: name='{package}'\n"
                if package == runner.HOST:
                    output += f"native-code: '{self.abi}'\n"
                if self.debuggable[package]:
                    output += "application-debuggable\n"
            elif command[2] == "permissions":
                output = "uses-permission: name='android.permission.INTERNET'\n" if package in self.internet else ""
            elif command[2] == "xmltree" and command[-1] == "AndroidManifest.xml":
                output = ("E: manifest\n  E: instrumentation\n"
                          f'    A: android:name="{runner.RUNNER}"\n    A: android:targetPackage="{runner.HOST}"\n')
                if package == runner.HOST:
                    if self.target_read_permission:
                        output += f'  E: uses-permission\n    A: android:name="{runner.READ_PERMISSION}"\n'
                else:
                    output += (f'  E: permission\n    A: android:name="{runner.READ_PERMISSION}"\n'
                               f'    A: android:protectionLevel={self.permission_protection}\n'
                               f'  E: application\n    E: provider\n      A: android:name="{self.provider_class}"\n'
                               f'      A: android:authorities="{self.authority}"\n'
                               f'      A: android:process="{self.provider_process}"\n'
                               f'      A: android:readPermission="{self.read_permission}"\n'
                               f'      A: android:writePermission="{self.write_permission}"\n'
                               f'      A: android:exported=(type 0x12){"0xffffffff" if self.provider_exported else "0x0"}\n'
                               f'      A: android:grantUriPermissions=(type 0x12){"0xffffffff" if self.grant_uri_permissions else "0x0"}\n')
            else:
                case.fail("Unexpected metadata command")
            return self.result(command, output)
        case.assertEqual(["adb", "-s", "USB-AUTHORIZED"], command[:3])
        args = command[3:]
        if "run-as" in args:
            case.assertEqual(runner.TEST, args[args.index("run-as") + 1], "The target is nondebuggable; all run-as must use TEST.")
        if args == ["get-state"]:
            return self.result(command, "device\n")
        if args == ["shell", "getprop", "ro.product.cpu.abilist"]:
            return self.result(command, "arm64-v8a\n")
        if args == ["shell", "dumpsys", "window", "policy"]:
            return self.result(command, "showing=" + str(self.locked).lower() + "\n")
        if args == ["shell", "dumpsys", "power"]:
            return self.result(command, "mWakefulness=" + ("Awake" if self.awake else "Asleep") +
                               "\nmInteractive=" + str(self.awake).lower() + "\n")
        if args[:3] == ["shell", "pm", "path"]:
            package = args[-1]
            self.checks[package] = self.checks.get(package, 0) + 1
            if self.appear_on_check == (package, self.checks[package]):
                self.preexisting.add(package)
            return self.result(command, f"package:/data/app/owned-{package}/base.apk\n" if package in self.installed | self.preexisting else "")
        if args[:2] == ["shell", "sha256sum"]:
            package = next(package for package in case.apks if args[-1] == "/data/app/owned-" + package + "/base.apk")
            value = "0" * 64 if self.unconfirmed_hash else runner.base._digest(case.apks[package])
            return self.result(command, value + "  " + args[-1] + "\n")
        if args[:2] == ["install", "-t"]:
            package = case.apk_package(args[-1])
            if self.race_on_install == package:
                self.preexisting.add(package)
                return self.result(command, "Failure [INSTALL_FAILED_ALREADY_EXISTS]\n")
            self.installed.add(package)
            if package == runner.TEST and self.lock_after_install:
                self.locked = True
            if self.lost_reply == package:
                if not self.lost_reply_committed:
                    self.installed.discard(package)
                raise subprocess.TimeoutExpired(command, 180, output="private install diagnostic")
            return self.result(command, "Success\n")
        if args[:4] == ["shell", "am", "start", "-W"]:
            component = args[-1]
            case.assertEqual(runner.HOST + "/dev.ondevice.ai.sample.MainActivity", component)
            self.prelaunched = True
            return self.result(command, "Status: ok\n")
        if args == ["shell", "run-as", runner.TEST, "mkdir", "-p", runner.DEVICE_ROOT]:
            return self.result(command)
        if args[:5] == ["shell", "-T", "run-as", runner.TEST, "dd"]:
            case.assertTrue(self.prelaunched)
            source = options["stdin"]
            case.assertIsInstance(source.fileno(), int)
            self.descriptors.append(source)
            staging = args[5].removeprefix("of=")
            payload = source.read()
            self.staged[staging] = payload[:-1] if self.truncate_transfer else payload
            if self.transfer_exception is not None:
                raise self.transfer_exception
            return self.result(command)
        if args[:6] == ["shell", "-T", "run-as", runner.TEST, "wc", "-c"]:
            return self.result(command, f"{len(self.staged[args[-1]])} {args[-1]}\n")
        if args[:5] == ["shell", "-T", "run-as", runner.TEST, "sha256sum"]:
            value = "0" * 64 if self.bad_checksum else hashlib.sha256(self.staged[args[-1]]).hexdigest()
            return self.result(command, value + "  " + args[-1] + "\n")
        if args[:4] == ["shell", "run-as", runner.TEST, "mv"]:
            staging, final = args[-2:]
            self.published[final] = self.staged.pop(staging)
            if final.endswith("/LICENSE") and self.lock_after_transfer:
                self.locked = True
            return self.result(command)
        if args[:5] == ["shell", "run-as", runner.TEST, "rm", "-f"]:
            self.staged.pop(args[-1], None)
            return self.result(command)
        if args[:3] == ["shell", "am", "instrument"]:
            case.assertEqual(runner.TEST_CLASS, args[args.index("class") + 1])
            output = self.output if self.output is not None else instrumentation(self.phase, self.junit_pass, self.junit_count)
            return self.result(command, output + self.diagnostic, self.instrumentation_code)
        if args == ["shell", "am", "force-stop", runner.HOST]:
            return self.result(command)
        if args[0] == "uninstall":
            if self.uninstall_failure == args[-1]:
                return self.result(command, "Failure\n", 1)
            self.installed.discard(args[-1])
            return self.result(command, "Success\n")
        case.fail("Unexpected mock process: " + repr(command))


class QwenBenchmarkTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.here = self.root / "samples/android"
        self.here.mkdir(parents=True)
        self.directory = self.root / "models"
        self.directory.mkdir()
        self.lock = json.loads((runner.HERE.parents[1] / runner.larger.LOCK_RELATIVE).read_text())
        for index, asset in enumerate(self.lock["assets"]):
            payload = bytes([index + 1]) * (2048 + index)
            (self.directory / asset["path"]).write_bytes(payload)
            asset["sizeBytes"], asset["sha256"] = len(payload), hashlib.sha256(payload).hexdigest()
        self.raw_lock = json.dumps(self.lock).encode()
        self.lock_sha = hashlib.sha256(self.raw_lock).hexdigest()
        for module in (runner, runner.larger):
            patch = mock.patch.object(module, "LOCK_SHA256", self.lock_sha)
            patch.start()
            self.addCleanup(patch.stop)
        lock_path = self.root / runner.larger.LOCK_RELATIVE
        lock_path.parent.mkdir(parents=True)
        lock_path.write_bytes(self.raw_lock)
        self.catalog = b'{"trustedFixture":true}'
        path = self.here / "app/src/main/assets/model-catalog.json"
        path.parent.mkdir(parents=True)
        path.write_bytes(self.catalog)
        self.apks = {
            runner.HOST: self.here / "app/build/outputs/apk/automation/benchmark/sample-automation-benchmark.apk",
            runner.TEST: self.here / "app/build/outputs/apk/androidTest/automation/benchmark/sample-automation-benchmark-test.apk",
        }
        for package, apk in self.apks.items():
            self.write_apk(package)
            metadata = {"version": 3, "artifactType": {"type": "APK", "kind": "Directory"}, "applicationId": package,
                        "variantName": "automationBenchmark" if package == runner.HOST else "automationBenchmarkAndroidTest",
                        "elementType": "File", "elements": [{"type": "SINGLE", "filters": [], "outputFile": apk.name}]}
            (apk.parent / "output-metadata.json").write_text(json.dumps(metadata))
        self.commands = FakeCommands(self)
        self.builds = []
        self.counter = 0

    def write_apk(self, package, extra=None, lock=None, catalog=None):
        apk = self.apks[package]
        apk.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr("AndroidManifest.xml", b"manifest fixture")
            if package == runner.TEST:
                archive.writestr(runner.larger.LOCK_ASSET, self.raw_lock if lock is None else lock)
            else:
                archive.writestr("assets/model-catalog.json", self.catalog if catalog is None else catalog)
            for name, payload in (extra or {}).items():
                archive.writestr(name, payload)

    def apk_package(self, path):
        return next(package for package, apk in self.apks.items() if str(apk) == str(path))

    def build(self, command, timeout_seconds):
        self.builds.append((command, timeout_seconds))
        return 0

    def run_device(self, **overrides):
        self.counter += 1
        self.output = self.root / f"result-{self.counter}"
        arguments = dict(serial="USB-AUTHORIZED", model_dir=self.directory, output=self.output, here=self.here,
                         adb="adb", aapt="aapt", apksigner="apksigner", invoke=self.commands, build_runner=self.build)
        arguments.update(overrides)
        return runner.run(**arguments)

    def report(self):
        return json.loads((self.output / "report.json").read_text())

    def adb_calls(self):
        return [command[3:] for command, _ in self.commands.calls if command[0] == "adb"]

    def assert_no_personal_changes(self):
        for command in self.adb_calls():
            self.assertNotIn(runner.base.DEMO, command)
            self.assertNotIn(runner.base.DEMO + ".qwen", command)
            self.assertNotIn("settings", command)
            self.assertNotIn("reboot", command)
            if "run-as" in command:
                self.assertEqual(runner.TEST, command[command.index("run-as") + 1])

    def assert_no_instrumentation(self):
        self.assertFalse(any(command[:3] == ["shell", "am", "instrument"] for command in self.adb_calls()))

    def test_success_uses_release_variant_verified_signatures_and_test_only_binary_transport(self):
        report = self.run_device()
        self.assertEqual("passed", report["status"])
        self.assertEqual(1, report["passingTests"])
        self.assertFalse(report["apks"][runner.HOST]["debuggable"])
        self.assertTrue(report["apks"][runner.TEST]["debuggable"])
        self.assertEqual(4, len(self.commands.published))
        installed_order = [self.apk_package(command[-1]) for command in self.adb_calls() if command[0] == "install"]
        self.assertEqual([runner.TEST, runner.HOST], installed_order, "Declare the signature permission before installing its reader.")
        self.assertFalse(any("BenchmarkAssetGrantActivity" in str(command) for command in self.adb_calls()))
        self.assertTrue(all(source.closed for source in self.commands.descriptors))
        self.assertEqual([runner.TEST, runner.HOST], report["cleanup"]["removedPackages"])
        self.assertFalse(self.commands.installed)
        command = self.builds[0][0]
        for value in (":sample-android:assembleAutomationBenchmark", ":sample-android:assembleAutomationBenchmarkAndroidTest",
                      "-PsampleBenchmarkTests=true", "-PsampleModelTests=false", "-PsampleLargerModelTests=false"):
            self.assertIn(value, command)
        self.assert_no_personal_changes()
        self.assertFalse(report["phases"]["qwen-benchmark"]["metrics"]["productionPerformanceQualified"])

    def test_standalone_provider_is_java_and_has_only_framework_dependencies(self):
        source_root = runner.HERE / "app/src/benchmarkAcceptance"
        source = (source_root / "java/dev/ondevice/ai/sample/BenchmarkAssetProvider.java").read_text()
        imports = re.findall(r"(?m)^import ([A-Za-z0-9_.]+);$", source)
        self.assertTrue(imports)
        self.assertTrue(all(value.startswith(("android.", "java.")) for value in imports))
        self.assertNotRegex(source, r"\b(?:BenchmarkProfile|BuildConfig|R)\s*\.")
        self.assertNotIn("kotlin.", source)
        self.assertNotIn("androidx.", source)
        self.assertFalse((source_root / "kotlin/dev/ondevice/ai/sample/BenchmarkAssetProvider.kt").exists())

    def test_skip_build_still_checks_manifest_debug_flags_and_signatures(self):
        self.run_device(skip_build=True)
        self.assertFalse(self.builds)
        self.assertEqual(2, sum(command[0] == "apksigner" for command, _ in self.commands.calls))

    def test_preexisting_target_or_transport_refuses_without_build_or_package_changes(self):
        for package in (runner.HOST, runner.TEST):
            self.commands = FakeCommands(self)
            self.commands.preexisting.add(package)
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assertFalse(any(command[0] in {"install", "uninstall"} for command in self.adb_calls()))
            self.assertFalse(self.builds)

    def test_competing_package_appearing_after_build_is_preserved(self):
        self.commands.appear_on_check = (runner.TEST, 2)
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertFalse(any(command[0] in {"install", "uninstall"} for command in self.adb_calls()))
        self.assertIn(runner.TEST, self.commands.preexisting)

    def test_competing_target_between_installs_removes_only_owned_transport(self):
        self.commands.appear_on_check = (runner.HOST, 3)
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual([runner.TEST], self.report()["cleanup"]["removedPackages"])
        self.assertNotIn(["uninstall", runner.HOST], self.adb_calls())

    def test_zero_exit_already_exists_race_does_not_claim_competing_package(self):
        self.commands.race_on_install = runner.HOST
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual([runner.TEST], self.report()["cleanup"]["removedPackages"])
        self.assertIn(runner.HOST, self.commands.preexisting)

    def test_lost_install_reply_preserves_matching_artifact_without_confirmed_transaction_success(self):
        for package in (runner.HOST, runner.TEST):
            self.commands = FakeCommands(self)
            self.commands.lost_reply = package
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            expected_removed = [runner.TEST] if package == runner.HOST else []
            self.assertEqual(expected_removed, self.report()["cleanup"]["removedPackages"])
            self.assertIn(package, self.commands.installed)
            self.assertNotIn(["uninstall", package], self.adb_calls())
            self.assertIn("unconfirmed-ownership:" + package, self.report()["cleanup"]["errors"])
            self.assertFalse(any(command[:2] == ["shell", "sha256sum"] for command in self.adb_calls()))
            self.assert_no_personal_changes()

    def test_uncertain_install_with_different_hash_is_left_untouched(self):
        self.commands.lost_reply = runner.TEST
        self.commands.unconfirmed_hash = True
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertNotIn(["uninstall", runner.TEST], self.adb_calls())
        self.assertIn(runner.TEST, self.commands.installed)
        self.assertIn("unconfirmed-ownership:" + runner.TEST, self.report()["cleanup"]["errors"])

    def test_lost_install_reply_with_absent_package_does_not_claim_or_delete_it(self):
        self.commands.lost_reply = runner.HOST
        self.commands.lost_reply_committed = False
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual([runner.TEST], self.report()["cleanup"]["removedPackages"])
        self.assertEqual([], self.report()["cleanup"]["errors"])
        self.assertNotIn(["uninstall", runner.HOST], self.adb_calls())
        self.assertNotIn(runner.HOST, self.commands.installed)

    def test_debuggable_target_or_nondebuggable_transport_is_rejected_before_install(self):
        for package, value in ((runner.HOST, True), (runner.TEST, False)):
            self.commands = FakeCommands(self)
            self.commands.debuggable[package] = value
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assertFalse(any(command[0] == "install" for command in self.adb_calls()))

    def test_invalid_or_different_signatures_and_non_debug_certificate_are_rejected(self):
        for alteration in ("invalid", "different", "nondebug"):
            self.commands = FakeCommands(self)
            if alteration == "invalid":
                self.commands.signature_failure = True
            elif alteration == "different":
                self.commands.certificates[runner.TEST] = "b" * 64
            else:
                self.commands.certificate_name = "CN=Release signing"
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assertFalse(any(command[0] == "install" for command in self.adb_calls()))

    def test_sdk37_scheme_prefixed_certificate_format_runs_with_reverse_order_debug_dn(self):
        self.commands.signer_format = "sdk37"
        self.commands.certificate_name = "C=US, O=Android, CN=Android Debug"
        report = self.run_device()
        self.assertEqual("passed", report["status"])
        self.assertEqual("a" * 64, report["apks"][runner.HOST]["signerCertificateSha256"])

    def test_same_certificate_across_verified_schemes_is_one_signer(self):
        raw = ("Verifies\nVerified using v2 scheme (APK Signature Scheme v2): true\n"
               "Verified using v3 scheme (APK Signature Scheme v3): true\nNumber of signers: 1\n")
        for scheme in ("V2", "V3"):
            raw += f"{scheme} Signer: certificate DN: C=US, O=Android, CN=Android Debug\n"
            raw += f"{scheme} Signer: certificate SHA-256 digest: {'a' * 64}\n"
        self.assertEqual("a" * 64, runner._verified_debug_certificate(raw))

    def test_signer_count_scheme_mismatch_malformed_certificate_and_unknown_layout_fail_closed(self):
        raw = ("Verifies\nVerified using v2 scheme (APK Signature Scheme v2): true\nNumber of signers: 1\n"
               "V2 Signer: certificate DN: C=US, O=Android, CN=Android Debug\n"
               f"V2 Signer: certificate SHA-256 digest: {'a' * 64}\n")
        extra = ("Verified using v3 scheme (APK Signature Scheme v3): true\n"
                 "V3 Signer: certificate DN: C=US, O=Android, CN=Android Debug\n"
                 f"V3 Signer: certificate SHA-256 digest: {'b' * 64}\n")
        variants = (raw.replace("Number of signers: 1", "Number of signers: 2"),
                    raw.replace("V2 Signer:", "Signer #2"), raw + extra,
                    raw.replace("a" * 64, "a" * 63), raw.replace(": true", ": false"),
                    raw.replace("V2 Signer:", "Unknown Signer:"),
                    raw.replace("Number of signers: 1\n", ""))
        for value in variants:
            with self.assertRaises(runner.RunnerError):
                runner._verified_debug_certificate(value)

    def test_signature_provider_identity_process_permissions_and_no_transient_grants_are_required(self):
        for field, value in (("authority", "other.provider"), ("provider_exported", False),
                             ("provider_process", "main"), ("grant_uri_permissions", True),
                             ("provider_class", "androidx.core.content.FileProvider"), ("read_permission", "other.permission"),
                             ("write_permission", "other.permission"), ("permission_protection", "(type 0x11)0x0"),
                             ("target_read_permission", False)):
            self.commands = FakeCommands(self)
            setattr(self.commands, field, value)
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assertFalse(any(command[0] == "install" for command in self.adb_calls()))

    def test_internet_wrong_abi_and_embedded_weights_are_rejected(self):
        for alteration in ("internet", "abi", "weights"):
            self.commands = FakeCommands(self)
            self.write_apk(runner.TEST)
            if alteration == "internet":
                self.commands.internet.add(runner.TEST)
            elif alteration == "abi":
                self.commands.abi = "x86_64"
            else:
                self.write_apk(runner.TEST, {"assets/model.litertlm": b"weights"})
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assertFalse(any(command[0] == "install" for command in self.adb_calls()))

    def test_stale_lock_catalog_or_agp_variant_is_rejected(self):
        for alteration in ("lock", "catalog", "variant"):
            self.commands = FakeCommands(self)
            self.write_apk(runner.TEST)
            self.write_apk(runner.HOST)
            if alteration == "lock":
                self.write_apk(runner.TEST, lock=b"stale")
            elif alteration == "catalog":
                self.write_apk(runner.HOST, catalog=b"stale")
            else:
                metadata = self.apks[runner.HOST].parent / "output-metadata.json"
                value = json.loads(metadata.read_text())
                value["variantName"] = "automationDebug"
                metadata.write_text(json.dumps(value))
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assertFalse(any(command[0] == "install" for command in self.adb_calls()))

    def test_locked_asleep_and_lock_after_install_prevent_transfer(self):
        for alteration in ("locked", "asleep", "after-install"):
            self.commands = FakeCommands(self)
            self.commands.locked = alteration == "locked"
            self.commands.awake = alteration != "asleep"
            self.commands.lock_after_install = alteration == "after-install"
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assertFalse(self.commands.descriptors)
            self.assertFalse(self.commands.installed)

    def test_lock_after_transfer_prevents_instrumentation(self):
        for field in ("lock_after_transfer",):
            self.commands = FakeCommands(self)
            setattr(self.commands, field, True)
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assert_no_instrumentation()
            self.assertFalse(self.commands.installed)

    def test_truncated_or_wrong_digest_transfer_never_publishes_and_closes_fds(self):
        for field in ("truncate_transfer", "bad_checksum"):
            self.commands = FakeCommands(self)
            setattr(self.commands, field, True)
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assertFalse(self.commands.published)
            self.assertFalse(self.commands.staged)
            self.assertTrue(all(source.closed for source in self.commands.descriptors))
            self.assert_no_instrumentation()

    def test_interrupted_transfer_cleans_owned_packages_without_personal_app_calls(self):
        self.commands.transfer_exception = KeyboardInterrupt()
        with self.assertRaises(KeyboardInterrupt):
            self.run_device()
        self.assertFalse(self.commands.installed)
        self.assertTrue(all(source.closed for source in self.commands.descriptors))
        self.assert_no_personal_changes()

    def test_receipt_rejects_false_booleans_types_unqualified_scopes_and_unknown_private_fields(self):
        variants = (("targetDebuggable", True), ("cleanupReservedBytes", 1), ("nativeUsageKnown", True),
                    ("warmupRequests", True), ("productionPerformanceQualified", True), ("tokensPerSecond", 12),
                    ("prompt", "PRIVATE GENERATED CONTENT"))
        for key, value in variants:
            phase = passing_phase(self.lock)
            phase["metrics"][key] = value
            with self.assertRaises(runner.RunnerError):
                runner._validate_phase(phase, self.lock)

    def test_workload_duration_thresholds_counts_rss_and_latency_must_match_raw_evidence(self):
        changes = (("measuredDurationMillis", 299999), ("durationMillis", 420001), ("nativeStreamCalls", 300),
                   ("rssHighWaterBytes", 3221225473), ("firstVisibleP95Millis", 499), ("completionP95Millis", 1001))
        for key, value in changes:
            phase = passing_phase(self.lock)
            phase["metrics"][key] = value
            with self.assertRaises(runner.RunnerError):
                runner._validate_phase(phase, self.lock)
        phase = passing_phase(self.lock)
        phase["metrics"]["thresholds"]["firstVisibleP95Millis"] = 5001
        with self.assertRaises(runner.RunnerError):
            runner._validate_phase(phase, self.lock)

    def test_request_rows_counts_character_bounds_and_minimum_are_checked(self):
        for row in ([True, 1000, 40], [-1, 1000, 40], [1001, 1000, 40], [0, 30001, 40], [0, 1000, 0], [1, 2]):
            phase = passing_phase(self.lock)
            phase["metrics"]["requests"][0] = row
            with self.assertRaises(runner.RunnerError):
                runner._validate_phase(phase, self.lock)
        phase = passing_phase(self.lock)
        phase["metrics"]["requests"] = phase["metrics"]["requests"][:19]
        phase["metrics"].update(measuredRequestCount=19, nativeStreamCalls=20)
        with self.assertRaises(runner.RunnerError):
            runner._validate_phase(phase, self.lock)

    def test_nearest_rank_p95_is_recalculated_instead_of_trusting_summary(self):
        phase = passing_phase(self.lock)
        phase["metrics"].update(requests=[[index, 100, 10] for index in range(1, 21)], measuredRequestCount=20,
                                 nativeStreamCalls=21, firstVisibleP95Millis=19, completionP95Millis=100)
        runner._validate_phase(phase, self.lock)
        phase["metrics"]["firstVisibleP95Millis"] = 20
        with self.assertRaises(runner.RunnerError):
            runner._validate_phase(phase, self.lock)

    def test_sampling_coverage_thermal_abort_and_memory_prerequisites_are_enforced(self):
        for alteration in ("gap", "last", "thermal", "memory", "unknown-current"):
            phase = passing_phase(self.lock)
            if alteration == "gap":
                del phase["metrics"]["samples"][1:5]
            elif alteration == "last":
                phase["metrics"]["samples"] = phase["metrics"]["samples"][:10]
            elif alteration == "thermal":
                phase["metrics"]["samples"][4][1] = 3
                phase["metrics"]["maximumThermalStatus"] = 3
            elif alteration == "memory":
                phase["metrics"]["memoryPreflight"]["lowMemory"] = True
            else:
                phase["metrics"]["samples"][4][6] = "private current details"
            with self.assertRaises(runner.RunnerError):
                runner._validate_phase(phase, self.lock)

    def test_receipt_requires_one_bounded_unique_json_frame_and_no_device_identifier(self):
        valid = instrumentation(passing_phase(self.lock))
        variants = (valid + valid, valid.replace('"backend":"CPU"', '"backend":"CPU","backend":"CPU"'),
                    "INSTRUMENTATION_STATUS: qwenBenchmarkJson=" + "x" * (runner.MAX_RECEIPT_BYTES + 1),
                    valid.replace('"CPU"', '"USB-AUTHORIZED"'), valid.replace('"rssHighWaterBytes":2147483648', '"rssHighWaterBytes":NaN'))
        for raw in variants:
            with self.assertRaises(runner.RunnerError):
                runner._receipt(raw, "USB-AUTHORIZED", self.lock)

    def test_failed_thermal_receipt_is_preserved_but_cannot_become_a_pass(self):
        self.commands.phase["status"] = "failed"
        self.commands.phase["failureReason"] = "THERMAL_LIMIT"
        self.commands.phase["metrics"]["maximumThermalStatus"] = 3
        self.commands.phase["metrics"]["samples"][-1][1] = 3
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual("failed", self.report()["phases"]["qwen-benchmark"]["status"])
        self.assertTrue((self.output / "benchmark.json").is_file())
        self.assertFalse(self.commands.installed)

    def test_minimal_receipt_limit_failure_is_retained_with_bounded_counts_only(self):
        minimal = {"schemaVersion": 1, "status": "failed", "failureReason": "RECEIPT_LIMIT",
                   "metrics": {"measuredRequestCount": 4096, "recordedSampleCount": 421}}
        self.commands.phase = minimal
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual(minimal, self.report()["phases"]["qwen-benchmark"])
        self.assertEqual("failed", self.report()["status"])
        self.assertFalse(self.commands.installed)
        for key, value in (("measuredRequestCount", True), ("recordedSampleCount", 422)):
            invalid = copy.deepcopy(minimal)
            invalid["metrics"][key] = value
            with self.assertRaises(runner.RunnerError):
                runner._validate_phase(invalid, self.lock)

    def test_receipt_pass_requires_exactly_one_successful_junit_case(self):
        for passed, count in ((False, 1), (True, 2)):
            self.commands = FakeCommands(self)
            self.commands.junit_pass, self.commands.junit_count = passed, count
            with self.assertRaises(runner.RunnerError):
                self.run_device()
            self.assertEqual("failed", self.report()["status"])
            self.assertFalse(self.commands.installed)

    def test_arbitrary_instrumentation_diagnostics_are_never_saved(self):
        self.commands.diagnostic = "PRIVATE MODEL OUTPUT /private/example USB-AUTHORIZED\n"
        self.run_device()
        persisted = (self.output / "report.json").read_text() + (self.output / "benchmark.json").read_text()
        self.assertNotIn("PRIVATE MODEL OUTPUT", persisted)
        self.assertNotIn("USB-AUTHORIZED", persisted)
        self.assertNotIn(str(self.directory), persisted)

    def test_failed_cleanup_prevents_success_even_with_passing_receipt(self):
        self.commands.uninstall_failure = runner.TEST
        with self.assertRaises(runner.RunnerError):
            self.run_device()
        self.assertEqual("failed", self.report()["status"])
        self.assertIn(runner.TEST, self.report()["cleanup"]["errors"])
        self.assertNotIn(runner.HOST, self.commands.installed)

    def test_fresh_asset_permission_proof_and_closed_setup_diagnostics_are_required(self):
        for key, value in (("assetPermissionReady", False), ("assetPermissionProbeCount", 0), ("setupStage", "asset_copy")):
            phase = passing_phase(self.lock)
            phase["metrics"][key] = value
            with self.assertRaises(runner.RunnerError):
                runner._validate_phase(phase, self.lock)
        failed = {"schemaVersion": 1, "status": "failed", "failureReason": "HARNESS_FAILURE",
                  "metrics": {"setupStage": "foreground", "assetPermissionProbeCount": 0,
                              "assetPermissionReady": False, "failureClass": "CLASS_CAST", "durationMillis": 13}}
        runner._validate_phase(failed, self.lock)
        for key, value in (("failureClass", "java.io.PrivateFailure"), ("setupStage", "/private/model")):
            invalid = copy.deepcopy(failed)
            invalid["metrics"][key] = value
            with self.assertRaises(runner.RunnerError):
                runner._validate_phase(invalid, self.lock)


if __name__ == "__main__":
    unittest.main()
