import importlib.machinery
import importlib.util
import json
import os
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

import remote_build
from cluster_locations import workspace_root


def gradle_lease():
    loader = importlib.machinery.SourceFileLoader('gradle_lease', str(Path(__file__).resolve().parent / 'gradle-lease'))
    module = importlib.util.module_from_spec(importlib.util.spec_from_loader(loader.name, loader))
    loader.exec_module(module)
    return module


def wrapper_header(product):
    source = workspace_root(__file__) / product / 'gradlew'
    return source.read_text().split('\nfi\n', 1)[0] + '\nfi\n'


class BuildAdmissionTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.state = self.root / 'state'
        self.adapter = Path(__file__).resolve().parent / 'gradle-lease'
        self.environment = dict(os.environ, REMOTE_DEV_STATE=str(self.state),
                                DEPENDEASY_OPERATION_RUN_ID='admission-test')
        self.children = []

    def tearDown(self):
        for child in self.children:
            if child.poll() is None:
                child.terminate()
            try:
                child.communicate(timeout=5)
            except subprocess.TimeoutExpired:
                child.kill()
                child.communicate(timeout=5)
        self.temporary.cleanup()

    def start(self, project, command, environment=None):
        directory = self.root / project
        directory.mkdir(exist_ok=True)
        child = subprocess.Popen([sys.executable, str(self.adapter), '--auto',
                                  '--project', project, '--task', ':heavy', '--', *command],
                                 cwd=directory, env=environment or self.environment,
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        self.children.append(child)
        return child

    def tickets(self):
        line = self.state / 'local-gradle.line'
        return list(line.glob('[!.]*')) if line.exists() else []

    def wait_for(self, predicate):
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            if predicate():
                return
            time.sleep(0.02)
        self.fail('Admission condition did not become true')

    def events(self, output):
        return [json.loads(line.removeprefix('@reaktor-build '))
                for line in output.splitlines() if line.startswith('@reaktor-build ')]

    def test_independent_roots_share_the_existing_exclusive_lease(self):
        marker = self.root / 'executing'
        release = self.root / 'release'
        script = ('from pathlib import Path;import sys,time;'
                  'p=Path(sys.argv[1]);p.write_text("held");'
                  '\nwhile not Path(sys.argv[2]).exists():time.sleep(.02)\n')
        first = self.start('one', [sys.executable, '-c', script, str(marker), str(release)])
        self.wait_for(marker.exists)
        second_marker = self.root / 'second'
        second = self.start('two', [sys.executable, '-c',
                                  'from pathlib import Path;import sys;Path(sys.argv[1]).touch()', str(second_marker)])
        self.wait_for(lambda: len(self.tickets()) == 1)
        time.sleep(0.15)
        self.assertFalse(second_marker.exists())
        release.touch()
        self.assertEqual(0, first.wait(timeout=10))
        output, _ = second.communicate(timeout=10)
        self.assertEqual(0, second.returncode)
        self.assertTrue(second_marker.exists())
        self.assertEqual(['Queued', 'Admitted'], [event['phase'] for event in self.events(output)])
        self.assertEqual([], self.tickets())

    def test_queued_metadata_identifies_the_request_and_omits_raw_arguments(self):
        with remote_build.local_lease(self.state):
            child = self.start('one', ['true', '-Pprivate=not-a-task'])
            self.wait_for(lambda: len(self.tickets()) == 1)
            details = remote_build.ticket_details(self.tickets()[0])
            self.assertEqual({'project': 'one', 'tasks': [':heavy'], 'runId': 'admission-test', 'who': 'kernel', 'admission': 'foreground',
                              'folder': str((self.root / 'one').resolve()), 'command': 'gradle-lease :heavy'}, details)
            child.terminate()
            child.wait(timeout=10)

    def test_queued_cancellation_removes_only_the_callers_ticket(self):
        with remote_build.local_lease(self.state):
            first = self.start('one', ['true'])
            second = self.start('two', ['true'])
            self.wait_for(lambda: len(self.tickets()) == 2)
            second.send_signal(signal.SIGTERM)
            self.assertEqual(143, second.wait(timeout=10))
            self.wait_for(lambda: len(self.tickets()) == 1)
            self.assertEqual('one', remote_build.ticket_details(self.tickets()[0])['project'])
            self.assertIsNone(first.poll())
        self.assertEqual(0, first.wait(timeout=10))
        self.assertEqual([], self.tickets())

    def test_inherited_worker_flag_does_not_bypass_admission(self):
        marker = self.root / 'started'
        with remote_build.local_lease(self.state):
            child = self.start('one', [sys.executable, '-c',
                                     'from pathlib import Path;import sys;Path(sys.argv[1]).touch()', str(marker)],
                               dict(self.environment, REMOTE_DEV_WORKER='1'))
            self.wait_for(lambda: len(self.tickets()) == 1)
            self.assertFalse(marker.exists())
        self.assertEqual(0, child.wait(timeout=10))
        self.assertTrue(marker.exists())

    def test_metadata_survives_standing_aside_and_legacy_tickets_still_work(self):
        details = {'project': 'one', 'tasks': [':heavy'], 'runId': 'admission-test'}
        with remote_build.place_in_line(self.state, details) as ticket:
            remote_build.stand_aside(ticket, True)
            self.assertEqual(dict(details, admission='foreground', aside=True), remote_build.ticket_details(ticket))
            remote_build.stand_aside(ticket, False)
            self.assertEqual(dict(details, admission='foreground', aside=False), remote_build.ticket_details(ticket))
        with remote_build.place_in_line(self.state) as ticket:
            remote_build.stand_aside(ticket, True)
            self.assertEqual('aside', ticket.read_text())
            remote_build.stand_aside(ticket, False)
            self.assertEqual('', ticket.read_text())

    def test_dead_tickets_are_recovered_without_deleting_a_live_ticket(self):
        with remote_build.place_in_line(self.state, {'project': 'one'}) as ticket:
            stale = ticket.parent / ('0-99999999-dead')
            stale.write_text('{}')
            self.assertTrue(remote_build.first_in_line(ticket))
            self.assertFalse(stale.exists())
            self.assertTrue(ticket.exists())

    def test_untrusted_or_oversized_metadata_is_not_interpreted(self):
        ticket = self.root / 'ticket'
        for text in ('invalid', '[]', 'x' * 32769):
            ticket.write_text(text)
            self.assertEqual({}, remote_build.ticket_details(ticket))

    def test_known_routed_wrapper_delegates_without_acquiring_a_second_lease(self):
        project = self.root / 'one'
        tooling = project / 'reaktor-cluster/tooling'
        tooling.mkdir(parents=True)
        (self.state).mkdir(exist_ok=True)
        (self.state / 'config.json').write_text('{}')
        wrapper = project / 'gradlew'
        wrapper.write_text(wrapper_header('reaktor'))
        wrapper.chmod(0o700)
        router = tooling / 'remote-dev'
        router.write_text('#!/bin/sh\nprintf "routed:%s\\n" "${REMOTE_DEV_WORKER:-clear}"\n')
        router.chmod(0o700)
        (tooling / 'cluster_locations.py').write_text('import sys;sys.exit(0)\n')
        with remote_build.local_lease(self.state):
            child = self.start('one', [str(wrapper)], dict(self.environment, REMOTE_DEV_WORKER='1'))
            output, _ = child.communicate(timeout=5)
            self.assertEqual(0, child.returncode)
            self.assertEqual('routed:clear\n', output)
            self.assertEqual([], self.tickets())

    def test_routed_wrappers_find_the_cluster_tooling_in_its_plane_folder(self):
        self.state.mkdir(exist_ok=True)
        (self.state / 'config.json').write_text('{}')
        old = gradle_lease().FLAT_WRAPPER
        for product in ('reaktor', 'bestbuds', 'gymbuddy', 'manna'):
            reaktor = '' if product == 'reaktor' else '../reaktor/'
            header = wrapper_header(product)
            shebang = header.split('\n', 1)[0]
            for wrapped, folder in ((header, 'plane-machines/reaktor-cluster'),
                                    (shebang + '\n' + old.replace('@reaktor@', reaktor).split('\n', 1)[1], 'reaktor-cluster')):
                with self.subTest(product=product, folder=folder):
                    root = Path(tempfile.mkdtemp(dir=self.root))
                    project = root / product
                    project.mkdir()
                    wrapper = project / 'gradlew'
                    wrapper.write_text(wrapped)
                    wrapper.chmod(0o700)
                    tooling = project / reaktor / folder / 'tooling'
                    tooling.mkdir(parents=True)
                    router = tooling / 'remote-dev'
                    router.write_text('#!/bin/sh\nprintf "routed:%s\\n" "${REMOTE_DEV_WORKER:-clear}"\n')
                    router.chmod(0o700)
                    (tooling / 'cluster_locations.py').write_text('import sys;sys.exit(0)\n')
                    with remote_build.local_lease(self.state):
                        child = self.start(product, [str(wrapper)], dict(self.environment, REMOTE_DEV_WORKER='1', HOME=str(root / 'home')))
                        output, _ = child.communicate(timeout=5)
                        self.assertEqual(0, child.returncode)
                        self.assertEqual('routed:clear\n', output)
                        self.assertEqual([], self.tickets())

    def test_routed_wrappers_pass_over_an_unconfigured_worktree_tooling(self):
        self.state.mkdir(exist_ok=True)
        (self.state / 'config.json').write_text('{}')
        home = self.root / 'home'
        for product in ('reaktor', 'bestbuds', 'gymbuddy', 'manna'):
            with self.subTest(product=product):
                project = self.root / 'worktree' / product
                project.mkdir(parents=True)
                wrapper = project / 'gradlew'
                wrapper.write_text(wrapper_header(product))
                wrapper.chmod(0o700)
                own = project / ('' if product == 'reaktor' else '../reaktor') / 'reaktor-cluster/tooling'
                for tooling, name, code in ((own, 'worktree', 1), (home / 'dev/reaktor/reaktor-cluster/tooling', 'routed', 0)):
                    tooling.mkdir(parents=True, exist_ok=True)
                    router = tooling / 'remote-dev'
                    router.write_text(f'#!/bin/sh\nprintf "{name}:%s\\n" "${{REMOTE_DEV_WORKER:-clear}}"\n')
                    router.chmod(0o700)
                    (tooling / 'cluster_locations.py').write_text(f'import sys;sys.exit({code})\n')
                with remote_build.local_lease(self.state):
                    child = self.start(product, [str(wrapper)], dict(self.environment, REMOTE_DEV_WORKER='1', HOME=str(home)))
                    output, _ = child.communicate(timeout=5)
                    self.assertEqual(0, child.returncode)
                    self.assertEqual('routed:clear\n', output)
                    self.assertEqual([], self.tickets())

    def test_wrapper_headers_hand_the_build_to_the_first_configured_tooling_they_find(self):
        places = {'reaktor': ('reaktor-cluster', 'plane-machines/reaktor-cluster')} | {
            product: ('../reaktor/reaktor-cluster', '../reaktor/plane-machines/reaktor-cluster') for product in ('bestbuds', 'gymbuddy', 'manna')}
        environment = {key: value for key, value in os.environ.items() if key != 'REMOTE_DEV_WORKER'}
        for product, own in places.items():
            for place in own + ('home/dev/reaktor/reaktor-cluster', 'home/dev/reaktor/plane-machines/reaktor-cluster'):
                with self.subTest(product=product, place=place):
                    root = Path(tempfile.mkdtemp(dir=self.root))
                    project = root / product
                    project.mkdir()
                    wrapper = project / 'gradlew'
                    wrapper.write_text(wrapper_header(product) + 'echo direct\n')
                    tooling = (root / place if place.startswith('home/') else project / place) / 'tooling'
                    tooling.mkdir(parents=True)
                    router = tooling / 'remote-dev'
                    router.write_text('#!/bin/sh\necho "routed $*"\n')
                    router.chmod(0o700)
                    probe = tooling / 'cluster_locations.py'
                    run = lambda: subprocess.run(['sh', str(wrapper), 'help'], env=dict(environment, HOME=str(root / 'home')),
                                                 capture_output=True, text=True, timeout=10).stdout.split()
                    probe.write_text('import sys;sys.exit(0)\n')
                    routed = run()
                    self.assertEqual(['routed', 'gradle', '--project-dir'], routed[:3])
                    self.assertEqual(project.resolve(), Path(routed[3]).resolve())
                    self.assertEqual(['--', 'help'], routed[4:])
                    probe.write_text('import sys;sys.exit(1)\n')
                    self.assertEqual(['direct'], run())

    def test_wrapper_headers_pass_over_an_unconfigured_worktree_tooling(self):
        own = {'reaktor': ('reaktor-cluster', 'plane-machines/reaktor-cluster')} | {
            product: ('../reaktor/reaktor-cluster', '../reaktor/plane-machines/reaktor-cluster') for product in ('bestbuds', 'gymbuddy', 'manna')}
        environment = {key: value for key, value in os.environ.items() if key != 'REMOTE_DEV_WORKER'}
        for product, places in own.items():
            for place in places:
                for home in ('reaktor/reaktor-cluster', 'reaktor/plane-machines/reaktor-cluster'):
                    with self.subTest(product=product, place=place, home=home):
                        root = Path(tempfile.mkdtemp(dir=self.root))
                        project = root / 'worktree' / product
                        project.mkdir(parents=True)
                        wrapper = project / 'gradlew'
                        wrapper.write_text(wrapper_header(product) + 'echo direct\n')
                        probes = {}
                        for tooling, name in ((project / place / 'tooling', 'worktree'), (root / 'home/dev' / home / 'tooling', 'home')):
                            tooling.mkdir(parents=True)
                            router = tooling / 'remote-dev'
                            router.write_text(f'#!/bin/sh\necho "{name} $*"\n')
                            router.chmod(0o700)
                            probes[name] = tooling / 'cluster_locations.py'
                        run = lambda: subprocess.run(['sh', str(wrapper), 'help'], env=dict(environment, HOME=str(root / 'home')),
                                                     capture_output=True, text=True, timeout=10).stdout.split()
                        probes['worktree'].write_text('import sys;sys.exit(1)\n')
                        probes['home'].write_text('import sys;sys.exit(0)\n')
                        routed = run()
                        self.assertEqual(['home', 'gradle', '--project-dir'], routed[:3])
                        self.assertEqual(project.resolve(), Path(routed[3]).resolve())
                        self.assertEqual(['--', 'help'], routed[4:])
                        probes['worktree'].write_text('import sys;sys.exit(0)\n')
                        self.assertEqual('worktree', run()[0])

    def test_missing_or_unconfigured_router_keeps_the_existing_local_gate(self):
        header = wrapper_header('reaktor')
        self.state.mkdir(exist_ok=True)
        (self.state / 'config.json').write_text('{}')
        for scenario in ('missing', 'unconfigured'):
            project = self.root / scenario
            tooling = project / 'reaktor-cluster/tooling'
            tooling.mkdir(parents=True)
            wrapper = project / 'gradlew'
            wrapper.write_text(header + 'exit 0\n')
            wrapper.chmod(0o700)
            if scenario == 'unconfigured':
                router = tooling / 'remote-dev'
                router.write_text('#!/bin/sh\nexit 99\n')
                router.chmod(0o700)
                (tooling / 'cluster_locations.py').write_text('import sys;sys.exit(1)\n')
            with remote_build.local_lease(self.state):
                child = self.start(scenario, [str(wrapper)], dict(self.environment, HOME=str(self.root)))
                self.wait_for(lambda: len(self.tickets()) == 1)
                self.assertIsNone(child.poll())
            self.assertEqual(0, child.wait(timeout=10))
            self.assertEqual([], self.tickets())

    def test_a_router_marker_in_a_comment_does_not_bypass_the_lease(self):
        project = self.root / 'one'
        project.mkdir()
        self.state.mkdir()
        (self.state / 'config.json').write_text('{}')
        wrapper = project / 'gradlew'
        wrapper.write_text('#!/bin/sh\n# remote-dev gradle --project-dir cluster_locations.py configured\nexit 0\n')
        wrapper.chmod(0o700)
        with remote_build.local_lease(self.state):
            child = self.start('one', [str(wrapper)])
            self.wait_for(lambda: len(self.tickets()) == 1)
            self.assertIsNone(child.poll())
        self.assertEqual(0, child.wait(timeout=10))

    def test_uncorrelated_legacy_commands_keep_their_stdout(self):
        environment = dict(self.environment)
        environment.pop('DEPENDEASY_OPERATION_RUN_ID')
        child = self.start('one', [sys.executable, '-c', 'print("done")'], environment)
        output, _ = child.communicate(timeout=10)
        self.assertEqual(0, child.returncode)
        self.assertEqual('done\n', output)


if __name__ == '__main__':
    unittest.main()
