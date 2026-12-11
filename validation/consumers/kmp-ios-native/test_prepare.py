import hashlib
import importlib.util
from pathlib import Path
import tempfile
import unittest


SPEC = importlib.util.spec_from_file_location("native_consumer_prepare", Path(__file__).with_name("prepare.py"))
prepare = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(prepare)


class ConsumerPreparationTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(dir=prepare.ROOT / "build")
        self.addCleanup(self.temporary.cleanup)
        self.output = Path(self.temporary.name) / "consumer"

    def create(self):
        return prepare.prepare("dev.ondevice.ai", "0.1.0-SNAPSHOT",
                               str(prepare.ROOT / "build/explicit-staging-repository"), self.output)

    def test_copies_self_contained_inputs_and_checks_both_before_and_after_generated_build_state(self):
        plan = self.create()
        digest = hashlib.sha256(prepare.encoded(plan)).hexdigest()
        self.assertEqual(len(plan["files"]), 12)
        self.assertEqual((self.output / "assets/tokens.onnx").read_bytes(),
                         (prepare.ROOT / "native-test-fixtures/onnx/tokens.onnx").read_bytes())
        (self.output / "build").mkdir()
        (self.output / "build/generated-result").write_text("Not a declared input")
        self.assertEqual(prepare.check(self.output, digest), plan)
        settings = (self.output / "settings.gradle.kts").read_text()
        self.assertIn('from(files("version-catalog.toml"))', settings)
        self.assertNotIn("../", settings)
        self.assertIn("exclusiveContent", settings)
        self.assertNotIn("includeBuild", settings)
        self.assertFalse(any(plan["controls"].values()))

    def test_output_must_be_new(self):
        self.create()
        with self.assertRaises(Exception):
            self.create()

    def test_trained_profile_is_explicit_self_contained_and_contains_no_model_weights(self):
        plan = prepare.prepare("dev.ondevice.ai", "0.1.0-SNAPSHOT", "https://example.com/reviewed-maven",
                               self.output, with_litert=True)
        self.assertTrue(plan["trainedLiteRtAcceptance"])
        self.assertEqual(len(plan["files"]), 15)
        digest = hashlib.sha256(prepare.encoded(plan)).hexdigest()
        self.assertEqual(prepare.check(self.output, digest), plan)
        build = (self.output / "build.gradle.kts").read_text()
        self.assertIn('"adapter-litert-ios"', build)
        self.assertIn("nativeBridges.size == runtimeModules.size", build)
        self.assertIn("runTrainedLiteRtAcceptance", (self.output / "swift/main.swift").read_text())
        self.assertTrue((self.output / "src/iosMain/kotlin/consumer/TrainedLiteRtConsumer.kt").is_file())
        self.assertFalse(any(row["path"].endswith(".litertlm") for row in plan["files"]))
        self.assertTrue((self.output / "run_trained.py").is_file())
        self.assertEqual((self.output / "assets/qwen2.5-1.5b-int8.lock.json").read_bytes(),
                         (prepare.ROOT / "validation/text-models/qwen2.5-1.5b-int8.lock.json").read_bytes())

    def test_default_profile_does_not_resolve_or_compile_litert(self):
        plan = self.create()
        self.assertFalse(plan["trainedLiteRtAcceptance"])
        self.assertNotIn('"adapter-litert-ios"', (self.output / "build.gradle.kts").read_text())
        self.assertFalse((self.output / "src/iosMain/kotlin/consumer/TrainedLiteRtConsumer.kt").exists())

    def test_strict_apple_profile_copies_only_its_native_generation_inputs(self):
        plan = prepare.prepare("dev.ondevice.ai", "0.1.0-SNAPSHOT", "https://example.com/reviewed-maven",
                               self.output, with_apple_model=True)
        self.assertTrue(plan["appleModelAcceptance"])
        self.assertFalse(plan["trainedLiteRtAcceptance"])
        self.assertEqual(len(plan["files"]), 15)
        self.assertEqual(prepare.check(self.output, hashlib.sha256(prepare.encoded(plan)).hexdigest()), plan)
        self.assertTrue((self.output / "src/iosMain/kotlin/consumer/AppleModelConsumer.kt").is_file())
        self.assertTrue((self.output / "run_apple.py").is_file())
        self.assertTrue((self.output / "ios-app/Info.plist").is_file())
        self.assertFalse((self.output / "run_trained.py").exists())
        self.assertFalse((self.output / "assets/qwen2.5-1.5b-int8.lock.json").exists())
        self.assertNotIn('"adapter-litert-ios"', (self.output / "build.gradle.kts").read_text())
        self.assertFalse(any(plan["controls"].values()))

    def test_positive_model_profiles_are_mutually_exclusive_before_writing(self):
        with self.assertRaisesRegex(ValueError, "Select one positive"):
            prepare.prepare("dev.ondevice.ai", "0.1.0-SNAPSHOT", "https://example.com/reviewed-maven",
                            self.output, with_litert=True, with_apple_model=True)
        self.assertFalse(self.output.exists())

    def test_declared_source_changes_are_detected(self):
        plan = self.create()
        (self.output / "src/iosMain/kotlin/consumer/IosConsumer.kt").write_text("Changed")
        with self.assertRaisesRegex(ValueError, "input changed"):
            prepare.check(self.output, hashlib.sha256(prepare.encoded(plan)).hexdigest())

    def test_extra_compilable_source_is_rejected(self):
        plan = self.create()
        (self.output / "src/iosMain/kotlin/consumer/Unexpected.kt").write_text("class Unexpected")
        with self.assertRaisesRegex(ValueError, "Unexpected consumer input"):
            prepare.check(self.output, hashlib.sha256(prepare.encoded(plan)).hexdigest())

    def test_plan_requires_exact_reviewed_digest(self):
        self.create()
        with self.assertRaisesRegex(ValueError, "plan digest mismatch"):
            prepare.check(self.output, "0" * 64)

    def test_repositories_cannot_contain_credentials_or_insecure_network_schemes(self):
        for value in ("http://example.com/maven", "https://token@example.com/maven", "https://example.com/maven?token=x"):
            with self.subTest(value=value), self.assertRaises(ValueError):
                prepare.repository_uri(value)
        self.assertEqual(prepare.repository_uri("https://repo.maven.apache.org/maven2/"),
                         "https://repo.maven.apache.org/maven2")


if __name__ == "__main__":
    unittest.main()
