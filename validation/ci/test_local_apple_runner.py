"""Offline provisioner tests: all GitHub calls and executable launches are fakes."""

import hashlib
import io
import json
import os
from pathlib import Path
import signal
import subprocess
import tarfile
import tempfile
import unittest
from unittest import mock

import local_apple_runner as runner


SOURCE = "a" * 40
IDENTITY = 731
TEST_TOKEN = "TEST-ONLY-REGISTRATION-INPUT"


class LocalRunnerTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.output = self.root / "build/one-job"
        self.source = mock.patch.object(runner, "source_check")
        self.source_check = self.source.start()
        self.addCleanup(self.source.stop)
        self.api_patch = mock.patch.object(runner, "api", side_effect=self.api)
        self.fake_api = self.api_patch.start()
        self.addCleanup(self.api_patch.stop)
        self.download_patch = mock.patch.object(runner, "download")
        self.download = self.download_patch.start()
        self.addCleanup(self.download_patch.stop)
        self.extract_patch = mock.patch.object(runner, "extract_runner", side_effect=lambda archive, destination, lock: destination.mkdir(mode=0o700))
        self.extract = self.extract_patch.start()
        self.addCleanup(self.extract_patch.stop)
        self.process_patch = mock.patch.object(runner, "process", side_effect=self.process)
        self.fake_process = self.process_patch.start()
        self.addCleanup(self.process_patch.stop)
        self.platform_patch = mock.patch.object(runner.sys, "platform", "darwin")
        self.platform_patch.start()
        self.addCleanup(self.platform_patch.stop)
        self.machine_patch = mock.patch.object(runner.platform, "machine", return_value="arm64")
        self.machine_patch.start()
        self.addCleanup(self.machine_patch.stop)
        self.events = []
        self.processes = []
        self.finished = False
        self.auto_unregister = True
        self.configure_code = 0
        self.listener_code = 0
        self.write_identity = True
        self.remote_name_wrong = False
        self.delete_fails = False
        self.remote_source = SOURCE

    def prepare(self):
        self.prepared = runner.prepare(self.output, SOURCE, root=self.root, parent={})
        self.plan, _ = runner.read_json(self.output / "plan.json")
        return self.prepared

    def api(self, method, route):
        self.events.append((method, route))
        prefix = "repos/" + runner.REPOSITORY
        if route == prefix:
            return 200, {"full_name": runner.REPOSITORY, "private": True, "permissions": {"admin": True}}
        if route == prefix + "/git/ref/heads/main":
            return 200, {"object": {"sha": self.remote_source}}
        if route == prefix + "/actions/runners/registration-token":
            self.assertEqual("POST", method)
            return 201, {"token": TEST_TOKEN}
        self.assertEqual(prefix + "/actions/runners/" + str(IDENTITY), route)
        if method == "DELETE":
            if self.delete_fails:
                raise runner.RunnerError("fixture-delete-failure")
            return 204, {}
        if self.finished and self.auto_unregister:
            return 404, {"message": "Not Found"}
        return 200, {"id": IDENTITY, "name": "different-runner" if self.remote_name_wrong else self.plan["runnerName"],
                     "labels": [{"name": self.plan["runnerLabel"]}]}

    def process(self, arguments, directory, environment, seconds):
        self.processes.append((list(arguments), dict(environment), seconds))
        if arguments[0] == "./config.sh":
            if self.write_identity:
                settings = {"agentId": IDENTITY, "agentName": self.plan["runnerName"], "gitHubUrl": runner.REPOSITORY_URL,
                            "ephemeral": True, "disableUpdate": True, "workFolder": str(self.output / "work")}
                runner.write_new(directory / ".runner", settings)
            (directory / ".credentials").write_text("TEST-ONLY credential-shaped fixture")
            (directory / ".credentials_rsaparams").write_text("TEST-ONLY key-shaped fixture")
            return self.configure_code
        self.assertEqual(["./bin/Runner.Listener", "run", "--once"], arguments)
        self.finished = True
        return self.listener_code

    def execute(self):
        return runner.execute(self.output / "plan.json", self.prepared["planSha256"], True, root=self.root)

    def test_prepare_is_offline_private_and_has_only_exact_source_label_without_service_or_secrets(self):
        parent = {"GH_TOKEN": "TEST-ONLY", "MAVEN_SIGNING_KEY": "TEST-ONLY", "GEMINI_API_KEY": "TEST-ONLY",
                  "GNUPGHOME": "/TEST-ONLY", "SSH_AUTH_SOCK": "/TEST-ONLY"}
        prepared = runner.prepare(self.output, SOURCE, root=self.root, parent=parent)
        plan, digest = runner.read_json(self.output / "plan.json")
        environment, _ = runner.read_json(self.output / "environment.json")
        self.assertEqual(digest, prepared["planSha256"])
        self.assertEqual("ondevice-ai-apple-" + SOURCE, plan["runnerLabel"])
        self.assertEqual([plan["runnerLabel"]], [plan["configure"][plan["configure"].index("--labels") + 1]])
        for flag in ("--ephemeral", "--no-default-labels", "--disableupdate"):
            self.assertIn(flag, plan["configure"])
        for flag in ("--token", "--replace", "--runasservice"):
            self.assertNotIn(flag, plan["configure"])
        self.assertEqual(str(self.output / "home"), environment["HOME"])
        self.assertEqual(SOURCE, environment["ONDEVICE_LOCAL_APPLE_SOURCE_SHA"])
        self.assertFalse(set(parent) & set(environment))
        for path in [self.output, self.output / "home", self.output / "work", self.output / "tmp"]:
            self.assertEqual(0, path.stat().st_mode & 0o077)
        for name in ("plan.json", "environment.json", "workdir.json"):
            self.assertEqual(0, (self.output / name).stat().st_mode & 0o077)
        self.fake_api.assert_not_called()
        self.fake_process.assert_not_called()
        self.download.assert_not_called()

    def test_prepare_refuses_existing_or_outside_build_or_symlink_output(self):
        self.prepare()
        for output in (self.output, self.root / "ordinary", self.root / "build/../ordinary"):
            with self.subTest(output=output), self.assertRaises(runner.RunnerError):
                runner.prepare(output, SOURCE, root=self.root, parent={})
        (self.root / "build/link").symlink_to(self.output, target_is_directory=True)
        with self.assertRaises(runner.RunnerError):
            runner.prepare(self.root / "build/link/child", SOURCE, root=self.root, parent={})

    def test_execution_requires_reviewed_plan_hash_and_confirmation_before_external_actions(self):
        self.prepare()
        for digest, confirmed in ((self.prepared["planSha256"], False), ("0" * 64, True), ("short", True)):
            with self.subTest(digest=digest, confirmed=confirmed), self.assertRaises(runner.RunnerError):
                runner.execute(self.output / "plan.json", digest, confirmed, root=self.root)
        self.fake_api.assert_not_called()
        self.fake_process.assert_not_called()

    def test_approved_hash_alone_cannot_override_owner_label_or_commands(self):
        self.prepare()
        original = (self.output / "plan.json").read_bytes()
        for field, value in (("repository", "someone/else"), ("runnerLabel", "self-hosted"),
                             ("configure", self.plan["configure"] + ["--replace"]), ("listen", ["arbitrary-program"])):
            with self.subTest(field=field):
                changed = {**self.plan, field: value}
                raw = runner.encoded(changed)
                (self.output / "plan.json").write_bytes(raw)
                with self.assertRaises(runner.RunnerError):
                    runner.execute(self.output / "plan.json", hashlib.sha256(raw).hexdigest(), True, root=self.root)
                (self.output / "plan.json").write_bytes(original)
        self.fake_api.assert_not_called()

    def test_environment_cannot_gain_provider_signing_or_github_secrets(self):
        self.prepare()
        environment, _ = runner.read_json(self.output / "environment.json")
        environment["MAVEN_SIGNING_KEY"] = "TEST-ONLY"
        (self.output / "environment.json").write_bytes(runner.encoded(environment))
        with self.assertRaises(runner.RunnerError):
            self.execute()
        self.fake_api.assert_not_called()

    def test_changed_source_or_wrong_host_stops_before_registration(self):
        self.prepare()
        with mock.patch.object(runner, "source_check", side_effect=runner.RunnerError("fixture-source-changed")):
            with self.assertRaises(runner.RunnerError):
                self.execute()
        with mock.patch.object(runner.platform, "machine", return_value="x86_64"):
            with self.assertRaises(runner.RunnerError):
                self.execute()
        self.fake_api.assert_not_called()

    def test_remote_main_must_match_before_download_or_registration(self):
        self.prepare()
        self.remote_source = "b" * 40
        state = self.execute()
        self.assertEqual("failed", state["status"])
        self.assertFalse(state["registrationAttempted"])
        self.download.assert_not_called()
        self.assertFalse(any(method == "POST" for method, _ in self.events))

    def test_one_job_uses_token_only_in_configuration_environment_and_auto_unregisters(self):
        self.prepare()
        state = self.execute()
        self.assertEqual("local-runner-session-ended", state["status"])
        self.assertFalse(state["ciSuccessVerified"])
        self.assertEqual("already-unregistered", state["remoteCleanup"])
        self.assertFalse(state["cleanupNeeded"])
        self.assertEqual([180, 7200], [seconds for _, _, seconds in self.processes])
        self.assertEqual(TEST_TOKEN, self.processes[0][1]["ACTIONS_RUNNER_INPUT_TOKEN"])
        self.assertNotIn("ACTIONS_RUNNER_INPUT_TOKEN", self.processes[1][1])
        self.assertTrue(all(TEST_TOKEN not in json.dumps(arguments) for arguments, _, _ in self.processes))
        for name in ("plan.json", "environment.json", "workdir.json", "registered.json", "execution-result.json"):
            self.assertNotIn(TEST_TOKEN, (self.output / name).read_text())
        self.assertFalse((self.output / "runner/.credentials").exists())
        self.assertFalse((self.output / "runner/.credentials_rsaparams").exists())
        self.assertEqual([], [route for method, route in self.events if method == "DELETE"])

    def test_fallback_deletes_only_the_recorded_owned_id(self):
        self.prepare()
        self.auto_unregister = False
        state = self.execute()
        self.assertEqual("deleted-exact-owned-id", state["remoteCleanup"])
        self.assertEqual(["repos/" + runner.REPOSITORY + "/actions/runners/" + str(IDENTITY)],
                         [route for method, route in self.events if method == "DELETE"])

    def test_private_runner_home_and_work_are_removed_without_following_links_into_user_projects(self):
        self.prepare()
        project = self.root / "normal-user-project"
        project.mkdir()
        (project / "retained.txt").write_text("User data retained")
        (self.output / "work/project-alias").symlink_to(project, target_is_directory=True)
        state = self.execute()
        self.assertTrue(state["privateDirectoriesRemoved"])
        for name in ("runner", "home", "tmp", "work", "gradle", "konan"):
            self.assertFalse((self.output / name).exists())
        self.assertEqual("User data retained", (project / "retained.txt").read_text())
        self.assertTrue((self.output / "plan.json").is_file())
        self.assertTrue((self.output / "execution-result.json").is_file())

    def test_sigterm_interrupt_cleans_owned_registration_and_restores_signal_handlers(self):
        self.prepare()
        self.auto_unregister = False
        installed = {}
        def set_handler(number, handler):
            installed[number] = handler
        def interrupt_listener(arguments, directory, environment, seconds):
            if arguments[0] == "./config.sh":
                return self.process(arguments, directory, environment, seconds)
            installed[signal.SIGTERM](signal.SIGTERM, None)
        with mock.patch.object(runner.signal, "getsignal", return_value=signal.SIG_DFL), \
                mock.patch.object(runner.signal, "signal", side_effect=set_handler) as signals, \
                mock.patch.object(runner, "process", side_effect=interrupt_listener):
            state = self.execute()
        self.assertEqual("failed", state["status"])
        self.assertEqual("deleted-exact-owned-id", state["remoteCleanup"])
        self.assertTrue(state["privateDirectoriesRemoved"])
        self.assertFalse(state["cleanupNeeded"])
        self.assertEqual({signal.SIGINT, signal.SIGTERM, signal.SIGHUP}, set(installed))
        self.assertTrue(all(handler == signal.SIG_DFL for handler in installed.values()))
        self.assertEqual(6, signals.call_count)

    def test_first_interrupt_during_cleanup_is_deferred_until_owned_identity_and_wipe_finish(self):
        self.prepare()
        self.configure_code = 17
        self.auto_unregister = False
        installed = {}
        original_identity = runner.registered_identity
        def set_handler(number, handler):
            installed[number] = handler
        def interrupted_identity(directory, plan):
            installed[signal.SIGTERM](signal.SIGTERM, None)
            return original_identity(directory, plan)
        with mock.patch.object(runner.signal, "getsignal", return_value=signal.SIG_DFL), \
                mock.patch.object(runner.signal, "signal", side_effect=set_handler), \
                mock.patch.object(runner, "registered_identity", side_effect=interrupted_identity):
            state = self.execute()
        self.assertEqual("failed", state["status"])
        self.assertEqual(IDENTITY, state["registeredRunnerId"])
        self.assertEqual("deleted-exact-owned-id", state["remoteCleanup"])
        self.assertTrue(state["privateDirectoriesRemoved"])
        self.assertFalse(state["cleanupNeeded"])
        self.assertTrue(all(handler == signal.SIG_DFL for handler in installed.values()))

    def test_failed_configuration_with_confirmed_identity_is_cleaned_without_listener_start(self):
        self.prepare()
        self.configure_code = 17
        state = self.execute()
        self.assertEqual("failed", state["status"])
        self.assertTrue(state["registrationAttempted"])
        self.assertFalse(state["runnerLaunched"])
        self.assertEqual("deleted-exact-owned-id", state["remoteCleanup"])
        self.assertFalse(state["cleanupNeeded"])
        self.assertEqual(1, len(self.processes))

    def test_unknown_registration_identity_is_reported_without_deleting_any_runner(self):
        self.prepare()
        self.configure_code = 17
        self.write_identity = False
        state = self.execute()
        self.assertEqual("failed", state["status"])
        self.assertTrue(state["registrationAttempted"])
        self.assertEqual("unknown-registration-state", state["remoteCleanup"])
        self.assertTrue(state["cleanupNeeded"])
        self.assertEqual([], [route for method, route in self.events if method == "DELETE"])

    def test_remote_identity_mismatch_never_starts_listener_or_deletes_someone_else(self):
        self.prepare()
        self.remote_name_wrong = True
        state = self.execute()
        self.assertEqual("failed", state["status"])
        self.assertEqual("failed-owned-id-cleanup", state["remoteCleanup"])
        self.assertTrue(state["cleanupNeeded"])
        self.assertEqual(1, len(self.processes))
        self.assertEqual([], [route for method, route in self.events if method == "DELETE"])

    def test_listener_failure_and_delete_failure_do_not_claim_ci_or_cleanup_success(self):
        self.prepare()
        self.listener_code = 23
        self.auto_unregister = False
        self.delete_fails = True
        state = self.execute()
        self.assertEqual("failed", state["status"])
        self.assertEqual(23, state["listenerExitCode"])
        self.assertEqual("failed-owned-id-cleanup", state["remoteCleanup"])
        self.assertTrue(state["cleanupNeeded"])
        self.assertTrue(state["localCredentialFilesRemoved"])
        self.assertFalse(state["ciSuccessVerified"])

    def test_a_prepared_profile_cannot_be_executed_twice(self):
        self.prepare()
        self.execute()
        count = len(self.events)
        with self.assertRaises(FileExistsError):
            self.execute()
        self.assertEqual(count, len(self.events))


