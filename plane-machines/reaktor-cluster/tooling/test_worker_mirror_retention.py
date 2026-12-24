import contextlib
import fcntl
import io
import json
import os
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

import remote_retention
from test_remote_router import router
import worker_mirror_retention as mirrors


class WorkerMirrorRetentionTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.pool = mirrors.mirror_pool(self.root)
        self.pool.mkdir(parents=True)
        self.state = self.root / 'local-state'
        for name in ('worktrees', 'worktrees-retired'):
            (self.state / name).mkdir(parents=True)
        self.now = time.time() + 3 * 60 * 60
        clock = patch.object(mirrors.time, 'time', return_value=self.now)
        clock.start()
        self.addCleanup(clock.stop)
        self.process_check = patch.object(mirrors, 'held_mirrors', return_value=set())
        self.held = self.process_check.start()
        self.addCleanup(self.process_check.stop)

    def mirror(self, character):
        path = self.pool / (character * 64)
        project = path / 'slots/job-0/reaktor'
        project.mkdir(parents=True)
        (project / 'artifact').write_bytes(b'saved')
        return path

    def registration(self, directory, name, document=None):
        path = self.state / directory / (name + '.json')
        path.write_text(json.dumps({'roots': {'reaktor': '/fixture/reaktor'}} if document is None else document))
        return path

    def helper(self):
        def remote_python(source, action, root, arguments, **options):
            result = {'inspect': mirrors.inspect_mirrors, 'remove': mirrors.remove_mirror}[action](root, **json.loads(arguments))
            return subprocess.CompletedProcess([], 0, json.dumps(result), '')

        return SimpleNamespace(STATE=self.state, BASE_REMOTE=str(self.root), remote_python=Mock(side_effect=remote_python))

    def test_dry_run_sizes_and_real_cleanup_removes_only_archived_mirrors(self):
        retired, live, unknown = (self.mirror(character) for character in 'abc')
        for path in retired, live:
            self.registration('worktrees-retired', path.name)
        self.registration('worktrees', live.name)
        self.registration('worktrees-retired', unknown.name, {})
        protected = [self.root / '.remote-dev/slots', self.root / 'reaktor', self.root / 'tmp/launch-mirror']
        for path in protected:
            path.mkdir(parents=True)
        helper = self.helper()

        preview = remote_retention.cleanup_worker_mirrors(helper, dry_run=True)

        self.assertEqual([retired.name], [entry['name'] for entry in preview['eligible']])
        self.assertGreater(preview['eligible'][0]['allocated_bytes'], 0)
        self.assertEqual(retired.name + '.json', preview['eligible'][0]['retired_registration'])
        self.assertEqual({live.name: 'live registration', unknown.name: 'no retired registration'},
                         {entry['name']: entry['reason'] for entry in preview['kept']})
        self.assertTrue(retired.is_dir())

        result = remote_retention.cleanup_worker_mirrors(helper)

        self.assertEqual(preview['eligible'], result['removed'])
        self.assertFalse(retired.exists())
        self.assertTrue(all(path.is_dir() for path in [live, unknown, *protected]))

    def test_nested_recent_writes_job_locks_and_processes_keep_retired_mirrors(self):
        recent, locked, running = (self.mirror(character) for character in 'abc')
        (locked / 'slots/job-0/.remote-dev/gradle.lock').mkdir(parents=True)
        os.utime(recent / 'slots/job-0/reaktor/artifact', (self.now - 15, self.now - 15))
        self.held.return_value = {running.name}

        result = mirrors.inspect_mirrors(self.root, [], [path.name for path in (recent, locked, running)])

        self.assertEqual([], result['eligible'])
        self.assertEqual(['written within two hours', 'worker job lock', 'running process'],
                         [entry['reason'] for entry in result['kept']])

    def test_removal_checks_for_a_new_job_lock_or_process(self):
        path = self.mirror('a')
        entry, = mirrors.inspect_mirrors(self.root, [], [path.name])['eligible']
        self.held.side_effect = [set(), {path.name}]
        self.assertEqual('running process', mirrors.remove_mirror(self.root, entry)['reason'])
        self.held.side_effect = None
        (path / 'slots/job-0/.remote-dev/gradle.lock').mkdir(parents=True)
        self.assertEqual('worker job lock', mirrors.remove_mirror(self.root, entry)['reason'])
        self.assertTrue(path.is_dir())

    def test_removal_checks_that_the_tree_has_not_changed_since_inspection(self):
        path = self.mirror('a')
        entry, = mirrors.inspect_mirrors(self.root, [], [path.name])['eligible']
        (path / 'slots/job-0/reaktor/artifact').write_bytes(b'changed')

        self.assertEqual('changed since inspection', mirrors.remove_mirror(self.root, entry)['reason'])
        self.assertTrue(path.is_dir())

    def test_mirror_symlink_cannot_remove_its_target(self):
        outside = self.root / 'reaktor'
        outside.mkdir()
        name = 'a' * 64
        (self.pool / name).symlink_to(outside, target_is_directory=True)

        report = mirrors.inspect_mirrors(self.root, [], [name])

        self.assertEqual([], report['eligible'])
        self.assertEqual('not an owned directory on the mirror volume', report['kept'][0]['reason'])
        self.assertTrue(outside.is_dir())

    def test_registration_returning_during_inspection_saves_the_mirror(self):
        path = self.mirror('a')
        self.registration('worktrees-retired', path.name)
        helper = self.helper()
        remote_python = helper.remote_python.side_effect

        def register_during_inspection(*args, **kwargs):
            result = remote_python(*args, **kwargs)
            self.registration('worktrees', path.name)
            return result

        helper.remote_python.side_effect = register_during_inspection

        result = remote_retention.cleanup_worker_mirrors(helper)

        helper.remote_python.assert_called_once()
        self.assertEqual('registration changed since inspection', result['kept'][0]['reason'])
        self.assertEqual([], result['removed'])
        self.assertTrue(path.is_dir())

    def test_worker_slot_lock_prevents_real_cleanup_and_keeps_preview_read_only(self):
        path = self.mirror('a')
        self.registration('worktrees-retired', path.name)
        helper = self.helper()

        with (self.state / 'worker-slot-2.lock').open('w') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            self.assertEqual({'skipped': 'a worker slot is in use'}, remote_retention.cleanup_worker_mirrors(helper))
            helper.remote_python.assert_not_called()
            self.assertEqual(1, len(remote_retention.cleanup_worker_mirrors(helper, dry_run=True)['eligible']))
        self.assertTrue(path.is_dir())

    def test_lsof_and_command_paths_find_the_mirrors_they_hold(self):
        self.process_check.stop()
        opened = 'a' * 64
        argument = 'b' * 64
        other = 'c' * 64
        output = [subprocess.CompletedProcess([], 0, f'p101\nfcwd\nn{self.pool / opened}\n', ''),
                  subprocess.CompletedProcess([], 0, f'cmd "{self.pool / argument}" {self.pool / (other + "-other")}\n', '')]
        with patch.object(mirrors.subprocess, 'run', side_effect=output):
            self.assertEqual({opened, argument}, mirrors.held_mirrors(self.pool))

    def test_mirrors_only_cli_skips_all_other_cleanup(self):
        helper = router()
        command = ['remote-dev', 'cleanup', '--retired-mirrors-only', '--dry-run']
        report = {'eligible': [], 'removed': [], 'kept': []}
        with patch.object(sys, 'argv', command), contextlib.redirect_stdout(io.StringIO()) as output, \
                patch.object(remote_retention, 'require_admission'), \
                patch.object(remote_retention, 'cleanup_worker_mirrors', return_value=report) as worker, \
                patch.object(remote_retention, 'cleanup') as payloads, patch('workspace_storage.cleanup') as budgets:
            self.assertEqual(0, helper._main())

        worker.assert_called_once_with(helper, True, wait=False)
        payloads.assert_not_called()
        budgets.assert_not_called()
        self.assertEqual({'worker_mirrors': report}, json.loads(output.getvalue()))

    def test_retire_missing_worktrees_moves_only_deleted_checkouts(self):
        source = self.root / 'source-repo'
        source.mkdir()
        live_checkout = self.root / 'live-wt'
        live_checkout.mkdir()
        missing_checkout = self.root / 'deleted-wt'
        dead_name = 'd' * 64
        live_name = 'e' * 64
        dead_reg = self.registration('worktrees', dead_name, {'roots': [{'source': str(source), 'path': str(missing_checkout)}]})
        live_reg = self.registration('worktrees', live_name, {'roots': [{'source': str(source), 'path': str(live_checkout)}]})
        old = time.time() - 10_000
        os.utime(dead_reg, (old, old))
        os.utime(live_reg, (old, old))

        retired = remote_retention.retire_missing_worktrees(self.state)
        self.assertEqual([dead_name], retired)
        self.assertFalse(dead_reg.exists())
        self.assertTrue((self.state / 'worktrees-retired' / (dead_name + '.json')).is_file())
        self.assertTrue(live_reg.exists())
