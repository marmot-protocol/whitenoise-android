#!/usr/bin/env python3
"""Bound one CI Gradle invocation, retaining diagnostics before the job timeout."""

import argparse
import ctypes
import json
import math
import os
from pathlib import Path
import re
import selectors
import signal
import subprocess
import sys
import time

TASK_HEADER_RE = re.compile(r'^> Task (:[^\s]+)(?:\s+(.*))?$')


class TaskTimingRecorder:
    """Incrementally persist Gradle task start and elapsed timings as stdout streams."""

    def __init__(self, directory):
        """Create a recorder that persists task timings inside [directory]."""
        self.path = directory / 'task-timings.json'
        self.tasks = []
        self.pending = b''

    def feed(self, chunk, now=None):
        """Consume raw stdout bytes and persist any completed Gradle task header lines."""
        timestamp = time.monotonic() if now is None else now
        self.pending += chunk
        updated = False
        while b'\n' in self.pending:
            raw_line, self.pending = self.pending.split(b'\n', 1)
            if self.observe_line(raw_line.decode('utf-8', errors='replace').rstrip('\r'), timestamp):
                updated = True
        if updated:
            try:
                self.write(timestamp, completed=False)
            except OSError:
                pass

    def observe_line(self, line, now):
        """Record one Gradle task header line if [line] marks a task transition."""
        match = TASK_HEADER_RE.match(line)
        if match is None:
            return False
        if self.tasks and self.tasks[-1]['finished_monotonic'] is None:
            previous = self.tasks[-1]
            previous['finished_monotonic'] = now
            previous['elapsed_seconds'] = round(max(0.0, now - previous['started_monotonic']), 3)
        outcome = (match.group(2) or '').strip() or None
        self.tasks.append({
            'task': match.group(1),
            'outcome': outcome,
            'started_utc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
            'started_monotonic': now,
            'finished_monotonic': None,
            'elapsed_seconds': 0.0,
        })
        return True

    def finish(self, now=None, completed=False):
        """Flush any trailing partial line and persist final elapsed timings to disk."""
        timestamp = time.monotonic() if now is None else now
        if self.pending:
            self.observe_line(self.pending.decode('utf-8', errors='replace').rstrip('\r'), timestamp)
            self.pending = b''
        if self.tasks and self.tasks[-1]['finished_monotonic'] is None:
            current = self.tasks[-1]
            current['elapsed_seconds'] = round(max(0.0, timestamp - current['started_monotonic']), 3)
            if completed:
                current['finished_monotonic'] = timestamp
        self.write(timestamp, completed=completed)

    def write(self, now, completed=False):
        """Atomically write the current task timing summary to `task-timings.json`."""
        active = None
        if not completed and self.tasks and self.tasks[-1]['finished_monotonic'] is None:
            active = self.tasks[-1]['task']
        payload = {
            'updated_utc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
            'updated_monotonic': now,
            'completed': completed,
            'active_task': active,
            'tasks': self.tasks,
        }
        tmp = self.path.with_suffix('.json.tmp')
        tmp.write_text(json.dumps(payload, indent=2) + '\n')
        tmp.replace(self.path)


def drain_stdout(stream, recorder, deadline=None):
    """Forward available non-blocking stdout bytes to sys.stdout and update [recorder]."""
    if stream is None:
        return True
    fd = stream.fileno()
    chunks = 0
    while deadline is None or (time.monotonic() < deadline and chunks < 16):
        try:
            chunk = os.read(fd, 65536)
        except BlockingIOError:
            return False
        except OSError:
            return True
        if not chunk:
            return True
        sys.stdout.buffer.write(chunk)
        sys.stdout.buffer.flush()
        recorder.feed(chunk)
        chunks += 1
    return False


def process_snapshot():
    """Read stable Linux identities without assuming descendants keep a session."""
    processes = {}
    for entry in Path('/proc').iterdir():
        if not entry.name.isdigit():
            continue
        try:
            fields = (entry / 'stat').read_text().rsplit(')', 1)[1].split()
            processes[int(entry.name)] = {
                'pid': int(entry.name), 'start': fields[19], 'ppid': int(fields[1]),
                'session': int(fields[3]), 'state': fields[0],
                'command': (entry / 'cmdline').read_bytes().replace(b'\0', b' ').decode(errors='replace'),
            }
        except (OSError, ValueError, IndexError):
            continue
    return processes


