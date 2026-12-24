import json
import ast
import fcntl
import os
import subprocess
import tempfile
from pathlib import Path
from types import SimpleNamespace
import unittest
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import patch

import remote_build as build


class FrozenBuildTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name).resolve()
        project = self.root / 'fixture'
        project.mkdir()
        subprocess.run(['git', 'init', '-q', str(project)], check=True)
        (project / 'source.txt').write_text('committed')
        subprocess.run(['git', '-C', str(project), 'add', '.'], check=True)
        subprocess.run(['git', '-C', str(project), '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
                        'commit', '-qm', 'fixture'], check=True)
        (project / 'source.txt').write_text('dirty')
        (project / 'untracked.txt').write_text('untracked')
        self.helper = SimpleNamespace(ROOT=self.root, STATE=self.root / '.state', PROJECTS=['fixture'],
            source_repositories=lambda name: [Path(name)],
            source_files=lambda name: subprocess.check_output(['git', '-C', str(self.root / name),
                'ls-files', '-z', '--cached', '--others', '--exclude-standard']).decode().strip('\0').split('\0'),
            run=lambda command: subprocess.run(command, check=True))

    def tearDown(self):
        self.temporary.cleanup()

    def test_frozen_dirty_and_untracked_sources_do_not_follow_checkout_edits(self):
        identity = build.freeze(self.helper)
        frozen = self.helper.STATE / 'snapshots' / identity / 'workspace/fixture'
        (self.root / 'fixture/source.txt').write_text('new editor content')
        self.assertEqual('dirty', (frozen / 'source.txt').read_text())
        self.assertEqual('untracked', (frozen / 'untracked.txt').read_text())
        slot = build.materialize(self.helper, identity, 'local')
        (slot / 'fixture/build').mkdir()
        (slot / 'fixture/build/cached').write_text('incremental state')
        (self.root / 'fixture/untracked.txt').unlink()
        newer = build.freeze(self.helper)
        build.materialize(self.helper, newer, 'local')
        self.assertFalse((slot / 'fixture/untracked.txt').exists())
        self.assertEqual('incremental state', (slot / 'fixture/build/cached').read_text())
        self.assertEqual('new editor content', (slot / 'fixture/source.txt').read_text())

    def test_modified_snapshot_is_rejected(self):
        identity = build.freeze(self.helper)
        source = self.helper.STATE / 'snapshots' / identity / 'workspace/fixture/source.txt'
        source.write_text('corrupted')
        with self.assertRaisesRegex(ValueError, 'source mismatch'):
            build.materialize(self.helper, identity, 'local')

    def test_editor_change_during_copy_retries_capture(self):
        copy = build.copy_source
        changed = False
        def racing_copy(source, destination):
            nonlocal changed
            result = copy(source, destination)
            if source == self.root / 'fixture/source.txt' and not changed:
                source.write_text('edited during capture')
                changed = True
            return result
        with patch.object(build, 'copy_source', racing_copy):
            identity = build.freeze(self.helper)
        manifest = json.loads((self.helper.STATE / 'snapshots' / identity / 'manifest.json').read_text())
        self.assertEqual(build.source_manifest(self.helper), manifest)

    def test_warm_materialize_skips_git_rsync_when_head_unchanged_and_tracks_stats(self):
        commands = []
        real_run = self.helper.run
        def recording_run(command):
            commands.append(command)
            return real_run(command)
        self.helper.run = recording_run
        first = build.freeze(self.helper)
        slot = build.materialize(self.helper, first, 'local')
        commands.clear()
        (self.root / 'fixture/source.txt').write_text('dirty-2')
        second = build.freeze(self.helper)
        build.materialize(self.helper, second, 'local')
        self.assertEqual([], commands)
        self.assertEqual('dirty-2', (slot / 'fixture/source.txt').read_text())
        recorded = json.loads((slot / 'source-manifest.json').read_text())
        self.assertIn('fixture/source.txt', recorded['file_stats'])

    def test_stat_digest_cache_reuses_sha256_and_detects_edits(self):
        target = self.root / 'fixture/source.txt'
        with build._StatDigestCache(self.helper.STATE) as cache:
            first = build.file_identity(target, cache)
            self.assertEqual(first, build.file_identity(target, cache))
        self.assertTrue((self.helper.STATE / 'file-digest-cache.sqlite3').is_file())
        target.write_text('mutated-for-cache-test')
        with build._StatDigestCache(self.helper.STATE) as cache:
            second = build.file_identity(target, cache)
        self.assertNotEqual(first, second)


class LocalLeaseLineTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.state = Path(self.temporary.name)

    def tearDown(self):
        self.temporary.cleanup()

    def test_a_waiter_that_polls_keeps_its_turn_before_later_blocking_waiters(self):
        order, holding = [], threading.Event()
        def blocking():
            with build.local_lease(self.state, wait=0.01):
                order.append('blocking')
        with build.place_in_line(self.state) as poller, (self.state / 'local-gradle.lock').open('a') as current:
            fcntl.flock(current, fcntl.LOCK_EX)
            waiter = threading.Thread(target=blocking)
            waiter.start()
            time.sleep(0.1)
            fcntl.flock(current, fcntl.LOCK_UN)
            time.sleep(0.1)
            self.assertEqual([], order, 'the later blocking waiter does not overtake the poller')
            self.assertTrue(build.first_in_line(poller))
            with (self.state / 'local-gradle.lock').open('a') as mine:
                self.assertTrue(build.try_lock(mine))
                order.append('poller')
                poller.unlink()
        waiter.join(5)
        self.assertEqual(['poller', 'blocking'], order)

    def test_a_poller_that_stands_aside_lets_later_waiters_through(self):
        with build.place_in_line(self.state) as poller:
            build.stand_aside(poller, True)
            with build.local_lease(self.state, wait=0.01):
                self.assertEqual('aside', poller.read_text())
            build.stand_aside(poller, False)
            with build.place_in_line(self.state) as later:
                self.assertFalse(build.first_in_line(later))
                self.assertTrue(build.first_in_line(poller))

    def test_the_ticket_of_a_waiter_that_exited_is_removed(self):
        line = self.state / 'local-gradle.line'
        line.mkdir()
        (line / '00000000000000000001-1-dead').write_text('')
        with build.place_in_line(self.state) as mine:
            self.assertTrue(build.first_in_line(mine))
        self.assertEqual([], [p.name for p in line.iterdir() if not p.name.startswith('.')])


class PublicationLeaseTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        root = Path(temporary.name).resolve()
        self.state = root / 'state'
        self.a = root / 'checkout'
        self.b = root / 'checkout-other'
        self.product = self.a / 'product'
        self.product.mkdir(parents=True)
        self.b.mkdir()
        self.details = {'folder': str(self.product), 'runId': 'local-run'}

    def publication(self, checkout, on_wait, **options):
        return build.publication_lease(self.state, checkout, 'worker-run', on_wait, wait=0.01, **options)

    def unexpected_wait(self, lease, holder):
        self.fail(f'Unexpected wait for {lease}: {holder}')

    def test_publication_bypasses_an_unrelated_holder_and_its_older_waiter(self):
        with build.local_lease(self.state, details=self.details) as release, \
             build.place_in_line(self.state, self.details) as older:
            with self.publication(self.b, self.unexpected_wait):
                older.unlink()
                with build.place_in_line(self.state, {'folder': str(self.b)}) as later:
                    release()
                    self.assertFalse(build.first_in_line(later))

    def assert_waits_for(self, checkout, details, **options):
        waiting, published = threading.Event(), threading.Event()
        waits = []

        def on_wait(lease, holder):
            waits.append((lease, holder))
            waiting.set()

        def publish():
            with self.publication(checkout, on_wait, **options):
                published.set()

        with ThreadPoolExecutor(max_workers=1) as pool:
            with build.local_lease(self.state, details=details):
                future = pool.submit(publish)
                self.assertTrue(waiting.wait(5))
                self.assertFalse(published.is_set())
                self.assertEqual('local Gradle lease', waits[0][0])
                for key, value in details.items():
                    self.assertEqual(value, waits[0][1][key])
            future.result(timeout=5)
        self.assertTrue(published.is_set())

    def test_publication_waits_for_a_build_in_the_same_checkout_via_a_symlink(self):
        alias = self.a.with_name('alias')
        alias.symlink_to(self.a, target_is_directory=True)
        self.assert_waits_for(self.a, dict(self.details, folder=str(alias / 'product')))

    def test_publication_waits_for_a_legacy_holder_without_a_folder(self):
        self.assert_waits_for(self.b, {'runId': 'legacy-run'})

    def test_publication_for_an_external_output_uses_the_global_lease(self):
        self.assert_waits_for(self.b, self.details, exclusive=True)

    def test_cross_checkout_publication_waits_for_an_active_bypassing_publication(self):
        waiting = threading.Event()

        def publish_outside():
            def on_wait(lease, holder):
                self.assertEqual('cross-checkout publication lease', lease)
                waiting.set()

            with self.publication(self.a, on_wait, exclusive=True):
                pass

        with ThreadPoolExecutor(max_workers=1) as pool:
            with build.local_lease(self.state, details=self.details), self.publication(self.b, self.unexpected_wait):
                future = pool.submit(publish_outside)
                self.assertTrue(waiting.wait(5))
                self.assertFalse(future.done())
            future.result(timeout=5)

    def test_waiting_publication_precedes_a_later_local_gradle_run(self):
        waiting, publishing, copied = (threading.Event() for _ in range(3))
        order = []

        def publish():
            with self.publication(self.a, lambda *_: waiting.set()):
                order.append('publish')
                publishing.set()
                self.assertTrue(copied.wait(5))

        def build_later(ticket):
            with build.local_lease(self.state, ticket=ticket, wait=0.01):
                order.append('local')

        with ThreadPoolExecutor(max_workers=2) as pool:
            with build.local_lease(self.state, details=self.details) as release:
                worker = pool.submit(publish)
                self.assertTrue(waiting.wait(5))
                with build.place_in_line(self.state, self.details) as ticket:
                    local = pool.submit(build_later, ticket)
                    release()
                    try:
                        self.assertTrue(publishing.wait(5))
                        self.assertFalse(local.done())
                        self.assertFalse(build.first_in_line(ticket))
                    finally:
                        copied.set()
                    worker.result(timeout=5)
                    local.result(timeout=5)
        self.assertEqual(['publish', 'local'], order)

    def test_publications_serialize_only_when_their_checkouts_match(self):
        waiting = threading.Event()

        def publish():
            with self.publication(self.b, on_wait):
                pass

        def on_wait(lease, holder):
            self.assertEqual('checkout publication lease', lease)
            self.assertEqual('worker-run', holder.get('runId'))
            self.assertEqual(str(self.b), holder.get('folder'))
            waiting.set()

        third = self.b.with_name('third')
        third.mkdir()
        with ThreadPoolExecutor(max_workers=1) as pool:
            with build.local_lease(self.state, details=self.details), \
                 self.publication(self.b, self.unexpected_wait):
                same = pool.submit(publish)
                self.assertTrue(waiting.wait(5))
                with self.publication(third, self.unexpected_wait):
                    self.assertFalse(same.done())
            same.result(timeout=5)

    def test_a_legacy_waiter_already_past_the_queue_can_hold_the_checkout(self):
        waiting, reconsider, saw_local = (threading.Event() for _ in range(3))
        local = {'folder': str(self.b), 'runId': 'already-admitting'}

        def on_wait(lease, holder):
            if holder.get('runId') == 'local-run':
                waiting.set()
                self.assertTrue(reconsider.wait(5))
            elif holder.get('runId') == local['runId']:
                saw_local.set()

        with ThreadPoolExecutor(max_workers=1) as pool:
            def publish():
                with self.publication(self.b, on_wait):
                    pass

            with build.local_lease(self.state, details=self.details) as release, \
                 build.place_in_line(self.state, local) as legacy, (self.state / 'local-gradle.lock').open('a') as held:
                self.assertTrue(build.first_in_line(legacy))
                result = pool.submit(publish)
                try:
                    self.assertTrue(waiting.wait(5))
                    release()
                    self.assertTrue(build.try_lock(held))
                    with build.record_gradle_hold(held, legacy, local):
                        reconsider.set()
                        self.assertTrue(saw_local.wait(5))
                        self.assertFalse(result.done())
                finally:
                    reconsider.set()
            result.result(timeout=5)

    def test_stale_holder_metadata_does_not_allow_publication_to_bypass_the_lock(self):
        waiting = threading.Event()
        self.state.mkdir()
        path = self.state / 'local-gradle.lock'
        build.holder_path(path).write_text(json.dumps(dict(self.details, pid=os.getpid(), since=1)))

        def publish():
            with self.publication(self.b, lambda *_: waiting.set()):
                pass

        with ThreadPoolExecutor(max_workers=1) as pool:
            with build.lease(path):
                result = pool.submit(publish)
                self.assertTrue(waiting.wait(5))
                self.assertFalse(result.done())
            result.result(timeout=5)


