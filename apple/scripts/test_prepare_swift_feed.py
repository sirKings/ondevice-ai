"""Offline feed preparation checks; all ZIP/source bytes below are authored fixtures."""

import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock
import warnings
import zipfile

import prepare_swift_feed as feed


BASE = "https://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha1"


def zipped(entries):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as archive:
        for name, data in entries.items():
            archive.writestr(name, data)
    return output.getvalue()


class FeedTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.repo = Path(temporary.name).resolve() / "repo"
        self.candidate = self.repo / "build/candidate"
        self.output = self.repo / "build/feed-overlay"
        self.candidate.mkdir(parents=True)
        self.repo.joinpath("LICENSE").write_bytes(b"authored first-party license\n")
        self.bindings = []
        for target in sorted(feed.TARGETS):
            suffix = ".c" if target == "COnnxBridge" else ".swift"
            relative = "apple/Sources/" + target + "/Fixture" + suffix
            data = ("// authored " + target + " source\n").encode()
            self.put(self.repo, relative, data)
            output = relative.removeprefix("apple/")
            self.put(self.candidate, output, data)
            self.bindings.append({"source": relative, "output": output, **feed.identity(data)})
        self.put(self.candidate, "LICENSE", self.repo.joinpath("LICENSE").read_bytes())
        self.put(self.candidate, "Sources/OnDeviceAINotices/OnDeviceAINotices.swift", feed.NOTICE_ACCESSOR)
        self.put(self.candidate, feed.NOTICE_ROOT + "FirstPartyLICENSE", self.repo.joinpath("LICENSE").read_bytes())
        self.put(self.candidate, feed.NOTICE_ROOT + "Native/index.md", b"Authored notice index\n")
        self.put(self.candidate, feed.NOTICE_ROOT + "Native/manifest.json", b'{"fixture":true}\n')
        self.source_information = b"Authored native source information\n"
        self.put(self.repo, "validation/notices/native-source-information.md", self.source_information)
        self.put(self.candidate, feed.NOTICE_ROOT + "Native/source-information.md", self.source_information)
        self.put_notice_object(b"authored notice text\n", ".txt")
        self.notice_archive = self.put_notice_object(zipped({"Fixture.html": b"<p>Authored notice</p>"}), ".zip")
        runtime_text = b"Authored Kotlin runtime license\r\n"
        runtime_digest = hashlib.sha256(runtime_text).hexdigest()
        self.runtime_resources = {
            "manifest.json": json.dumps({"schemaVersion": 1, "kind": "kotlin_native_runtime_attribution",
                                         "records": [{"objectPath": "objects/" + runtime_digest + ".txt",
                                                      "sizeBytes": len(runtime_text), "sha256": runtime_digest}]}).encode(),
            "index.md": b"Authored runtime notice index\n",
            "objects/" + runtime_digest + ".txt": runtime_text,
        }
        for name, data in self.runtime_resources.items():
            self.put(self.candidate, feed.NOTICE_ROOT + "Kotlin/" + name, data)
        runtime_patch = mock.patch.object(feed.packager, "runtime_resource_plan", return_value=self.runtime_resources)
        runtime_patch.start()
        self.addCleanup(runtime_patch.stop)
        for name in ("LICENSE", "ThirdPartyNotices.txt"):
            self.put(self.candidate, "Sources/OnDeviceAIOnnx/Resources/" + name, b"authored upstream bytes\r\n")
        for target in feed.preflight.SDK_TARGETS:
            entries = {target + ".xcframework/Info.plist": b"authored plist-shaped fixture"}
            if target == "OnDeviceAI":
                header = "\n".join('swift_name("' + name + '")' for name in feed.preflight.REQUIRED_SYMBOLS)
                for platform in ("ios-arm64", "ios-arm64-simulator"):
                    entries["OnDeviceAI.xcframework/" + platform + "/OnDeviceAI.framework/Headers/OnDeviceAI.h"] = header.encode()
            self.put(self.candidate, "Artifacts/" + target + ".xcframework.zip", zipped(entries))
        self.controls = {key: False for key in ("publicationAuthorized", "legalClearance", "securityComplete",
                         "sourceMappingComplete", "finalSignedAppVerified", "intrinsicReleaseAttested")}
        self.controls["producerTreeBindingVerified"] = True
        self.refresh()
        pins = {name: ((self.candidate / "Artifacts" / (name + ".xcframework.zip")).stat().st_size,
                       feed.preflight.sha256(self.candidate / "Artifacts" / (name + ".xcframework.zip")))
                for name in feed.preflight.NATIVE_PINS}
        patch = mock.patch.dict(feed.preflight.NATIVE_PINS, pins, clear=True)
        patch.start()
        self.addCleanup(patch.stop)
        forbidden = mock.patch.object(subprocess, "run", side_effect=AssertionError("No build/network tool may run"))
        forbidden.start()
        self.addCleanup(forbidden.stop)

    def put(self, root, relative, data):
        target = root / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        return target

    def put_notice_object(self, data, suffix):
        return self.put(self.candidate, feed.NOTICE_ROOT + "Native/objects/" + hashlib.sha256(data).hexdigest() + suffix, data)

    def refresh(self):
        artifacts = [{"module": name, "path": "Artifacts/" + name + ".xcframework.zip",
                      **feed.identity((self.candidate / "Artifacts" / (name + ".xcframework.zip")).read_bytes())}
                     for name in sorted(feed.preflight.SDK_TARGETS)]
        self.put(self.candidate, "Package.swift", feed.packager.manifest("standalone", artifacts))
        files = [{"path": path.relative_to(self.candidate).as_posix(), **feed.identity(path.read_bytes())}
                 for path in sorted(self.candidate.rglob("*"))
                 if path.is_file() and path != self.candidate / "distribution.json"]
        self.metadata = {"schemaVersion": 1, "kind": "standalone", "version": "0.1.0-alpha1",
                         "artifacts": artifacts, "files": files, "sourceBindings": self.bindings,
                         "runtimeNoticeManifestSha256": hashlib.sha256(self.runtime_resources["manifest.json"]).hexdigest(),
                         "nativeSourceInformationSha256": hashlib.sha256(self.source_information).hexdigest(),
                         "controls": self.controls}
        self.save_metadata()

    def save_metadata(self):
        self.put(self.candidate, "distribution.json", json.dumps(self.metadata).encode())

    def prepare(self, layout="monorepo", output=None):
        return feed.prepare(self.candidate, BASE, layout, output or self.output, repo=self.repo)

    def test_alpha2_overlay_preserves_exact_candidate_artifact_pins(self):
        self.metadata["version"] = "0.1.0-alpha2"
        self.save_metadata()
        base = "https://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha2"
        plan = feed.prepare(self.candidate, base, "monorepo", self.output, repo=self.repo)
        self.assertEqual("0.1.0-alpha2", plan["version"])
        manifest = (self.output / "Package.swift").read_text()
        for artifact in self.metadata["artifacts"]:
            self.assertIn('checksum: "' + artifact["sha256"] + '"', manifest)
        self.assertTrue(all(asset["url"].startswith(base + "/") for asset in plan["assets"]))

    def test_mixed_release_reuses_only_pinned_vendor_urls_and_uploads_one_core(self):
        self.metadata["version"] = "0.1.0-alpha2"
        self.save_metadata()
        base = feed.TRUSTED_RELEASE_PREFIX + "0.1.0-alpha2"
        plan = feed.prepare(self.candidate, base, "monorepo", self.output, repo=self.repo,
                            vendor_release_base_url=BASE)
        self.assertEqual(BASE, plan["vendorReleaseBaseUrl"])
        self.assertEqual(1, plan["assetUploadsRequired"])
        manifest = (self.output / "Package.swift").read_text()
        for artifact in plan["assets"]:
            core = artifact["module"] == "OnDeviceAI"
            selected = base if core else BASE
            self.assertEqual(selected + "/" + artifact["fileName"], artifact["url"])
            self.assertEqual(core, artifact["uploadRequired"])
            self.assertEqual("new-release-upload" if core else "reuse-existing-release-reference", artifact["deliveryMode"])
            self.assertIn('url: "' + artifact["url"] + '", checksum: "' + artifact["sha256"] + '"', manifest)
            self.assertFalse(artifact["uploaded"])
            self.assertFalse(artifact["availabilityVerified"])
        self.assertFalse(any(plan["actions"].values()))
        self.assertFalse(any(plan["approvals"].values()))

    def test_vendor_reuse_rejects_untrusted_or_unapproved_release_prefixes(self):
        base = feed.TRUSTED_RELEASE_PREFIX + "0.1.0-alpha2"
        for vendor in ("http://github.com/sirKings/ondevice-ai/releases/download/0.1.0-alpha1",
                       "https://github.com/another/ondevice-ai/releases/download/0.1.0-alpha1",
                       "https://github.com/sirKings/another/releases/download/0.1.0-alpha1",
                       BASE + "/extra", BASE + "?token=fixture", BASE + "#fragment",
                       feed.TRUSTED_RELEASE_PREFIX + "0.1.0-alpha3"):
            with self.subTest(vendor=vendor), self.assertRaises(ValueError):
                feed.prepare(self.candidate, base, "monorepo", self.output, repo=self.repo,
                             vendor_release_base_url=vendor)
        self.assertFalse(self.output.exists())

    def test_reused_vendor_urls_cannot_relabel_the_first_party_release(self):
        self.metadata["version"] = "0.1.0-alpha2"
        self.save_metadata()
        with self.assertRaisesRegex(feed.FeedError, "core_release_url_version_mismatch"):
            feed.prepare(self.candidate, BASE, "monorepo", self.output, repo=self.repo,
                         vendor_release_base_url=BASE)
        self.assertFalse(self.output.exists())

    def test_monorepo_overlay_binds_original_sources_and_remote_assets_without_applying(self):
        before = {row["source"]: (self.repo / row["source"]).read_bytes() for row in self.bindings}
        plan = self.prepare()
        manifest = (self.output / "Package.swift").read_text()
        self.assertEqual("prepared_not_applied", plan["status"])
        for target in feed.TARGETS | {"OnDeviceAINotices"}:
            self.assertIn('path: "apple/Sources/' + target + '"', manifest)
        for asset in plan["assets"]:
            self.assertIn('url: "' + BASE + "/" + asset["fileName"] + '"', manifest)
            self.assertIn('checksum: "' + asset["sha256"] + '"', manifest)
            self.assertFalse(asset["uploaded"])
            self.assertFalse(asset["availabilityVerified"])
        self.assertFalse((self.output / "Artifacts").exists())
        self.assertFalse(any(path.name == ".git" for path in self.output.rglob("*")))
        for name, data in self.runtime_resources.items():
            self.assertEqual(data, (self.output / "apple" / (feed.NOTICE_ROOT + "Kotlin/" + name)).read_bytes())
        self.assertEqual(1, len(list(self.output.rglob("*.zip"))), "Only the authored notice archive may be copied")
        for binding in plan["sourceBindings"]:
            self.assertEqual(before[binding["source"]], (self.output / binding["overlay"]).read_bytes())
            self.assertEqual(before[binding["source"]], (self.repo / binding["source"]).read_bytes())
        self.assertEqual(plan, json.loads((self.output / "delivery-plan.json").read_text()))

    def test_flat_layout_retains_sources_without_creating_a_repository(self):
        plan = self.prepare("standalone")
        self.assertEqual("standalone", plan["layout"])
        self.assertTrue((self.output / "Sources/OnDeviceAIApple/Fixture.swift").is_file())
        self.assertFalse((self.output / "apple").exists())
        self.assertNotIn('path: "apple/Sources/', (self.output / "Package.swift").read_text())

    def test_draft_candidate_controls_cannot_become_delivery_approval(self):
        plan = self.prepare()
        self.assertTrue(plan["candidateControls"]["producerTreeBindingVerified"])
        self.assertFalse(any(plan["approvals"].values()))
        self.assertFalse(any(plan["actions"].values()))
        self.assertEqual("not_verified", plan["urlAvailability"])

    def test_claimed_candidate_approval_and_missing_producer_binding_are_rejected(self):
        self.controls["publicationAuthorized"] = True
        self.refresh()
        with self.assertRaisesRegex(feed.FeedError, "not_feed_authorization"):
            self.prepare()
        self.controls["publicationAuthorized"] = False
        self.controls["producerTreeBindingVerified"] = False
        self.refresh()
        with self.assertRaisesRegex(feed.FeedError, "producer_binding_missing"):
            self.prepare()
        self.assertFalse(self.output.exists())

    def test_release_url_rejects_credentials_query_fragment_nonhttps_and_traversal(self):
        for base in ("http://example.invalid/release", "https://user:password@example.invalid/release",
                     BASE + "?token=fixture", BASE + "#fragment", "https://example.invalid:443/release",
                     "https://example.invalid/release/../other", BASE + '\n"'):
            with self.subTest(base=base), self.assertRaises(ValueError):
                feed.prepare(self.candidate, base, "monorepo", self.output, repo=self.repo)
        self.assertFalse(self.output.exists())

    def test_stale_artifact_inventory_rejects_tampered_sdk_bytes(self):
        with (self.candidate / "Artifacts/OnDeviceAI.xcframework.zip").open("ab") as artifact:
            artifact.write(b"authored changed bytes")
        with self.assertRaisesRegex(ValueError, "artifact_inventory_mismatch"):
            self.prepare()

    def test_self_consistent_runtime_notice_tamper_does_not_override_repository_inputs(self):
        self.put(self.candidate, feed.NOTICE_ROOT + "Kotlin/index.md", b"altered runtime index\n")
        self.refresh()
        with self.assertRaisesRegex(feed.FeedError, "runtime_notice_resource_mismatch"):
            self.prepare()

    def test_missing_runtime_notice_cannot_be_hidden_by_refreshing_inventory(self):
        (self.candidate / (feed.NOTICE_ROOT + "Kotlin/index.md")).unlink()
        self.refresh()
        with self.assertRaisesRegex(ValueError, "missing_runtime_notices"):
            self.prepare()

    def test_source_information_cannot_diverge_from_reviewed_repository_document(self):
        changed = b"changed source references\n"
        self.put(self.candidate, feed.NOTICE_ROOT + "Native/source-information.md", changed)
        self.refresh()
        self.metadata["nativeSourceInformationSha256"] = hashlib.sha256(changed).hexdigest()
        self.save_metadata()
        with self.assertRaisesRegex(feed.FeedError, "native_source_information_binding_mismatch"):
            self.prepare()

    def test_candidate_source_cannot_diverge_from_repository_even_with_updated_file_hash(self):
        self.put(self.candidate, self.bindings[0]["output"], b"// changed candidate source\n")
        self.refresh()
        with self.assertRaisesRegex(feed.FeedError, "candidate_source_binding_mismatch"):
            self.prepare()

    def test_repository_source_change_or_new_source_invalidates_old_candidate_binding(self):
        self.put(self.repo, self.bindings[0]["source"], b"// new repository source bytes\n")
        with self.assertRaisesRegex(feed.FeedError, "repository_source_binding_mismatch"):
            self.prepare()
        self.put(self.repo, "apple/Sources/OnDeviceAIApple/New.swift", b"// newly added source\n")
        with self.assertRaisesRegex(feed.FeedError, "source_binding_inventory_mismatch"):
            self.prepare()

    def test_missing_or_forged_binding_cannot_hide_ordinary_source(self):
        self.metadata["sourceBindings"] = self.bindings[:-1]
        self.save_metadata()
        with self.assertRaisesRegex(feed.FeedError, "source_binding_inventory_mismatch"):
            self.prepare()
        self.metadata["sourceBindings"] = [dict(row) for row in self.bindings]
        self.metadata["sourceBindings"][0]["source"] = "../../outside.swift"
        self.save_metadata()
        with self.assertRaisesRegex(feed.FeedError, "repository_source_binding_mismatch"):
            self.prepare()

    def test_unsafe_extras_and_additional_artifact_payloads_are_not_silently_copied(self):
        for relative in (".git/config", "Artifacts/unexpected.a", "Sources/OnDeviceAIApple/unbound.swift"):
            with self.subTest(relative=relative):
                extra = self.put(self.candidate, relative, b"authored marker, not native binary\n")
                self.refresh()
                with self.assertRaises(feed.FeedError):
                    self.prepare()
                extra.unlink()
        self.assertFalse(self.output.exists())

    def test_symlink_source_and_symlink_output_parent_fail_without_following(self):
        path = self.candidate / self.bindings[0]["output"]
        path.unlink()
        path.symlink_to(self.repo / self.bindings[0]["source"])
        with self.assertRaises(ValueError):
            self.prepare()
        path.unlink()
        self.put(self.candidate, self.bindings[0]["output"], (self.repo / self.bindings[0]["source"]).read_bytes())
        self.refresh()
        linked = self.repo / "build/linked"
        linked.symlink_to(self.repo / "build", target_is_directory=True)
        with self.assertRaisesRegex(feed.FeedError, "symlink_path_rejected"):
            self.prepare(output=linked / "overlay")

    def test_candidate_special_files_extra_symlinks_and_unbound_empty_directories_fail(self):
        special = self.candidate / "unexpected-pipe"
        os.mkfifo(special)
        with self.assertRaisesRegex(feed.FeedError, "link_or_special_file"):
            self.prepare()
        special.unlink()
        special.symlink_to(self.repo / "LICENSE")
        with self.assertRaisesRegex(feed.FeedError, "link_or_special_file"):
            self.prepare()
        special.unlink()
        special.mkdir()
        with self.assertRaisesRegex(feed.FeedError, "directory_not_manifest_bound"):
            self.prepare()
        self.assertFalse(self.output.exists())

    def test_first_party_license_copies_must_match_current_repository_license(self):
        self.put(self.candidate, "LICENSE", b"changed root license\n")
        self.refresh()
        with self.assertRaisesRegex(feed.FeedError, "repository_license_mismatch"):
            self.prepare()
        self.put(self.candidate, "LICENSE", self.repo.joinpath("LICENSE").read_bytes())
        self.put(self.candidate, feed.NOTICE_ROOT + "FirstPartyLICENSE", b"changed notice license\n")
        self.refresh()
        with self.assertRaisesRegex(feed.FeedError, "repository_license_mismatch"):
            self.prepare()

    def test_source_mutation_during_generation_cannot_emit_complete_overlay(self):
        original = feed.remote_manifest
        def changed(*args):
            result = original(*args)
            self.put(self.repo, self.bindings[0]["source"], b"// source changed during preparation\n")
            return result
        with mock.patch.object(feed, "remote_manifest", side_effect=changed):
            with self.assertRaisesRegex(feed.FeedError, "sources_changed_during_preparation"):
                self.prepare()
        self.assertFalse(self.output.exists())
        self.assertFalse(list(self.repo.joinpath("build").glob(".swift-feed-*")))

    def test_existing_output_is_preserved_and_output_must_stay_in_ignored_build_tree(self):
        self.output.mkdir()
        (self.output / "keep.txt").write_text("keep\n")
        with self.assertRaisesRegex(feed.FeedError, "output_must_be_new"):
            self.prepare()
        self.assertEqual("keep\n", (self.output / "keep.txt").read_text())
        with self.assertRaisesRegex(feed.FeedError, "ignored_build_directory"):
            self.prepare(output=self.repo / "source-overlay")

    def test_lexical_parent_traversal_cannot_escape_ignored_build_directory(self):
        for relative in ("build/../outside-feed", "build/x/../../outside-feed-nested"):
            with self.subTest(relative=relative), self.assertRaisesRegex(feed.FeedError, "path_traversal_rejected"):
                self.prepare(output=self.repo / relative)
        self.assertFalse((self.repo / "outside-feed").exists())
        self.assertFalse((self.repo / "outside-feed-nested").exists())
        self.assertFalse((self.repo / "build/x").exists())

    def test_upstream_notice_bytes_and_text_archive_are_preserved_and_classified(self):
        plan = self.prepare()
        relative = "apple/" + self.notice_archive.relative_to(self.candidate).as_posix()
        self.assertEqual(self.notice_archive.read_bytes(), (self.output / relative).read_bytes())
        self.assertEqual(1, plan["noticeArchives"][0]["entryCount"])
        self.assertIn("retained unchanged", plan["noticeArchives"][0]["scope"])
        self.assertEqual(b"authored upstream bytes\r\n", (self.output / "apple/Sources/OnDeviceAIOnnx/Resources/LICENSE").read_bytes())

    def test_notice_archive_with_nontext_entry_cannot_become_a_feed_resource(self):
        self.notice_archive.unlink()
        self.put_notice_object(zipped({"unexpected.a": b"authored marker"}), ".zip")
        self.refresh()
        with self.assertRaisesRegex(feed.FeedError, "notice_archive_contains_nontext_payload"):
            self.prepare()

    def test_upstream_duplicate_notice_names_are_inspected_by_occurrence_without_extraction(self):
        self.notice_archive.unlink()
        output = io.BytesIO()
        with warnings.catch_warnings(), zipfile.ZipFile(output, "w") as archive:
            warnings.simplefilter("ignore", UserWarning)
            archive.writestr("Fixture.html", "<p>Authored occurrence one</p>")
            archive.writestr("Fixture.html", "<p>Authored occurrence two</p>")
        self.put_notice_object(output.getvalue(), ".zip")
        self.refresh()
        plan = self.prepare()
        self.assertEqual(2, plan["noticeArchives"][0]["entryCount"])
        self.assertEqual(1, plan["noticeArchives"][0]["distinctNameCount"])
        self.assertEqual(1, plan["noticeArchives"][0]["duplicateNameOccurrenceCount"])

    def test_content_addressed_notice_identity_and_generated_accessor_are_checked(self):
        self.put(self.candidate, feed.NOTICE_ROOT + "Native/objects/" + "0" * 64 + ".txt", b"authored changed bytes")
        self.refresh()
        with self.assertRaisesRegex(feed.FeedError, "notice_object_identity"):
            self.prepare()
        (self.candidate / (feed.NOTICE_ROOT + "Native/objects/" + "0" * 64 + ".txt")).unlink()
        self.put(self.candidate, "Sources/OnDeviceAINotices/OnDeviceAINotices.swift", b"// changed generated accessor\n")
        self.refresh()
        with self.assertRaisesRegex(feed.FeedError, "generated_notice_accessor_mismatch"):
            self.prepare()

    def test_deterministic_overlay_manifest_plan_and_file_hashes(self):
        first = self.prepare()
        second = self.prepare(output=self.repo / "build/second-overlay")
        self.assertEqual(first, second)
        for record in first["files"]:
            self.assertEqual({"sizeBytes": record["sizeBytes"], "sha256": record["sha256"]},
                             feed.identity((self.output / record["path"]).read_bytes()))

    def test_cli_failure_is_sanitized_and_does_not_print_private_paths(self):
        output = io.StringIO()
        with mock.patch.object(feed, "prepare", side_effect=feed.FeedError(str(self.repo))), contextlib.redirect_stdout(output):
            result = feed.main(["--candidate", str(self.candidate), "--release-base-url", BASE,
                                "--layout", "monorepo", "--output", str(self.output)])
        self.assertEqual(1, result)
        self.assertNotIn(str(self.repo), output.getvalue())
        self.assertEqual("failed", json.loads(output.getvalue())["status"])


if __name__ == "__main__":
    unittest.main()