class InvocationProcesses:
    """Track only this launch's descendants, retaining identities across setsid/reparenting."""

    def __init__(self, child):
        self.child = child
        self.known = {}

    def processes(self):
        snapshot = process_snapshot()
        root = snapshot.get(self.child.pid)
        if root is not None and self.child.poll() is None:
            self.known[root['pid']] = root['start']
        # supervise requires a dedicated single-threaded process with no prior
        # children. Every adopted direct child therefore belongs to this launch,
        # even if it calls setsid, clears its environment, or execs immediately.
        for process in snapshot.values():
            if process['ppid'] == os.getpid():
                self.known[process['pid']] = process['start']
        for _ in range(len(snapshot)):
            added = False
            for process in snapshot.values():
                parent = snapshot.get(process['ppid'])
                if (parent is not None and self.known.get(parent['pid']) == parent['start']
                        and self.known.get(process['pid']) != process['start']):
                    self.known[process['pid']] = process['start']
                    added = True
            if not added:
                break
        return [process for process in snapshot.values()
                if self.known.get(process['pid']) == process['start'] and process['state'] != 'Z']

    def reap(self):
        self.child.poll()
        snapshot = process_snapshot()
        for pid, start in self.known.items():
            if pid == self.child.pid or snapshot.get(pid, {}).get('start') != start:
                continue
            try:
                os.waitpid(pid, os.WNOHANG)
            except ChildProcessError:
                pass


def signal_owned(process, invocation, signum):
    """Pin a PID before checking its invocation identity again, avoiding PID reuse."""
    try:
        descriptor = os.pidfd_open(process['pid'])
    except ProcessLookupError:
        return
    try:
        if any(p['pid'] == process['pid'] and p['start'] == process['start']
               for p in invocation.processes()):
            signal.pidfd_send_signal(descriptor, signum)
    except ProcessLookupError:
        pass
    finally:
        os.close(descriptor)


def diagnostic_worker_role(command):
    """Classify an invocation-owned JVM worker eligible for a bounded thread dump."""
    if 'org.gradle.launcher.daemon.bootstrap.GradleDaemon' in command:
        return 'Gradle daemon'
    if 'Gradle Test Executor' in command and 'GradleWorkerMain' in command:
        return 'Gradle Test Executor'
    if 'org.jetbrains.kotlin.daemon.KotlinCompileDaemon' in command.split():
        return 'Kotlin compiler daemon'
    return None


def collect_diagnostics(invocation, directory, budget=30):
    """Capture owned process metadata and bounded JVM thread dumps for Gradle, test, and Kotlin workers."""
    processes = invocation.processes()
    (directory / 'processes.json').write_text(json.dumps(processes, indent=2) + '\n')
    workers = [
        (worker, role)
        for worker in processes
        if (role := diagnostic_worker_role(worker['command'])) is not None
    ]
    end = time.monotonic() + budget
    with (directory / 'thread-dumps.txt').open('w') as output:
        if not workers:
            output.write('No invocation-owned Gradle daemon, Test Executor, or Kotlin compiler daemon observed.\n')
        for worker, role in workers:
            remaining = end - time.monotonic()
            if remaining <= 0:
                output.write('Aggregate diagnostics deadline reached.\n')
                break
            if not any(p['pid'] == worker['pid'] and p['start'] == worker['start']
                       for p in invocation.processes()):
                continue
            output.write(f"\n{role} PID {worker['pid']} start {worker['start']}\n")
            output.flush()
            capture_start = output.tell()
            try:
                subprocess.run(['jcmd', str(worker['pid']), 'Thread.print'],
                               stdout=output, stderr=subprocess.STDOUT,
                               timeout=min(5, remaining), check=False)
            except (OSError, subprocess.TimeoutExpired) as error:
                output.write(f'Bounded thread dump unavailable: {error}\n')
            if not any(p['pid'] == worker['pid'] and p['start'] == worker['start']
                       for p in invocation.processes()):
                # jcmd accepts a numeric PID. Reject even a completed dump if
                # its target identity cannot still be established afterward.
                output.seek(capture_start)
                output.truncate()
                output.write('Thread dump discarded: target identity changed or exited.\n')


def cleanup(invocation, child, grace=30):
    end = time.monotonic() + grace
    kill_end = end + 5
    while True:
        processes = invocation.processes()
        invocation.reap()  # Includes adopted zombies discovered before the live set is filtered.
        if not processes:
            break
        signum = signal.SIGKILL if time.monotonic() >= end else signal.SIGTERM
        for process in processes:
            signal_owned(process, invocation, signum)
        invocation.reap()  # Reap only known children without waiting for a hung worker.
        if signum == signal.SIGKILL and time.monotonic() >= kill_end:
            raise TimeoutError("Invocation children remained alive after bounded cleanup")
        time.sleep(0.05)
    child.wait(timeout=max(0, kill_end - time.monotonic()))
    invocation.reap()