class RunnerArchiveTests(unittest.TestCase):
    def archive(self, root, escape=False):
        archive = root / "fixture.tar.gz"
        with tarfile.open(archive, "w:gz") as target:
            for name in ("config.sh", "bin/Runner.Listener"):
                content = b"TEST ONLY: never execute this fixture\n"
                info = tarfile.TarInfo(name)
                info.mode, info.size = 0o755, len(content)
                target.addfile(info, io.BytesIO(content))
            link = tarfile.TarInfo("bin/internal-link")
            link.type = tarfile.SYMTYPE
            link.linkname = "../../outside" if escape else "Runner.Listener"
            target.addfile(link)
        raw = archive.read_bytes()
        return archive, {"sizeBytes": len(raw), "sha256": hashlib.sha256(raw).hexdigest()}

    def test_pinned_primary_release_metadata(self):
        lock, _ = runner.load_lock()
        self.assertEqual("2.338.2", lock["version"])
        self.assertEqual(128748638, lock["sizeBytes"])
        self.assertEqual("25a065af409ffa317ab4d5a3b614dd15fc9c40f2172bc1b35a1b1258e919a388", lock["sha256"])
        self.assertEqual("https://github.com/actions/runner/releases/download/v2.338.2/actions-runner-osx-arm64-2.338.2.tar.gz", lock["url"])

    def test_verified_fixture_archive_preserves_safe_internal_links_without_execution(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            archive, lock = self.archive(root)
            with mock.patch.object(runner.subprocess, "Popen", side_effect=AssertionError("No fixture execution")):
                runner.extract_runner(archive, root / "runner", lock)
            self.assertTrue((root / "runner/bin/internal-link").is_symlink())

    def test_wrong_archive_hash_is_rejected_before_extraction(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            archive, lock = self.archive(root)
            with self.assertRaises(runner.RunnerError):
                runner.extract_runner(archive, root / "runner", {**lock, "sha256": "0" * 64})
            self.assertFalse((root / "runner").exists())

    def test_archive_link_cannot_escape_owned_directory(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            archive, lock = self.archive(root, escape=True)
            with self.assertRaises(tarfile.FilterError):
                runner.extract_runner(archive, root / "runner", lock)
            self.assertFalse((root / "outside").exists())

    def test_download_is_bounded_with_a_fake_response(self):
        with tempfile.TemporaryDirectory() as temporary:
            destination = Path(temporary) / "archive"
            with mock.patch.object(runner.urllib.request, "urlopen", return_value=io.BytesIO(b"oversize")):
                with self.assertRaises(runner.RunnerError):
                    runner.download({"url": "https://example.invalid/fixture", "sizeBytes": 3}, destination)


class RunnerProcessTests(unittest.TestCase):
    def test_source_check_requires_full_sha_before_readonly_git_commands(self):
        with mock.patch.object(runner.subprocess, "run") as command:
            with self.assertRaises(runner.RunnerError):
                runner.source_check(Path("/fixture"), "main")
        command.assert_not_called()
        clean = [subprocess.CompletedProcess([], 0, SOURCE.encode() + b"\n"), subprocess.CompletedProcess([], 0, b"")]
        with mock.patch.object(runner.subprocess, "run", side_effect=clean) as command:
            runner.source_check(Path("/fixture"), SOURCE)
        self.assertEqual(2, command.call_count)
        for call in command.call_args_list:
            self.assertIn("--no-optional-locks", call.args[0])
            self.assertIn("--no-replace-objects", call.args[0])

    def test_source_check_rejects_different_head_or_dirty_checkout(self):
        for responses in ([subprocess.CompletedProcess([], 0, b"b" * 40 + b"\n")],
                          [subprocess.CompletedProcess([], 0, SOURCE.encode() + b"\n"),
                           subprocess.CompletedProcess([], 0, b" M authored-source\n")]):
            with self.subTest(responses=len(responses)), mock.patch.object(runner.subprocess, "run", side_effect=responses):
                with self.assertRaises(runner.RunnerError):
                    runner.source_check(Path("/fixture"), SOURCE)

    def test_process_adapter_uses_only_owned_session_and_private_environment(self):
        child = mock.Mock()
        child.wait.return_value = 0
        with mock.patch.object(runner.subprocess, "Popen", return_value=child) as launch:
            self.assertEqual(0, runner.process(["fixture-never-launched"], Path("/private/tmp"), {"HOME": "/private/tmp/fixture"}, 7200))
        self.assertTrue(launch.call_args.kwargs["start_new_session"])
        self.assertEqual(subprocess.DEVNULL, launch.call_args.kwargs["stdout"])
        child.wait.assert_called_once_with(timeout=7200)

    def test_timed_out_owned_process_group_is_stopped_without_signalling_other_processes(self):
        child = mock.Mock(pid=54321)
        child.wait.side_effect = [subprocess.TimeoutExpired("fixture", 1), 0]
        child.poll.return_value = None
        with mock.patch.object(runner.subprocess, "Popen", return_value=child), \
                mock.patch.object(runner.os, "killpg") as kill, mock.patch.object(runner.time, "sleep"):
            with self.assertRaises(runner.RunnerError):
                runner.process(["fixture-never-launched"], Path("/private/tmp"), {}, 1)
        self.assertEqual([mock.call(54321, signal.SIGTERM), mock.call(54321, signal.SIGKILL)], kill.call_args_list)

    def test_admin_api_adapter_does_not_forward_parent_secrets_or_write_response(self):
        response = b'HTTP/2.0 201 Created\r\ncontent-type: application/json\r\n\r\n{"token":"TEST-ONLY"}'
        completed = subprocess.CompletedProcess([], 0, response)
        with mock.patch.dict(os.environ, {"GH_TOKEN": "TEST-ONLY", "MAVEN_SIGNING_KEY": "TEST-ONLY", "GNUPGHOME": "/TEST-ONLY"}), \
                mock.patch.object(runner.subprocess, "run", return_value=completed) as call:
            status, value = runner.api("POST", "repos/" + runner.REPOSITORY + "/actions/runners/registration-token")
        self.assertEqual(201, status)
        self.assertEqual("TEST-ONLY", value["token"])
        self.assertEqual({"HOME", "PATH", "LANG", "GH_HOST", "GH_PROMPT_DISABLED"}, set(call.call_args.kwargs["env"]))
        self.assertEqual(subprocess.PIPE, call.call_args.kwargs["stdout"])


if __name__ == "__main__":
    unittest.main()
