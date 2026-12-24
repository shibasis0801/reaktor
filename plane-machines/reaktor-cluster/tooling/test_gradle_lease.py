import contextlib
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path

import remote_build

LEASE = Path(__file__).resolve().parent / 'gradle-lease'


class GradleLeaseTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.state = Path(self.temporary.name)
        self.environment = dict(os.environ, REMOTE_DEV_STATE=str(self.state))

    def tearDown(self):
        self.temporary.cleanup()

    def lease(self, *command):
        return subprocess.run([sys.executable, str(LEASE), '--', *command], env=self.environment, capture_output=True, text=True, timeout=60)

    def test_the_command_runs_with_the_lease_and_its_exit_code_is_returned(self):
        result = self.lease('sh', '-c', 'echo ran; exit 3')
        self.assertEqual(3, result.returncode)
        self.assertEqual('ran\n', result.stdout)
        self.assertIn('holds the local Gradle lease', result.stderr)
        self.assertEqual([], [entry for entry in (self.state / 'local-gradle.line').iterdir() if not entry.name.startswith('.')])

    def test_a_command_waits_while_another_process_holds_the_lease(self):
        held = threading.Event()
        release = threading.Event()

        def holder():
            with remote_build.local_lease(self.state):
                held.set()
                release.wait(30)

        thread = threading.Thread(target=holder)
        thread.start()
        self.assertTrue(held.wait(10))
        started = time.monotonic()
        timer = threading.Timer(1.0, release.set)
        timer.start()
        result = self.lease('true')
        thread.join(10)
        self.assertEqual(0, result.returncode)
        self.assertGreaterEqual(time.monotonic() - started, 0.9)

    def test_a_gradlew_inside_runs_gradle_here_instead_of_waiting_for_the_lease_it_runs_under(self):
        result = self.lease('sh', '-c', 'echo "$REMOTE_DEV_WORKER"')
        self.assertEqual(0, result.returncode)
        self.assertEqual('1\n', result.stdout)

    def wait_until(self, predicate):
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            if result := predicate():
                return result
            time.sleep(0.01)
        self.fail('Timed out waiting for lease evidence')

    def test_background_waits_for_later_foreground_tickets_in_their_arrival_order(self):
        order = self.state / 'order'
        line = self.state / 'local-gradle.line'
        processes = []
        with contextlib.ExitStack() as children:
            with remote_build.local_lease(self.state):
                for label, flags, admission in (
                    ('export', ('--local', '--background'), 'background'),
                    ('first', (), 'foreground'),
                    ('second', (), 'foreground'),
                ):
                    child = children.enter_context(subprocess.Popen(
                        [sys.executable, str(LEASE), *flags, '--', 'sh', '-c',
                         'cat local-gradle.lock.holder.json > "$1.holder" && echo "$1" >> order', 'record', label],
                        cwd=self.state, env=self.environment, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL))
                    children.callback(child.terminate)
                    processes.append(child)
                    ticket = self.wait_until(lambda: next((path for path in line.iterdir()
                                                           if not path.name.startswith('.') and f'-{child.pid}-' in path.name), None))
                    self.assertEqual(admission, json.loads(ticket.read_text())['admission'])
                self.assertFalse(order.exists())
            for child in processes:
                self.assertEqual(0, child.wait(timeout=10))
        self.assertEqual(['first', 'second', 'export'], order.read_text().splitlines())
        self.assertEqual('background', json.loads((self.state / 'export.holder').read_text())['admission'])
        self.assertEqual('foreground', json.loads((self.state / 'first.holder').read_text())['admission'])

    def test_a_background_command_runs_when_no_foreground_waiter_exists(self):
        result = subprocess.run([sys.executable, str(LEASE), '--local', '--background', '--',
                                 'cat', 'local-gradle.lock.holder.json'], cwd=self.state, env=self.environment,
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('background', json.loads(result.stdout)['admission'])
        self.assertFalse((self.state / 'local-gradle.lock.holder.json').exists())

    def test_a_kernel_launch_and_a_shell_command_share_the_lock_and_publish_the_queue(self):
        gradle = self.state / 'gradlew'
        gradle.write_text("#!/bin/sh\nwhile [ ! -e release ]; do sleep .05; done\n")
        gradle.chmod(0o700)
        holder = self.state / 'local-gradle.lock.holder.json'
        kernel = subprocess.Popen([sys.executable, str(LEASE), '--local', '--project', 'project', '--',
                                   str(gradle), ':module:test', '--tests', 'ExampleTest', '-Psample=value'],
                                  cwd=self.state, env=dict(self.environment, DEPENDEASY_OPERATION_RUN_ID='kernel-test-run'),
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        shell = None
        try:
            self.wait_until(holder.is_file)
            data = json.loads(holder.read_text())
            self.assertEqual((kernel.pid, 'kernel', 'kernel-test-run'), (data['pid'], data['who'], data['runId']))
            self.assertEqual(str(self.state.resolve()), data['folder'])
            self.assertEqual('gradlew :module:test', data['command'])
            self.assertGreater(data['since'], 0)
            self.assertEqual(0, holder.stat().st_mode & 0o077)
            shell = subprocess.Popen([sys.executable, str(LEASE), '--', 'touch', 'finished'],
                                     cwd=self.state, env=self.environment, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            line = self.state / 'local-gradle.line'
            tickets = self.wait_until(lambda: [p for p in line.iterdir() if not p.name.startswith('.')])
            self.assertEqual('shell', json.loads(tickets[0].read_text())['who'])
            self.assertIsNone(shell.poll())
            self.assertFalse((self.state / 'finished').exists())
        finally:
            (self.state / 'release').touch()
            self.assertEqual(0, kernel.wait(timeout=10))
            if shell is not None:
                self.assertEqual(0, shell.wait(timeout=10))
        self.assertTrue((self.state / 'finished').is_file())
        self.assertFalse(holder.exists())

    def test_the_local_adapter_needs_only_the_file_lock_without_a_kernel_or_router(self):
        reply = subprocess.run([sys.executable, str(LEASE), '--local', '--', 'true'], env=self.environment,
                               capture_output=True, text=True, timeout=10)
        self.assertEqual(0, reply.returncode)
        self.assertFalse((self.state / 'config.json').exists())
        self.assertFalse((self.state / 'local-gradle.lock.holder.json').exists())
        self.assertIn('holds the local Gradle lease', reply.stderr)

    def test_lease_records_the_gradle_project_directory_instead_of_the_launcher_directory(self):
        launcher = self.state / 'launcher'
        target = self.state / 'checkout' / 'product'
        launcher.mkdir()
        target.mkdir(parents=True)
        gradle = launcher / 'gradlew'
        gradle.write_text('#!/bin/sh\nwhile [ ! -e release ]; do sleep .05; done\n')
        gradle.chmod(0o700)
        command = [sys.executable, str(LEASE), '--', './gradlew', '--project-dir', '../checkout/product', ':lib:test']
        with subprocess.Popen(command, cwd=launcher, env=self.environment, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) as process:
            try:
                holder = self.state / 'local-gradle.lock.holder.json'
                self.wait_until(holder.is_file)
                self.assertEqual(str(target.resolve()), json.loads(holder.read_text())['folder'])
            finally:
                (launcher / 'release').touch()
                self.assertEqual(0, process.wait(timeout=10))

    def test_no_command_is_a_usage_error(self):
        result = subprocess.run([sys.executable, str(LEASE)], env=self.environment, capture_output=True, text=True, timeout=30)
        self.assertEqual(2, result.returncode)


if __name__ == '__main__':
    unittest.main()