def supervise(command, deadline, directory, diagnostic_budget=30, cleanup_grace=30):
    directory.mkdir(parents=True, exist_ok=True)
    started = time.monotonic()
    metadata = {'command': command, 'started_monotonic': started,
                'deadline_monotonic': deadline, 'source': os.environ.get('GITHUB_SHA'),
                'started_utc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())}
    interrupted = []
    libc = ctypes.CDLL(None, use_errno=True)
    previous_subreaper = ctypes.c_int()
    subreaper_set = False
    previous_handlers = {}
    recorder = None
    child_stdout = None
    selector = None
    completed_cleanly = False

    def interrupted_by(signum, _frame):
        interrupted.append(signum)

    try:
        if not math.isfinite(deadline) or deadline <= started:
            metadata['result'] = 'deadline_exhausted_before_launch'
            return 124
        if len(list(Path('/proc/self/task').iterdir())) != 1:
            raise RuntimeError('Supervisor requires a dedicated single-threaded process')
        if any(p['ppid'] == os.getpid() for p in process_snapshot().values()):
            raise RuntimeError('Supervisor cannot adopt unrelated pre-existing children')
        # Single-use Gradle daemons call setsid. Own descendants by ancestry and
        # start identity, never by their name or membership in the wrapper session.
        if libc.prctl(37, ctypes.byref(previous_subreaper), 0, 0, 0) != 0:
            raise OSError(ctypes.get_errno(), 'Cannot read child subreaper state')
        if libc.prctl(36, 1, 0, 0, 0) != 0:
            raise OSError(ctypes.get_errno(), 'Cannot retain invocation orphans')
        subreaper_set = True
        for signum in (signal.SIGINT, signal.SIGTERM):
            previous_handlers[signum] = signal.signal(signum, interrupted_by)
        recorder = TaskTimingRecorder(directory)
        child = subprocess.Popen(command, start_new_session=True, stdout=subprocess.PIPE)
        child_stdout = child.stdout
        os.set_blocking(child_stdout.fileno(), False)
        selector = selectors.DefaultSelector()
        selector.register(child_stdout, selectors.EVENT_READ)
        stdout_eof = False
        invocation = InvocationProcesses(child)

        def finish_cleanup():
            try:
                cleanup(invocation, child, cleanup_grace)
            except Exception as error:
                metadata['cleanup_error'] = str(error)
                metadata['cleanup_residual_processes'] = invocation.processes()
                raise  # Cleanup failure remains a nonzero supervisor failure.
        metadata['session'] = child.pid
        while child.poll() is None and time.monotonic() < deadline and not interrupted:
            invocation.processes()
            wait_seconds = min(0.1, max(0, deadline - time.monotonic()))
            if not stdout_eof:
                try:
                    events = selector.select(timeout=wait_seconds)
                except InterruptedError:
                    events = []
                if events and drain_stdout(child_stdout, recorder, deadline):
                    stdout_eof = True
                    selector.unregister(child_stdout)
            else:
                time.sleep(wait_seconds)
        if not stdout_eof:
            stdout_eof = drain_stdout(child_stdout, recorder, deadline)
        result = child.poll()
        if result is not None and not interrupted:
            metadata['result'] = 'completed'
            metadata['child_exit'] = result
            completed_cleanly = True
            # Also clean invocation-owned children if a wrapper exits before them.
            finish_cleanup()
            if not stdout_eof:
                drain_stdout(child_stdout, recorder)
            return result if result >= 0 else 128 - result
        metadata['result'] = 'interrupted' if interrupted else 'deadline_expired'
        try:
            collect_diagnostics(invocation, directory, diagnostic_budget)
        except OSError as error:
            metadata['diagnostic_error'] = str(error)
        finally:
            finish_cleanup()
            if not stdout_eof:
                drain_stdout(child_stdout, recorder)
        return 128 + interrupted[0] if interrupted else 124
    finally:
        if selector is not None:
            selector.close()
        if child_stdout is not None:
            child_stdout.close()
        if recorder is not None:
            try:
                recorder.finish(completed=completed_cleanly)
            except OSError as error:
                metadata.setdefault('diagnostic_error', str(error))
        if subreaper_set:
            libc.prctl(36, previous_subreaper.value, 0, 0, 0)
        for signum, handler in previous_handlers.items():
            signal.signal(signum, handler)
        metadata['finished_monotonic'] = time.monotonic()
        (directory / 'invocation.json').write_text(json.dumps(metadata, indent=2) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', nargs=argparse.REMAINDER)
    args = parser.parse_args()
    command = args.command[1:] if args.command[:1] == ['--'] else args.command
    if not command:
        parser.error('a command is required')
    try:
        deadline = float(os.environ['UNIT_TEST_DEADLINE_MONOTONIC'])
    except (KeyError, ValueError):
        parser.error('UNIT_TEST_DEADLINE_MONOTONIC must be the job-start deadline')
    return supervise(command, deadline, Path('app/build/reports/unit-test-diagnostics'))


if __name__ == '__main__':
    raise SystemExit(main())
