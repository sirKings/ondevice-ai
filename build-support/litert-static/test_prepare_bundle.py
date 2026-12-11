"""Authored, tiny offline distributions exercise the real ZIP/install boundary."""

import copy
import hashlib
import json
import os
from pathlib import Path
import stat
import tempfile
import unittest
from unittest.mock import patch
import warnings
import zipfile

import archive_bundle
import prepare_bundle as bundle


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n")


class BundlePreparationTests(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name).resolve()
        self.source = self.root / "source"
        self.source.mkdir()

        def member(name, data):
            path = self.source / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
            return {"path": name, **bundle.pin(data)}

        self.manifest = {
            "schemaVersion": 1, "kind": "ondevice-ai-litert-static-bundle", "sdkVersion": "0.20.0",
            "cApiVersion": "1.1.0", "sourceCommit": bundle.SOURCE_COMMIT, "sourceBuiltDerivative": True,
            "headers": [member("include/" + name, ("/* " + name + " */\r\n").encode())
                        for name in sorted(bundle.PUBLIC_HEADERS)],
            "targets": {name: {"minimumOs": "15.0", "linkerOpts": ["-lc++"],
                               "archive": member(name + "/libLiteRTLMCPU.a", b"!<arch>\nauthored-test-only")}
                        for name in ("iosArm64", "iosSimulatorArm64")},
            "notices": [member("notices/LICENSE.txt", b"Original authored notice\r\n")],
            "sourceInformation": member("source-information.md", b"Authored fixture source information\n"),
            "provenance": {"staticArchiveInputParameters": [], "dependencyRecipes": []},
        }
        write_json(self.source / "manifest.json", self.manifest)
        self.manifest_sha = bundle.pin((self.source / "manifest.json").read_bytes())["sha256"]
        self.distribution = self.root / "distribution"
        self.lock = archive_bundle.archive_bundle(self.source, self.distribution, self.manifest_sha)
        self.archive = self.distribution / (bundle.IDENTITY + ".zip")
        self.lock_path = self.distribution / "native-bundle.lock.json"
        self.destination = self.root / "cache" / bundle.IDENTITY

    def prepare(self, archive=None, destination=None, lock_path=None):
        return bundle.prepare(self.archive if archive is None else archive,
                              self.destination if destination is None else destination,
                              self.lock_path if lock_path is None else lock_path)

    def mutated_zip(self, change=None, suffix=b"", prefix=b""):
        path = self.root / "changed.zip"
        with zipfile.ZipFile(self.archive) as original:
            entries = [(copy.copy(info), original.read(info)) for info in original.infolist()]
        if change is not None:
            entries = change(entries)
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_STORED) as changed:
                for info, raw in entries:
                    changed.writestr(info, raw)
        if prefix or suffix:
            path.write_bytes(prefix + path.read_bytes() + suffix)
        lock = copy.deepcopy(self.lock)
        lock["archive"].update(bundle.pin(path.read_bytes()))
        lock_path = self.root / "changed-lock.json"
        write_json(lock_path, lock)
        return path, lock_path

    def assert_rejected(self, archive, lock=None):
        with patch.object(bundle, "download", side_effect=AssertionError("Unexpected network request")):
            with self.assertRaises((bundle.PreparationError, OSError)):
                self.prepare(archive=archive, lock_path=self.lock_path if lock is None else lock)
        self.assertFalse(self.destination.exists())
        if self.destination.parent.exists():
            self.assertEqual(list(self.destination.parent.iterdir()), [])

    def test_offline_install_preserves_all_bytes_and_modes(self):
        with patch.object(bundle, "download", side_effect=AssertionError("Unexpected network request")):
            self.assertEqual(self.prepare(), "prepared")
        for row in self.lock["members"]:
            expected = self.source / row["path"]
            actual = self.destination / row["path"]
            self.assertEqual(actual.read_bytes(), expected.read_bytes())
            self.assertEqual(stat.S_IMODE(actual.stat().st_mode), 0o644)
        self.assertIn(b"\r\n", (self.destination / "notices/LICENSE.txt").read_bytes())

    def test_valid_install_is_idempotent_without_archive_or_network(self):
        self.prepare()
        before = (self.destination / "manifest.json").stat().st_mtime_ns
        with patch.object(bundle, "download", side_effect=AssertionError("Unexpected network request")):
            self.assertEqual(bundle.prepare(self.root / "missing.zip", self.destination, self.lock_path), "already_prepared")
        self.assertEqual((self.destination / "manifest.json").stat().st_mtime_ns, before)

    def test_stored_archive_is_deterministic_despite_source_times_and_modes(self):
        for path in self.source.rglob("*"):
            if path.is_file():
                os.utime(path, (1700000000, 1700000000))
                path.chmod(0o600)
        second = self.root / "second"
        other = archive_bundle.archive_bundle(self.source, second, self.manifest_sha)
        self.assertEqual(other, self.lock)
        self.assertEqual((second / self.archive.name).read_bytes(), self.archive.read_bytes())

    def test_wrong_outer_bytes_are_rejected_before_extraction(self):
        changed = self.root / "wrong.zip"
        raw = bytearray(self.archive.read_bytes())
        raw[100] ^= 1
        changed.write_bytes(raw)
        self.assert_rejected(changed)

    def test_truncated_and_oversized_outer_bytes_are_rejected(self):
        for index, raw in enumerate((self.archive.read_bytes()[:-1], self.archive.read_bytes() + b"x")):
            path = self.root / (str(index) + ".zip")
            path.write_bytes(raw)
            self.assert_rejected(path)

    def test_inner_payload_pin_is_checked_after_outer_pin(self):
        def change(entries):
            return [(info, b"X" * len(raw) if info.filename == "notices/LICENSE.txt" else raw) for info, raw in entries]
        archive, lock = self.mutated_zip(change)
        self.assert_rejected(archive, lock)

    def test_inner_manifest_pin_is_checked_after_outer_pin(self):
        def change(entries):
            return [(info, raw.replace(b'"1.1.0"', b'"1.1.1"') if info.filename == "manifest.json" else raw)
                    for info, raw in entries]
        archive, lock = self.mutated_zip(change)
        self.assert_rejected(archive, lock)

    def test_duplicate_members_are_rejected(self):
        archive, lock = self.mutated_zip(lambda entries: entries + [entries[0]])
        self.assert_rejected(archive, lock)

    def test_unsafe_paths_are_rejected_without_writing_outside_cache(self):
        for bad in ("../escape", "/escape", "include/../../escape", "include\\escape", "./escape", "a//b"):
            def change(entries):
                info, raw = entries[0]
                info.filename = info.orig_filename = bad
                return [(info, raw), *entries[1:]]
            archive, lock = self.mutated_zip(change)
            self.assert_rejected(archive, lock)
            self.assertFalse((self.root / "escape").exists())

    def test_zip_symlink_entry_is_rejected(self):
        def change(entries):
            info, raw = entries[0]
            info.external_attr = (stat.S_IFLNK | 0o777) << 16
            return [(info, raw), *entries[1:]]
        archive, lock = self.mutated_zip(change)
        self.assert_rejected(archive, lock)

    def test_zip_tails_and_prefixes_are_rejected_even_with_updated_outer_pin(self):
        for prefix, suffix in ((b"", b"tail"), (b"prefix", b"")):
            archive, lock = self.mutated_zip(prefix=prefix, suffix=suffix)
            self.assert_rejected(archive, lock)

    def test_local_header_name_disagreement_is_rejected(self):
        raw = bytearray(self.archive.read_bytes())
        raw[30] = ord("z")
        archive = self.root / "local-header.zip"
        archive.write_bytes(raw)
        lock = copy.deepcopy(self.lock)
        lock["archive"].update(bundle.pin(raw))
        lock_path = self.root / "local-header-lock.json"
        write_json(lock_path, lock)
        self.assert_rejected(archive, lock_path)

    def test_missing_member_and_unexpected_member_are_rejected(self):
        for transform in (lambda entries: entries[1:],
                          lambda entries: entries + [(zipfile.ZipInfo("unexpected", bundle.TIMESTAMP), b"extra")]):
            archive, lock = self.mutated_zip(transform)
            self.assert_rejected(archive, lock)

    def test_existing_invalid_cache_is_never_overwritten(self):
        self.destination.mkdir(parents=True)
        marker = self.destination / "keep-me"
        marker.write_bytes(b"existing user bytes")
        with self.assertRaises(bundle.PreparationError):
            self.prepare()
        self.assertEqual(marker.read_bytes(), b"existing user bytes")

    def test_modified_cached_file_is_not_silently_repaired(self):
        self.prepare()
        path = self.destination / "notices/LICENSE.txt"
        path.write_bytes(b"changed")
        with self.assertRaises(bundle.PreparationError):
            self.prepare()
        self.assertEqual(path.read_bytes(), b"changed")

    def test_unexpected_empty_cache_directory_is_rejected(self):
        self.prepare()
        (self.destination / "unexpected").mkdir()
        with self.assertRaises(bundle.PreparationError):
            self.prepare()

    def test_symlink_archive_destination_and_parent_are_rejected(self):
        link = self.root / "archive-link.zip"
        link.symlink_to(self.archive)
        self.assert_rejected(link)
        real = self.root / "real"
        real.mkdir()
        self.destination.parent.mkdir(exist_ok=True)
        self.destination.symlink_to(real, target_is_directory=True)
        with self.assertRaises(bundle.PreparationError):
            self.prepare()
        self.destination.unlink()
        self.destination.parent.rmdir()
        self.destination.parent.symlink_to(real, target_is_directory=True)
        with self.assertRaises(bundle.PreparationError):
            self.prepare()
        self.assertEqual(list(real.iterdir()), [])

    def test_atomic_install_refuses_a_racing_destination(self):
        original = bundle.install_no_replace
        def race(source, destination):
            destination.mkdir()
            (destination / "keep-me").write_bytes(b"racing bytes")
            return original(source, destination)
        with patch.object(bundle, "install_no_replace", side_effect=race):
            with self.assertRaises(bundle.PreparationError):
                self.prepare()
        self.assertEqual((self.destination / "keep-me").read_bytes(), b"racing bytes")
        self.assertEqual([path.name for path in self.destination.parent.iterdir()], [bundle.IDENTITY])

    def test_same_verified_racing_install_is_accepted_without_replacement(self):
        original = bundle.install_no_replace
        def race(source, destination):
            import shutil
            shutil.copytree(source, destination)
            return original(source, destination)
        with patch.object(bundle, "install_no_replace", side_effect=race):
            self.assertEqual(self.prepare(), "already_prepared")

    def test_lock_bounds_paths_and_origin_are_validated(self):
        variants = []
        bad = copy.deepcopy(self.lock); bad["url"] = self.lock["url"].replace("https:", "http:"); variants.append(bad)
        bad = copy.deepcopy(self.lock); bad["members"][0]["path"] = "../escape"; variants.append(bad)
        bad = copy.deepcopy(self.lock); bad["members"][0]["sizeBytes"] = bundle.MAX_MEMBER + 1; variants.append(bad)
        bad = copy.deepcopy(self.lock); bad["archive"]["sizeBytes"] = bundle.MAX_ARCHIVE + 1; variants.append(bad)
        bad = copy.deepcopy(self.lock); bad["members"].append(bad["members"][0]); variants.append(bad)
        for index, value in enumerate(variants):
            path = self.root / ("bad-lock-" + str(index) + ".json")
            write_json(path, value)
            with self.assertRaises(bundle.PreparationError):
                bundle.load_lock(path)

    def test_duplicate_json_fields_are_rejected(self):
        with self.assertRaises(bundle.PreparationError):
            bundle.parse_json(b'{"schemaVersion":1,"schemaVersion":1}')

    def test_redirects_only_allow_https_release_asset_hosts(self):
        for url in (bundle.URL, "https://release-assets.githubusercontent.com/path?public-token=fixture",
                    "https://objects.githubusercontent.com/path"):
            bundle.allowed_redirect(url)
        for url in ("http://release-assets.githubusercontent.com/path", "https://example.com/path",
                    "https://release-assets.githubusercontent.com.evil.test/path", "https://github.com/login",
                    "https://user:password@release-assets.githubusercontent.com/path",
                    "https://release-assets.githubusercontent.com:444/path", "https://release-assets.githubusercontent.com/path#fragment"):
            with self.assertRaises(bundle.PreparationError):
                bundle.allowed_redirect(url)

    def test_archiver_refuses_changed_source_and_unexpected_source_files(self):
        (self.source / "notices/LICENSE.txt").write_bytes(b"modified source")
        with self.assertRaises(bundle.PreparationError):
            archive_bundle.archive_bundle(self.source, self.root / "bad-distribution", self.manifest_sha)
        self.assertFalse((self.root / "bad-distribution").exists())

    def test_archiver_refuses_source_symlinks_and_existing_output(self):
        with self.assertRaises(bundle.PreparationError):
            archive_bundle.archive_bundle(self.source, self.distribution, self.manifest_sha)
        path = self.source / "notices/LICENSE.txt"
        path.unlink()
        path.symlink_to(self.archive)
        with self.assertRaises(bundle.PreparationError):
            archive_bundle.archive_bundle(self.source, self.root / "symlink-distribution", self.manifest_sha)

    def test_archiver_detects_source_change_during_packaging(self):
        original = bundle.verify_tree
        def mutate_after_verification(source, expected):
            original(source, expected)
            (source / "notices/LICENSE.txt").write_bytes(b"Changed after verification\r\n")
        with patch.object(bundle, "verify_tree", side_effect=mutate_after_verification):
            with self.assertRaises(bundle.PreparationError):
                archive_bundle.archive_bundle(self.source, self.root / "racing-distribution", self.manifest_sha)
        self.assertFalse((self.root / "racing-distribution").exists())


if __name__ == "__main__":
    unittest.main()
