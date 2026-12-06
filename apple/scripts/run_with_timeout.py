#!/usr/bin/env python3
"""Run one owned POSIX process group with a bounded wall-clock lifetime."""

import argparse
import math
import os
import signal
import subprocess
import sys
import time


SIGNALS = (signal.SIGINT, signal.SIGTERM, signal.SIGHUP)


def _duration(value):
    try:
        number = float(value)
    except (ValueError, TypeError):
        raise ValueError("Timeout must be finite, positive, and at most 1800 seconds") from None
    if not math.isfinite(number) or not 0 < number <= 1800:
        raise ValueError("Timeout must be finite, positive, and at most 1800 seconds")
    return number


def _signal_group(process, number):
    try:
        os.killpg(process.pid, number)
    except ProcessLookupError:
        pass
    except PermissionError as failure:
        # Darwin may report EPERM for a group containing only an exited leader.
        # A live leader is never considered stopped on a permission failure.
        try:
            process.wait(timeout=1.0)
        except subprocess.TimeoutExpired:
            raise failure
        print("Owned test process exited before the final group signal", file=sys.stderr)
        return False
    return True


def _terminate(process, grace):
    # This function is the sole wait owner. Never signal a leader already reaped
    # by poll(): its numeric PID/group ID could subsequently belong to another job.
    if process.poll() is not None:
        return
    if not _signal_group(process, signal.SIGTERM):
        return
    # Do not reap during grace: a terminated leader retains its PID while any
    # group descendants receive time to exit. That keeps the final group signal
    # tied to this launch rather than allowing the numeric identifier to be reused.
    time.sleep(grace)
    if not _signal_group(process, signal.SIGKILL):
        return
    process.wait(timeout=max(grace, 1.0))


def _exit_code(code):
    return 128 - code if code < 0 else code


def run(command, timeout_seconds=600, termination_grace=5, interruption=None):
    """Return the command's exit code, 124 for timeout, or 128+signal on interruption.

    The optional interruption callback supplies a deferred signal number. Signal
    handlers are installed only by main(), never by this function. The caller
    must not independently reap the owned child or change SIGCHLD to SIG_IGN.
    """
    timeout = _duration(timeout_seconds)
    if not math.isfinite(termination_grace) or not 0 <= termination_grace <= 30:
        raise ValueError("Termination grace must be between zero and 30 seconds")
    if not command or not all(isinstance(item, str) and "\x00" not in item for item in command):
        raise ValueError("A command and valid arguments are required")
    if os.name != "posix":
        raise ValueError("This runner requires POSIX process groups")
    process = None
    try:
        process = subprocess.Popen(command, start_new_session=True)
        deadline = time.monotonic() + timeout
        while True:
            interrupted = interruption() if interruption is not None else None
            if interrupted is not None:
                _terminate(process, termination_grace)
                return 128 + interrupted
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                _terminate(process, termination_grace)
                print("Apple test process exceeded its wall-clock limit", file=sys.stderr)
                return 124
            try:
                return _exit_code(process.wait(timeout=min(remaining, 0.2)))
            except subprocess.TimeoutExpired:
                continue
    except KeyboardInterrupt:
        if process is not None:
            _terminate(process, termination_grace)
        return 128 + signal.SIGINT
    except OSError as failure:
        if process is not None:
            _terminate(process, termination_grace)
            raise
        print("Could not start the requested process", file=sys.stderr)
        return 127 if isinstance(failure, FileNotFoundError) else 126
    except BaseException:
        if process is not None:
            _terminate(process, termination_grace)
        raise


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--timeout-seconds", default=600, type=_duration)
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args(argv)
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    if not command:
        parser.error("A command is required after --")
    interrupted = None

    def note_signal(number, _frame):
        # Defer handling until Popen has returned and its child is owned. Further
        # signals cannot interrupt the bounded cleanup of that process group.
        nonlocal interrupted
        if interrupted is None:
            interrupted = number

    previous = {number: signal.getsignal(number) for number in SIGNALS}
    try:
        for number in SIGNALS:
            signal.signal(number, note_signal)
        return run(command, args.timeout_seconds, interruption=lambda: interrupted)
    except (OSError, subprocess.TimeoutExpired):
        print("Could not safely stop the owned test process", file=sys.stderr)
        return 125
    finally:
        for number, handler in previous.items():
            signal.signal(number, handler)


if __name__ == "__main__":
    sys.exit(main())