class ExecutorReceiptTest(unittest.TestCase):
    def test_local_disk_admission_rejects_before_materialization(self):
        helper = SimpleNamespace(STATE=Path('/fixture'), CONFIG={})
        with patch.object(build.shutil, 'disk_usage', return_value=SimpleNamespace(free=512 * 1048576)):
            with self.assertRaisesRegex(ValueError, 'Insufficient local disk headroom'):
                build.disk_admission(helper, 'local')
        with patch.object(build.shutil, 'disk_usage', return_value=SimpleNamespace(free=2048 * 1048576)):
            self.assertEqual(1024 * 1048576, build.disk_admission(helper, 'local')['minimumFreeBytes'])

    def test_worker_admission_checks_both_evidence_and_execution_filesystems(self):
        helper = SimpleNamespace(STATE=Path('/fixture'), REMOTE='/worker', CONFIG={'minimum_free_disk_mib': 2048},
            remote_python=lambda *a, **kw: SimpleNamespace(stdout=str(1024 * 1048576)))
        with patch.object(build.shutil, 'disk_usage', return_value=SimpleNamespace(free=4096 * 1048576)):
            with self.assertRaisesRegex(ValueError, 'Insufficient worker disk headroom'):
                build.disk_admission(helper, 'worker')
            helper.remote_python = lambda *a, **kw: SimpleNamespace(stdout=str(8192 * 1048576))
            self.assertEqual(8192 * 1048576, build.disk_admission(helper, 'worker')['workerFreeBytes'])

    def test_remote_python_programs_compile_before_dispatch(self):
        tree = ast.parse(Path(build.__file__).read_text())
        programs = [node.args[0].value for node in ast.walk(tree)
                    if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)
                    and node.func.attr == 'remote_python' and node.args
                    and isinstance(node.args[0], ast.Constant)]
        self.assertGreaterEqual(len(programs), 2)
        for program in programs:
            compile(program, '<worker-program>', 'exec')



if __name__ == '__main__':
    unittest.main()
