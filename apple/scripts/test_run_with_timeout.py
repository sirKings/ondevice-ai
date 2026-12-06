"""Offline process-isolation and deadline checks; only test-created jobs are signaled."""

import contextlib
import io
import math
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

import run_with_timeout as runner


class RunnerTests(unittest.TestCase):
    def test_normal_and_failed_commands_preserve_their_exit_status(self):
        for status in (0, 23):
            with self.subTest(status=status):
                self.assertEqual(status, runner.run([sys.executable, "-c", f"raise SystemExit({status})"], 2))

    def test_signal_exit_uses_the_shell_convention(self):
        self.assertEqual(128 + signal.SIGTERM, runner.run([
            sys.executable, "-c", "import os, signal; os.kill(os.getpid(), signal.SIGTERM)"
        ], 2))

    def test_missing_executable_has_a_safe_failure_without_exposing_arguments(self):
        with contextlib.redirect_stderr(io.StringIO()) as errors:
            self.assertEqual(127, runner.run(["/nonexistent/ondevice-owned-test-command", "private-fixture"], 2))
        self.assertNotIn("private-fixture", errors.getvalue())
        self.assertNotIn("nonexistent", errors.getvalue())

    def test_timeout_terminates_a_graceful_child(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "terminated"
            code = (
                "import signal,sys,time; from pathlib import Path; "
                "signal.signal(signal.SIGTERM, lambda *_: (Path(sys.argv[1]).write_text('stopped'), sys.exit(0))); "
                "time.sleep(30)"
            )
            with contextlib.redirect_stderr(io.StringIO()) as errors:
                status = runner.run([sys.executable, "-c", code, str(marker)], 0.5, termination_grace=0.05)
            self.assertEqual(124, status)
            self.assertEqual("stopped", marker.read_text())
            self.assertIn("wall-clock limit", errors.getvalue())

    def test_timeout_escalates_when_the_owned_child_ignores_term(self):
        with tempfile.TemporaryDirectory() as directory:
            marker = Path(directory) / "pid"
            code = (
                "import os,signal,sys,time; from pathlib import Path; "
                "signal.signal(signal.SIGTERM, signal.SIG_IGN); "
                "Path(sys.argv[1]).write_text(str(os.getpid())); time.sleep(30)"
            )
            with contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(124, runner.run([sys.executable, "-c", code, str(marker)], 0.5, termination_grace=0.05))
            self.assertTrue(marker.exists())
            with self.assertRaises(ProcessLookupError):
                runner.os.kill(int(marker.read_text()), 0)

    def test_deferred_signal_cleans_up_the_created_child(self):
        for number in runner.SIGNALS:
            with self.subTest(number=number), contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(128 + number, runner.run(
                    [sys.executable, "-c", "import time; time.sleep(30)"],
                    2, termination_grace=0, interruption=lambda: number,
                ))

    def test_timeout_does_not_signal_an_independent_process_group(self):
        independent = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"], start_new_session=True)
        try:
            with contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(124, runner.run(
                    [sys.executable, "-c", "import time; time.sleep(30)"],
                    0.2, termination_grace=0.05,
                ))
            self.assertIsNone(independent.poll())
        finally:
            independent.terminate()
            independent.wait(timeout=2)

    def test_keyboard_interrupt_stops_only_the_owned_group(self):
        process = Mock(pid=987654)
        process.wait.side_effect = [KeyboardInterrupt(), -signal.SIGTERM]
        process.poll.return_value = None
        with patch.object(runner.subprocess, "Popen", return_value=process) as popen, \
                patch.object(runner.os, "killpg") as killpg:
            self.assertEqual(130, runner.run(["owned-command"], 2, termination_grace=0))
        popen.assert_called_once_with(["owned-command"], start_new_session=True)
        self.assertEqual([(987654, signal.SIGTERM), (987654, signal.SIGKILL)], [call.args for call in killpg.call_args_list])

    def test_already_reaped_leader_is_never_signaled(self):
        process = Mock(pid=987654)
        process.poll.return_value = 0
        with patch.object(runner.os, "killpg") as killpg:
            runner._terminate(process, 0)
        killpg.assert_not_called()

    def test_macos_permission_error_is_tolerated_only_after_the_leader_has_exited(self):
        process = Mock(pid=987654)
        process.poll.return_value = None
        process.wait.return_value = 0
        with patch.object(runner.os, "killpg", side_effect=[None, PermissionError()]) as killpg, \
                contextlib.redirect_stderr(io.StringIO()) as errors:
            runner._terminate(process, 0)
        self.assertEqual(2, killpg.call_count)
        process.wait.assert_called_once_with(timeout=1.0)
        self.assertIn("exited before", errors.getvalue())

    def test_permission_failure_for_a_live_leader_is_never_hidden(self):
        process = Mock(pid=987654)
        process.poll.return_value = None
        process.wait.side_effect = subprocess.TimeoutExpired("owned", 1.0)
        with patch.object(runner.os, "killpg", side_effect=PermissionError()), \
                self.assertRaises(PermissionError):
            runner._terminate(process, 0)

    def test_cli_installs_deferred_handlers_only_for_its_own_run_and_restores_them(self):
        previous = {number: signal.getsignal(number) for number in runner.SIGNALS}

        def fake_run(command, timeout_seconds, interruption):
            self.assertEqual(["owned-command", "argument"], command)
            self.assertEqual(7, timeout_seconds)
            handler = signal.getsignal(signal.SIGTERM)
            handler(signal.SIGTERM, None)
            self.assertEqual(signal.SIGTERM, interruption())
            return 143

        with patch.object(runner, "run", side_effect=fake_run):
            self.assertEqual(143, runner.main(["--timeout-seconds", "7", "--", "owned-command", "argument"]))
        self.assertEqual(previous, {number: signal.getsignal(number) for number in runner.SIGNALS})

    def test_cli_rejects_invalid_deadlines_and_missing_commands(self):
        for arguments in [[], ["--"], ["--timeout-seconds", "0", "--", "owned"],
                          ["--timeout-seconds", "nan", "--", "owned"],
                          ["--timeout-seconds", "1801", "--", "owned"]]:
            with self.subTest(arguments=arguments), contextlib.redirect_stderr(io.StringIO()):
                with self.assertRaises(SystemExit) as failure:
                    runner.main(arguments)
                self.assertEqual(2, failure.exception.code)

    def test_invalid_configuration_does_not_start_a_child(self):
        with patch.object(runner.subprocess, "Popen") as popen:
            for timeout in (0, -1, math.nan, math.inf, 1801):
                with self.assertRaises(ValueError):
                    runner.run(["owned"], timeout)
            for command in ([], ["bad\x00argument"], [None]):
                with self.assertRaises(ValueError):
                    runner.run(command)
            with self.assertRaises(ValueError):
                runner.run(["owned"], 2, termination_grace=31)
        popen.assert_not_called()


if __name__ == "__main__":
    unittest.main()
