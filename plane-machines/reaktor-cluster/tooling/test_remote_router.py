import ast
import contextlib
import datetime
import hashlib
import fcntl
import importlib.machinery
import importlib.util
import io
import json
import os
import re
import resource
import shlex
import shutil
import signal
import subprocess
import sys
import time
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
import unittest
import threading
from concurrent.futures import ThreadPoolExecutor
from unittest.mock import patch


def router(fixture_states=()):
    path = Path(__file__).with_name('remote-dev')
    loader = importlib.machinery.SourceFileLoader('remote_router_fixture', str(path))
    module = importlib.util.module_from_spec(importlib.util.spec_from_loader(loader.name, loader))
    sys.modules[loader.name] = module
    read_text = Path.read_text
    def fixture_config(file, *args, **kwargs):
        if file.name == 'config.json' and file.parent.name == '.remote-dev' and file.parent not in fixture_states:
            return json.dumps({'host': 'fixture', 'remote_root': '/fixture', 'projects': [], 'worker_slots': 1})
        return read_text(file, *args, **kwargs)
    with patch.object(Path, 'read_text', fixture_config):
        loader.exec_module(module)
    return module


class SourceCaptureTest(unittest.TestCase):
    def test_registered_composite_members_are_synced_as_distinct_source_roots(self):
        from hosts_contract import composite_projects, source_roots

        with TemporaryDirectory() as temporary:
            root = Path(temporary).resolve()
            (root / '.git').mkdir()
            (root / 'settings.gradle.kts').touch()
            for name in ('product', 'tools', 'services', 'foreign'):
                (root / name).mkdir()
                (root / name / 'settings.gradle.kts').touch()
            (root / 'foreign/.git').mkdir()
            (root / 'alias').symlink_to(root / 'tools')
            (root / '.dependeasy-ownership.json').write_text(json.dumps({
                'compositeBuilds': ['product', 'tools', 'services', 'foreign', 'alias'],
            }))

            self.assertEqual(['product', 'tools', 'services'], composite_projects(root))
            self.assertEqual(['product', 'tools', 'services'], source_roots(root, ['product']))
            self.assertEqual(['foreign'], source_roots(root, ['foreign']))

    def test_only_private_builds_capture_declared_infrastructure_roots(self):
        from hosts_contract import declared_source_roots, sibling_projects
        with TemporaryDirectory() as temporary:
            workspace = Path(temporary).resolve()
            for name in ('product', 'public', 'infra/site', 'public/tools', 'foreign'):
                (workspace / name).mkdir(parents=True)
            (workspace / 'foreign/.git').mkdir()
            (workspace / 'shortcut').symlink_to(workspace / 'infra')
            for name in ('product', 'public'):
                (workspace / name / 'settings.gradle.kts').touch()
            policy = {'privateBuilds': ['product'], 'projectRoots': ['product', 'public'], 'locations': {
                'product': {'site': ['infra/site'], 'invalid': ['public/tools', 'foreign', 'shortcut/site', '../escape']},
                'public': {'site': ['infra/site']},
            }}
            (workspace / '.dependeasy-ownership.json').write_text(json.dumps(policy))
            self.assertEqual({'infra'}, declared_source_roots(workspace, 'product'))
            self.assertEqual(set(), declared_source_roots(workspace, 'product', {'product': []}))
            self.assertEqual(set(), declared_source_roots(workspace, 'public'))
            self.assertEqual({}, sibling_projects(workspace, 'product'))

    def test_gradle_sibling_projects_join_the_source_capture(self):
        import remote_build
        from hosts_contract import desktop_distributions, projected_hosts_contract, sibling_projects, source_roots
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve()
            helper.PROJECTS = ['product', 'framework']
            for name in ('product', 'framework', 'tools/core', 'tools/web'):
                directory = helper.ROOT / name
                directory.mkdir(parents=True)
                (directory / 'build.gradle.kts').touch()
            policy = {'privateBuilds': ['product'], 'projectRoots': helper.PROJECTS}
            (helper.ROOT / '.dependeasy-ownership.json').write_text(json.dumps(policy))
            (helper.ROOT / 'linked').symlink_to(helper.ROOT / 'tools/web')
            (helper.ROOT / 'product/settings.gradle.kts').write_text(
                '/*\nincludeWithPath("comment", "../site")\n*/\n'
                'includeWithPath("core", "../tools/core")\n'
                'includeWithPath("web", "../tools/web")\n'
                'includeWithPath("mobile", "subproject")\n'
                'includeWithPath("escape", "../../tools/core")\n'
                'includeWithPath("link", "../linked")\n'
            )
            self.assertEqual({'core': 'tools', 'web': 'tools'}, sibling_projects(helper.ROOT, 'product'))
            self.assertEqual(['product', 'framework', 'tools'], source_roots(helper.ROOT, helper.PROJECTS))
            self.assertEqual(['framework'], source_roots(helper.ROOT, ['framework']))
            path = '@repo/tools/core/build/compose/binaries/main/app'
            layout = {'distributionDirectories': [path], 'publicOutputs': {':core:createDistributable': [path]}}
            projected = projected_hosts_contract(helper.ROOT / 'tools', helper.ROOT / 'product', layout)
            self.assertEqual(['core/build/compose/binaries/main/app'], projected['distributionDirectories'])
            log = helper.ROOT / 'gradle.log'
            log.write_text('> Task :core:createDistributable UP-TO-DATE\n')
            observed = helper.observed_gradle_tasks(log, 0)
            tasks = helper.observed_for_project(observed, {'core': 'tools'}, 'product', 'tools', 'product')
            self.assertEqual({':core:createDistributable': ['core/build/compose/binaries/main/app']},
                             desktop_distributions(helper.ROOT / 'tools', helper.ROOT / 'product', tasks))
            self.assertEqual([], projected_hosts_contract(helper.ROOT / 'product', helper.ROOT / 'product', layout)['distributionDirectories'])
            with self.assertRaisesRegex(ValueError, 'not an owned workspace path'):
                projected_hosts_contract(helper.ROOT / 'tools', helper.ROOT / 'product',
                                         {'distributionDirectories': ['@repo/framework/build/app']})
            manifest = remote_build.source_manifest(helper)
            self.assertIn('tools/core/build.gradle.kts', manifest['files'])
            self.assertIn('tools/web/build.gradle.kts', manifest['files'])
            output = '@repo/tools/web/build/site'
            web_layout = projected_hosts_contract(helper.ROOT / 'tools', helper.ROOT / 'product',
                                                   {'publicOutputs': {':web:assembleWeb': [output]}})
            self.assertEqual({':web:assembleWeb': ['web/build/site']}, web_layout['publicOutputs'])
            self.assertEqual(['product', 'framework'], source_roots(helper.ROOT, helper.PROJECTS, {'product': []}))
            self.assertEqual(['product', 'framework'], helper.PROJECTS)

    def test_declared_local_web_outputs_stay_with_the_producer_without_blocking_copy_back(self):
        from hosts_contract import projected_hosts_contract, source_roots
        with TemporaryDirectory() as temporary:
            root = Path(temporary).resolve()
            for name in ('product', 'public', 'desktop/app', '.stash/private'):
                (root / name).mkdir(parents=True)
                (root / name / 'build.gradle.kts').touch()
            (root / 'product/settings.gradle.kts').write_text('includeWithPath("desktop", "../desktop/app")\n')
            (root / 'public/settings.gradle.kts').touch()
            (root / '.stash/link').symlink_to(root / '.stash/private')
            roles = {'web-output/client': ['.stash/site', '.stash/link'], 'scratch-output': ['.stash/private']}
            policy = {'privateBuilds': ['product'], 'projectRoots': ['product', 'public'],
                      'locations': {'product': roles, 'public': roles}}
            (root / '.dependeasy-ownership.json').write_text(json.dumps(policy))
            bundle = '@repo/.stash/site/output'
            desktop = '@repo/desktop/app/build/compose/binaries/main/app'
            layout = {'bundleDirectories': [bundle], 'distributionDirectories': [desktop],
                      'publicOutputs': {':site:bundle': [bundle], ':desktop:createDistributable': [desktop]}}
            self.assertEqual(['product', 'desktop'], source_roots(root, ['product']))
            view = projected_hosts_contract(root / 'desktop', root / 'product', layout)
            self.assertEqual([], view['bundleDirectories'])
            self.assertEqual([], view['publicOutputs'][':site:bundle'])
            self.assertEqual(['app/build/compose/binaries/main/app'], view['distributionDirectories'])
            self.assertEqual(view['distributionDirectories'], view['publicOutputs'][':desktop:createDistributable'])
            for denied in ('@repo/.stash/site-other/output', '@repo/.stash/site/../private',
                           '@repo/.stash/link/output', '@repo/.stash/private/output'):
                with self.subTest(denied=denied), self.assertRaisesRegex(ValueError, 'not an owned workspace path'):
                    projected_hosts_contract(root / 'desktop', root / 'product', {'bundleDirectories': [denied]})
            with self.assertRaisesRegex(ValueError, 'not an owned workspace path'):
                projected_hosts_contract(root / 'desktop', root / 'public', {'bundleDirectories': [bundle]})
            with self.assertRaisesRegex(ValueError, 'not an owned workspace path'):
                projected_hosts_contract(root / 'desktop', root / 'product', {'distributionDirectories': [bundle]})

    def capture(self, git):
        import remote_build
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary)
            project = helper.ROOT / 'fixture'
            paths = ['tests/reaktorDesktop/maestro/build/F-BUILD-10-deliverables.yaml',
                     'tests/reaktorDesktop/maestro/build/F-BUILD-11-status.yaml',
                     'build/generated.bin', 'modules/engine/build/classes/generated.bin',
                     'tests/reaktorDesktop/maestro/build/node_modules/generated.bin',
                     'tests/reaktorDesktop/maestro/build/build/generated.bin',
                     '.github_modules/hermes/build/generated.bin',
                     '.stash/fixture/native/hermes/build/generated.bin']
            for relative in paths:
                target = project / relative
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(relative)
            if git:
                subprocess.run(['git', 'init', '-q', str(project)], check=True)
                (project / '.git/info/exclude').write_text('build/\n')
                subprocess.run(['git', '-C', str(project), 'add', '-f', paths[0]], check=True)
            selected = helper.source_files('fixture')
            self.assertEqual(paths[:2], selected)
            capture = SimpleNamespace(ROOT=helper.ROOT, STATE=helper.ROOT / '.state', PROJECTS=['fixture'],
                                      source_files=helper.source_files, source_repositories=lambda _: [])
            identity = remote_build.freeze(capture)
            frozen = capture.STATE / 'snapshots' / identity
            manifest = json.loads((frozen / 'manifest.json').read_text())
            self.assertEqual({f'fixture/{relative}' for relative in paths[:2]}, set(manifest['files']))
            for relative in paths[:2]:
                self.assertEqual(relative, (frozen / 'workspace/fixture' / relative).read_text())

    def test_git_capture_retains_tracked_and_untracked_build_flows(self):
        self.capture(True)

    def test_non_git_capture_retains_build_flows(self):
        self.capture(False)

    def test_build_catalog_is_a_config_input_without_opening_generated_directories(self):
        import remote_build
        with TemporaryDirectory() as temporary:
            root = Path(temporary)
            catalog = root / 'config/build/catalog.json'
            catalog.parent.mkdir(parents=True)
            catalog.write_text('{}')
            generated = catalog.with_name('generated.bin')
            generated.touch()
            self.assertEqual(['config/build/catalog.json'], remote_build.root_source_files(root, {'build'}))
            self.assertEqual(1, remote_build.root_source_files(root, set()).count('config/build/catalog.json'))
            catalog.unlink()
            catalog.symlink_to(generated)
            self.assertEqual([], remote_build.root_source_files(root, {'build'}))
            catalog.parent.rename(root / 'other')
            catalog.parent.symlink_to(root / 'other')
            self.assertEqual([], remote_build.root_source_files(root, {'build'}))

    def test_private_fixture_layouts_and_retired_state_are_excluded_from_capture(self):
        import remote_build
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve()
            private = ('bestbuds/tmp/dev-auth-fixtures.dev.json',
                       'bestbuds/config/access/local/device-auth/dev-auth-fixtures.json',
                       'reaktor/ecosystem/.state/build/fixture')
            public = ('bestbuds/config/mobile.json', 'reaktor/ecosystem/README.md')
            for relative in private + public:
                path = helper.ROOT / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text('synthetic')
            alias = helper.ROOT / 'bestbuds/config/fixture-alias.json'
            alias.symlink_to(helper.ROOT / private[0])
            overlay = helper.ROOT / 'config/access/local/device-auth/another-input'
            overlay.parent.mkdir(parents=True)
            overlay.touch()
            self.assertEqual([], remote_build.root_source_files(helper.ROOT, set()))
            for use_git in (False, True):
                if use_git:
                    subprocess.run(['git', 'init', '-q', str(helper.ROOT)], check=True)
                    subprocess.run(['git', '-C', str(helper.ROOT), 'add', '--', *public], check=True)
                self.assertEqual(['config/mobile.json'], helper.source_files('bestbuds'))
                self.assertEqual(['ecosystem/README.md'], helper.source_files('reaktor'))
            helper.PROJECTS = ['bestbuds', 'reaktor']
            capture = SimpleNamespace(ROOT=helper.ROOT, PROJECTS=helper.PROJECTS,
                                      source_files=lambda name: [p.split('/', 1)[1] for p in private + public if p.startswith(name + '/')],
                                      source_repositories=lambda name: [])
            self.assertEqual(set(public), set(remote_build.source_manifest(capture)['files']))

    def test_relocated_reports_are_excluded_without_removing_record_inputs(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary)
            archives = {'product-a': 'benchmark-20261028', 'product-b': 'migration-2026-10-27'}
            for product, archive in archives.items():
                for relative in [f'records/{archive}/receipt.json', 'reports/live/receipt.json', 'records/reference/figure.png']:
                    target = helper.ROOT / product / relative
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_text(relative)
                (helper.ROOT / product / 'records/.archive-paths').write_text(f'report:{archive}\nreport:../papers\n')
            for product in archives:
                self.assertEqual(['records/.archive-paths', 'records/reference/figure.png'], helper.source_files(product))
            subprocess.run(['git', 'init', '-q', str(helper.ROOT)], check=True)
            subprocess.run(['git', '-C', str(helper.ROOT), 'add', '.'], check=True)
            for product in archives:
                self.assertEqual(['records/.archive-paths', 'records/reference/figure.png'], helper.source_files(product))


class LocalBuildReceiptTest(unittest.TestCase):
    def test_additional_local_lane_is_isolated_and_stops_admitting_when_removed(self):
        import remote_build
        helper = router()
        with TemporaryDirectory() as temporary:
            primary = Path(temporary).resolve()
            helper.ROOT = primary
            helper.STATE = primary / '.remote-dev'
            helper.STATE.mkdir()
            helper.LOCAL_SLOTS = helper.STATE / 'slots'
            slot = helper.LOCAL_SLOTS / 'local-1'
            config = helper.STATE / 'config.json'
            config.write_text('{"local_slots": 2}')
            args = [':app:jvmTest', '--tests', 'fixture.Test']
            contract = {'taskFamilies': {':app:jvmTest': 'verification', ':app:assembleWeb': 'web'}}
            def check(project, relative, arguments, *, local_slot):
                self.assertEqual(slot, helper.ROOT)
                self.assertEqual(1, local_slot)
                self.assertEqual(args, arguments)
                with (helper.STATE / 'local-slot-1.lock').open('a') as other:
                    with self.assertRaises(BlockingIOError):
                        fcntl.flock(other, fcntl.LOCK_EX | fcntl.LOCK_NB)
                config.write_text('{"local_slots": 1}')
                helper.LAST_RUN_ID = 'fixture'
                return 0
            with (helper.STATE / 'local-gradle.lock').open('a') as lock, \
                 patch.object(helper, 'read_hosts_contract', return_value=contract), \
                 patch.object(helper, 'local_capacity', return_value=(True, 'fixture capacity')), \
                 patch.object(remote_build, 'disk_admission'), patch.object(remote_build, 'freeze', return_value='snapshot'), \
                 patch.object(remote_build, 'materialize', return_value=slot) as materialize, \
                 patch.object(remote_build, 'collect_local') as collect, patch.object(helper, 'local_gradle', side_effect=check) as build:
                fcntl.flock(lock, fcntl.LOCK_EX)
                self.assertIsNone(helper.route_gradle('manna', Path('.'), [*args, '--project-dir=/tmp']))
                self.assertEqual(0, helper.route_gradle('manna', Path('.'), args))
                self.assertEqual(primary, helper.ROOT)
                self.assertIsNone(helper.route_gradle('manna', Path('.'), args))
                materialize.assert_called_once_with(helper, 'snapshot', 'local-1')
                build.assert_called_once()
                collect.assert_called_once_with(helper, slot, helper.STATE / 'artifacts/fixture', True,
                                                'verification', projects=['manna'])

    def lane_fixture(self, temporary):
        helper = router()
        helper.ROOT = Path(temporary).resolve()
        helper.STATE = helper.ROOT / '.remote-dev'
        helper.STATE.mkdir()
        helper.LOCAL_SLOTS = helper.STATE / 'slots'
        helper.PROJECTS = ['fixture']
        (helper.STATE / 'config.json').write_text('{"local_slots": 4}')
        return helper

    def test_portable_build_takes_first_free_isolated_lane(self):
        import remote_build
        for index in range(1, 4):
            with self.subTest(lane=index + 1), TemporaryDirectory() as temporary, contextlib.ExitStack() as stack:
                helper = self.lane_fixture(temporary)
                for lock in ['local-gradle', *(f'local-slot-{n}' for n in range(1, index))]:
                    stack.enter_context(remote_build.lease(helper.STATE / f'{lock}.lock'))
                slot = helper.LOCAL_SLOTS / f'local-{index}'
                contract = {'taskFamilies': {':app:jar': 'jvm'}}
                stack.enter_context(patch.object(helper, 'read_hosts_contract', return_value=contract))
                stack.enter_context(patch.object(helper, 'local_capacity', return_value=(True, 'fixture capacity')))
                stack.enter_context(patch.object(remote_build, 'disk_admission'))
                stack.enter_context(patch.object(remote_build, 'freeze', return_value='snapshot'))
                materialize = stack.enter_context(patch.object(remote_build, 'materialize', return_value=slot))
                def gradle(*args, local_slot):
                    self.assertEqual(index, local_slot)
                    self.assertEqual(slot, helper.ROOT)
                    with (helper.STATE / f'local-slot-{index}.lock').open('a') as lock:
                        self.assertFalse(remote_build.try_lock(lock))
                    return 0
                build = stack.enter_context(patch.object(helper, 'local_gradle', side_effect=gradle))
                publish = stack.enter_context(patch.object(helper, 'publish_local_build', return_value=0))
                self.assertEqual(0, helper.route_gradle('fixture', Path('.'), [':app:jar']))
                materialize.assert_called_once_with(helper, 'snapshot', f'local-{index}')
                build.assert_called_once_with('fixture', Path('.'), [':app:jar'], local_slot=index)
                self.assertEqual(('fixture', slot, 'jvm', 0), publish.call_args.args[:4])
                self.assertEqual(Path(temporary).resolve(), helper.ROOT)

    def test_portable_output_roots_are_copied_to_checkout_under_primary_lease(self):
        import remote_build
        with TemporaryDirectory() as temporary:
            helper = self.lane_fixture(temporary)
            slot = helper.LOCAL_SLOTS / 'local-1'
            project = slot / 'fixture'
            checkout = helper.ROOT / 'fixture'
            contract = {'schema': 2, 'taskFamilies': {':app:jar': 'jvm'},
                        'outputRoots': {'jvm': ['custom'], 'all': ['other']}}
            for root in (checkout, project):
                target = root / 'build/dependeasy/remote/hosts.json'
                target.parent.mkdir(parents=True)
                target.write_text(json.dumps(contract))
            (helper.STATE / 'logs').mkdir()
            with remote_build.lease(helper.STATE / 'local-gradle.lock') as primary:
                def gradle(name, relative, args, local_slot):
                    for path in ('build/custom/result.jar', 'build/other/excluded.jar'):
                        output = project / path
                        output.parent.mkdir(parents=True, exist_ok=True)
                        output.write_text('lane result')
                    log = helper.STATE / 'logs/lane.log'
                    log.write_text('> Task :app:jar\n')
                    helper.LAST_RUN_ID = 'lane'
                    (log.with_suffix('.json')).write_text(json.dumps({
                        'project': name, 'project_directory': str(project), 'log': str(log),
                        'exit_code': 0, 'run_id': 'lane', 'local_slot': local_slot}))
                    fcntl.flock(primary, fcntl.LOCK_UN)
                    return 0
                with patch.object(helper, 'local_capacity', return_value=(True, 'fixture capacity')), \
                     patch.object(remote_build, 'disk_admission'), patch.object(remote_build, 'freeze', return_value='snapshot'), \
                     patch.object(remote_build, 'materialize', return_value=slot), \
                     patch.object(helper, 'local_gradle', side_effect=gradle), \
                     patch.object(helper, 'remote_python', side_effect=AssertionError('Unexpected worker call')):
                    self.assertEqual(0, helper.route_gradle('fixture', Path('.'), [':app:jar']))
            self.assertEqual('lane result', (checkout / 'build/custom/result.jar').read_text())
            self.assertFalse((checkout / 'build/other/excluded.jar').exists())
            receipt = json.loads((helper.STATE / 'logs/lane.json').read_text())
            self.assertEqual('Finished', receipt['phase'])
            self.assertEqual('jvm', receipt['artifact_family'])
            self.assertEqual(str(helper.ROOT), receipt['workspace_root'])
            self.assertEqual(1, receipt['copied_files'])

    def test_isolated_lane_refusals_fall_through(self):
        import remote_build
        cases = (
            ('cache write', [':app:jar'], 'write', None, True, 20),
            ('request node', [':app:jar'], 'off', (Path('.'), None, {'node': {'build': 'fixture', 'project': ':app', 'name': 'jar'}}), True, 20),
            ('device', [':deviceTests:smoke'], 'off', None, True, 20),
            ('mobile', [':app:assembleRelease'], 'off', None, True, 20),
            ('worker only', [':app:workerTask'], 'off', None, True, 20),
            ('low disk', [':app:jar'], 'off', None, True, 19),
            ('low memory on lane admission', [':app:jar'], 'off', None, False, 20),
        )
        for reason, args, cache, selected, admitted, free_gib in cases:
            with self.subTest(reason=reason), TemporaryDirectory() as temporary:
                helper = self.lane_fixture(temporary)
                contract = {'taskFamilies': {':app:assembleRelease': 'android'},
                            'taskHosts': {':app:workerTask': {'execution': 'Worker'}}}
                with remote_build.lease(helper.STATE / 'local-gradle.lock'), \
                     patch.dict(os.environ, REMOTE_DEV_CACHE=cache), \
                     patch.object(helper, 'read_hosts_contract', return_value=contract), \
                     patch.object(helper, 'read_gradle_request', return_value=selected), \
                     patch.object(helper, 'local_capacity', side_effect=[(True, 'primary capacity'), (admitted, reason)]), \
                     patch.object(remote_build.shutil, 'disk_usage', return_value=SimpleNamespace(free=free_gib * 1024 ** 3)), \
                     patch.object(remote_build, 'freeze') as freeze, patch.object(helper, 'local_gradle') as local:
                    self.assertIsNone(helper.route_gradle('fixture', Path('.'), args))
                    freeze.assert_not_called()
                    local.assert_not_called()

    def test_local_lane_configuration_validation(self):
        with TemporaryDirectory() as temporary:
            helper = self.lane_fixture(temporary)
            config = helper.STATE / 'config.json'
            for count in (1, 2, 3, 4):
                config.write_text(json.dumps({'local_slots': count}))
                self.assertEqual(count, helper.local_slot_count())
            for count in (0, 5, True, 1.5, '4', None):
                config.write_text(json.dumps({'local_slots': count}))
                with self.assertRaisesRegex(ValueError, 'local_slots must be'):
                    helper.local_slot_count()
            self.assertEqual(6, helper.local_slot_max_workers())
            for workers in (0, 65, True, 6.5, '6', None):
                helper.CONFIG['local_slot_max_workers'] = workers
                with self.assertRaisesRegex(ValueError, 'local_slot_max_workers must be'):
                    helper.local_slot_max_workers()
            helper.CONFIG['local_slot_max_workers'] = 7
            self.assertEqual(7, helper.local_slot_max_workers())

    def test_isolated_disk_floor_is_configurable_and_requires_a_positive_integer(self):
        import remote_build
        with TemporaryDirectory() as temporary:
            helper = self.lane_fixture(temporary)
            contract = {'taskFamilies': {':app:jar': 'jvm'}}
            with remote_build.lease(helper.STATE / 'local-gradle.lock'), \
                 patch.object(helper, 'read_hosts_contract', return_value=contract), \
                 patch.object(helper, 'local_capacity', return_value=(True, 'fixture capacity')), \
                 patch.object(remote_build.shutil, 'disk_usage', return_value=SimpleNamespace(free=21 * 1024 ** 3)), \
                 patch.object(remote_build, 'freeze') as freeze:
                for floor in (0, -1, True, 20.5, '20', None):
                    helper.CONFIG['local_slot_min_free_disk_gib'] = floor
                    with self.assertRaisesRegex(ValueError, 'local_slot_min_free_disk_gib must be'):
                        helper.route_gradle('fixture', Path('.'), [':app:jar'])
                helper.CONFIG['local_slot_min_free_disk_gib'] = 22
                self.assertIsNone(helper.route_gradle('fixture', Path('.'), [':app:jar']))
                freeze.assert_not_called()

    def test_local_job_is_observable_while_active_and_updates_its_receipt_on_exit(self):
        import workspace_storage
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve()
            helper.STATE = helper.ROOT / '.remote-dev'
            project = helper.ROOT / 'fixture'
            project.mkdir()
            release = project / 'release'
            wrapper = project / 'gradlew'
            wrapper.write_text('#!/bin/sh\nprintf "fixture active\\n"\n'
                               f'while [ ! -f {shlex.quote(str(release))} ]; do sleep 0.02; done\nexit 7\n')
            wrapper.chmod(0o755)
            active = []

            def observe(line):
                if line.strip() != 'fixture active':
                    return
                receipts = list((helper.STATE / 'logs').glob('*.json'))
                self.assertEqual(1, len(receipts))
                receipt = json.loads(receipts[0].read_text())
                self.assertEqual('local', receipt['worker'])
                self.assertEqual([':fixture:check'], receipt['tasks'])
                self.assertEqual(str(helper.ROOT), receipt['workspace_root'])
                self.assertIsNone(receipt['exit_code'])
                self.assertNotIn('finished', receipt)
                self.assertEqual(os.getpid(), receipt['owner']['pid'])
                self.assertTrue(receipt['owner']['started'])
                self.assertTrue(workspace_storage.owner_alive(receipt, workspace_storage.process_table()))
                active.append((receipts[0], receipt))
                release.touch()

            with patch.object(workspace_storage, 'automatic'), \
                 patch.object(helper, 'cache_environment', return_value={}), \
                 contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(7, helper.local_gradle('fixture', Path('.'), ['--', ':fixture:check'], on_line=observe))
            self.assertEqual(1, len(active))
            path, initial = active[0]
            finished = json.loads(path.read_text())
            self.assertEqual(initial['run_id'], finished['run_id'])
            self.assertEqual(initial['owner'], finished['owner'])
            self.assertEqual(7, finished['exit_code'])
            self.assertTrue(finished['finished'])
            self.assertGreaterEqual(finished['execution_seconds'], 0)
            self.assertEqual([path], list(path.parent.glob('*.json')))


class DryRunTransportTest(unittest.TestCase):
    def test_artifact_reference_skips_malformed_and_incomplete_receipts(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.STATE = Path(temporary)
            (helper.STATE / 'logs').mkdir()
            receipts = {
                '01-valid': json.dumps({'artifact_family': 'metadata', 'exit_code': 0, 'finished': 'done'}),
                '02-unfinished': json.dumps({'artifact_family': 'metadata', 'exit_code': 0}),
                '03-invalid-type': '[]',
                '04-empty': '',
            }
            for name, contents in receipts.items():
                (helper.STATE / 'artifacts' / name / 'bestbuds').mkdir(parents=True)
                (helper.STATE / 'logs' / (name + '.json')).write_text(contents)
            self.assertEqual(helper.STATE / 'artifacts/01-valid/bestbuds',
                             helper.artifact_reference('bestbuds', 'current', 'metadata'))

    def test_local_admission_reserves_memory_for_interactive_work(self):
        helper = router()
        gib = 1024 ** 3
        cases = [
            (1, 2 * gib, 0, True),
            (2, 2 * gib, 0, False),
            (4, 2 * gib, 0, False),
            (1, 14 * gib, 5 * gib, False),
            (1, 9 * gib, 0, False),
            (1, 2 * gib, 2 * gib, False),
        ]
        for pressure, compressed, swap, admitted in cases:
            output = [
                'CPU usage: 10% user, 10% sys, 80% idle',
                'System-wide memory free percentage: 59%',
                f'page size of 16384 bytes\nPages occupied by compressor: {compressed // 16384}.',
                f'hw.memsize: {48 * gib}\nkern.memorystatus_vm_pressure_level: {pressure}\n'
                f'vm.swapusage: total = 6144.00M used = {swap / 1024 ** 2:.2f}M free = 0.00M',
            ]
            with self.subTest(pressure=pressure, compressed=compressed, swap=swap), \
                 patch.object(helper.subprocess, 'run', side_effect=[SimpleNamespace(stdout=value) for value in output]):
                self.assertEqual(admitted, helper.local_capacity()[0])

    def test_remote_python_streams_long_source_and_preserves_payload_and_output_modes(self):
        helper = router()
        commands = []
        def execute(command, **kwargs):
            commands.append(command)
            return subprocess.run([sys.executable, *shlex.split(command)[1:]], check=True, **kwargs)
        argument = "quoted ' value with spaces\n" * 4000
        source = '# large source\n' * 4000 + 'import sys; print(sys.argv[1])'
        with patch.object(helper, 'ssh', side_effect=execute):
            for text in (False, True):
                result = helper.remote_python(source, argument, capture_output=True, text=text)
                self.assertEqual(argument + '\n', result.stdout if text else result.stdout.decode())
                self.assertNotIn('large source', commands[-1])
                self.assertNotIn(argument, commands[-1])
            result = helper.remote_python('import sys; print(sys.argv[1]); print(sys.stdin.read())',
                                          argument, input='environment payload', capture_output=True, text=True)
            self.assertEqual(argument + '\nenvironment payload\n', result.stdout)

    def test_worker_and_workspace_activity_do_not_block_an_available_local_host(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary)
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.STATE.mkdir()
            with (helper.STATE / 'workspace.lock').open('a') as workspace, \
                 (helper.STATE / 'worker-gradle.lock').open('a') as worker:
                fcntl.flock(workspace, fcntl.LOCK_EX)
                fcntl.flock(worker, fcntl.LOCK_EX)
                with patch.object(helper, 'local_capacity', return_value=(True, 'fixture capacity')), \
                     patch.object(helper, 'local_gradle', return_value=7) as local, \
                     patch.object(helper, 'build') as remote:
                    self.assertEqual(7, helper.scheduled_gradle('bestbuds', '.', [':app:jvmTest']))
                    self.assertEqual(1, local.call_count)
                    remote.assert_not_called()

    def test_local_activity_does_not_block_the_worker(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary)
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.STATE.mkdir()
            (helper.STATE / 'config.json').write_text('{"worker_slots": 1}')
            with (helper.STATE / 'local-gradle.lock').open('a') as local:
                fcntl.flock(local, fcntl.LOCK_EX)
                def worker_build(*args, **kwargs):
                    with (helper.STATE / 'worker-gradle.lock').open('a') as worker:
                        with self.assertRaises(BlockingIOError):
                            fcntl.flock(worker, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    return 0
                with patch.object(helper, 'local_capacity', return_value=(True, 'fixture capacity')), \
                     patch.object(helper, 'local_gradle') as build_local, \
                     patch.object(helper, 'worker_admission', return_value=(True, 'fixture capacity')), \
                     patch('workspace_storage.automatic'), \
                     patch.object(helper, 'build', side_effect=worker_build):
                    self.assertEqual(0, helper.scheduled_gradle('bestbuds', '.', [':app:jvmTest']))
                    build_local.assert_not_called()

    def test_queued_work_rechecks_local_capacity_while_the_worker_is_occupied(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary)
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.STATE.mkdir()
            (helper.STATE / 'config.json').write_text('{"worker_slots": 1}')
            with (helper.STATE / 'worker-gradle.lock').open('a') as worker:
                fcntl.flock(worker, fcntl.LOCK_EX)
                with patch.object(helper, 'local_capacity', side_effect=[(False, 'busy'), (True, 'free')]), \
                     patch.object(helper.time, 'sleep') as pause, \
                     patch.object(helper, 'local_gradle', return_value=0) as local, \
                     patch.object(helper, 'build') as remote:
                    self.assertEqual(0, helper.scheduled_gradle('bestbuds', '.', [':app:jvmTest']))
                    pause.assert_called_once_with(5)
                    self.assertEqual(1, local.call_count)
                    remote.assert_not_called()

    def test_output_publication_waits_for_the_local_compiler(self):
        helper = router()
        with TemporaryDirectory() as temporary, ThreadPoolExecutor(max_workers=1) as pool:
            helper.ROOT = Path(temporary)
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.STATE.mkdir()
            attempted, published = threading.Event(), threading.Event()
            def publish():
                attempted.set()
                with helper.checkout_outputs():
                    published.set()
            with (helper.STATE / 'local-gradle.lock').open('a') as local:
                fcntl.flock(local, fcntl.LOCK_EX)
                future = pool.submit(publish)
                self.assertTrue(attempted.wait(5))
                self.assertFalse(published.wait(0.05))
            future.result(timeout=5)
            self.assertTrue(published.is_set())

    def test_collected_build_releases_worker_before_waiting_to_publish(self):
        import remote_build

        helper = router()
        streamed = io.StringIO()
        with TemporaryDirectory() as temporary, ThreadPoolExecutor(max_workers=1) as pool, contextlib.redirect_stderr(streamed):
            helper.ROOT = Path(temporary).resolve()
            helper.STATE = helper.ROOT / '.remote-dev'
            (helper.STATE / 'logs').mkdir(parents=True)
            product = helper.ROOT / 'bestbuds'
            product.mkdir()
            receipt = {'project': 'bestbuds', 'run_id': 'run', 'exit_code': 0,
                       'pending_publications': [('bestbuds', ['artifact.apk'])]}
            path = helper.STATE / 'logs/run.json'
            waiting = threading.Event()
            checkout = helper.checkout_outputs
            def acquire_checkout(run_id, on_wait, **options):
                def report(lease_name, holder):
                    on_wait(lease_name, holder)
                    waiting.set()
                return checkout(run_id, report, **options)
            with remote_build.local_lease(helper.STATE, details={'folder': str(product), 'runId': 'local-run'}) as release, \
                 (helper.STATE / 'worker-gradle.lock').open('a') as worker:
                recorded = json.loads((helper.STATE / 'local-gradle.lock.holder.json').read_text())
                since = datetime.datetime.fromtimestamp(recorded['since'] / 1000, datetime.timezone.utc).isoformat(timespec='seconds')
                fcntl.flock(worker, fcntl.LOCK_EX)
                with patch.object(helper, 'checkout_outputs', side_effect=acquire_checkout), \
                     patch.object(helper, 'publish_artifacts') as publish:
                    future = pool.submit(helper.publish_build, receipt, worker)
                    try:
                        self.assertTrue(waiting.wait(5))
                        with (helper.STATE / 'worker-gradle.lock').open('a') as next_worker:
                            fcntl.flock(next_worker, fcntl.LOCK_EX | fcntl.LOCK_NB)
                        publish.assert_not_called()
                        status = json.loads(path.read_text())
                        self.assertEqual(('Publishing', 'local'), (status['phase'], status['phase_host']))
                        self.assertEqual({'lease': 'local Gradle lease', 'run_id': 'local-run', 'folder': str(product),
                                          'pid': os.getpid(), 'since': since}, status['publication_wait'])
                        self.assertEqual(['Publishing: waiting for the local Gradle lease', 'Lease holder: local-run',
                                          f'Holder folder: {product}', f'Holder since: {since}'], streamed.getvalue().splitlines())
                    finally:
                        release()
                    self.assertEqual(0, future.result(timeout=5))
                    publish.assert_called_once_with('bestbuds', 'run', ['artifact.apk'], True)
            self.assertNotIn('pending_publications', receipt)
            self.assertNotIn('publication_wait', json.loads(path.read_text()))
            self.assertIn('Publishing: lease acquired; copying outputs', streamed.getvalue())
            self.assertIn('finished', receipt)

    def test_interrupted_publication_resumes_staged_outputs_without_reading_worker(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary)
            helper.STATE = helper.ROOT / '.remote-dev'
            (helper.STATE / 'logs').mkdir(parents=True)
            receipt = {'project': 'bestbuds', 'run_id': 'run', 'exit_code': 0,
                       'pending_publications': [('bestbuds', ['artifact.apk'])]}
            saved = helper.STATE / 'logs/run.json'
            saved.write_text(json.dumps(receipt))
            with patch.object(helper, 'publish_artifacts', side_effect=KeyboardInterrupt), \
                 patch.object(helper, 'remote_python') as remote:
                with self.assertRaises(KeyboardInterrupt):
                    helper.finish_build(receipt)
                self.assertNotIn('finished', receipt)
                self.assertIn('pending_publications', receipt)
                remote.assert_not_called()
            receipt = json.loads(saved.read_text())
            self.assertNotIn('finished', receipt)
            with patch.object(helper, 'publish_artifacts') as publish, \
                 patch.object(helper, 'remote_python') as remote:
                self.assertEqual(0, helper.finish_build(receipt))
                publish.assert_called_once_with('bestbuds', 'run', ['artifact.apk'], True)
                remote.assert_not_called()

    def test_storage_cleanup_evicts_a_killed_runs_outputs_and_keeps_a_run_waiting_to_publish(self):
        import workspace_storage
        helper = router()
        with TemporaryDirectory() as temporary, ThreadPoolExecutor(max_workers=1) as pool:
            helper.ROOT = Path(temporary).resolve()
            helper.STATE = helper.ROOT / '.remote-dev'
            (helper.STATE / 'logs').mkdir(parents=True)
            killed = subprocess.Popen(['/bin/sleep', '30'])
            owners = {'killed': workspace_storage.run_owner(killed.pid), 'waiting': workspace_storage.run_owner()}
            killed.kill()
            killed.wait()
            receipts = {}
            for name, owner in owners.items():
                staged = helper.STATE / 'artifacts' / name / 'bestbuds/app.apk'
                staged.parent.mkdir(parents=True)
                staged.write_bytes(b'x' * 5000)
                receipts[name] = {'project': 'bestbuds', 'run_id': name, 'exit_code': 0, 'owner': owner,
                                  'pending_publications': [('bestbuds', ['app.apk'])]}
                (helper.STATE / 'logs' / (name + '.json')).write_text(json.dumps(receipts[name]))
            config = {'remote_limit_bytes': 100, 'tmp_limit_bytes': 10 ** 9, 'minimum_idle_seconds': 900}
            with (helper.STATE / 'local-gradle.lock').open('a') as local, \
                 patch.object(helper, 'publish_artifacts') as publish:
                fcntl.flock(local, fcntl.LOCK_EX)
                waiting = pool.submit(helper.publish_build, receipts['waiting'])
                try:
                    with patch.object(workspace_storage, 'open_paths', return_value=(set(), set())), \
                         patch.object(workspace_storage, 'managed_temps', return_value=([], [], [])), \
                         patch.object(workspace_storage.time, 'time', return_value=time.time() + 3600):
                        report = workspace_storage.cleanup(helper.ROOT, helper.STATE, config, held_locks={'local-gradle'})
                    self.assertFalse(waiting.done())
                finally:
                    fcntl.flock(local, fcntl.LOCK_UN)
                self.assertEqual(0, waiting.result(timeout=5))
                publish.assert_called_once_with('bestbuds', 'waiting', ['app.apk'], True)
            self.assertEqual(['killed'], [entry['run'] for entry in report['remote']['abandoned']])
            self.assertIn(str(helper.STATE / 'artifacts/killed'), [entry['path'] for entry in report['remote']['removed']])
            self.assertFalse((helper.STATE / 'artifacts/killed').exists())
            self.assertTrue((helper.STATE / 'artifacts/waiting/bestbuds/app.apk').exists())
            self.assertIn('finished', json.loads((helper.STATE / 'logs/waiting.json').read_text()))

    def test_cleanup_at_the_disk_floor_keeps_fresh_run_proofs_until_their_windows_end(self):
        import workspace_storage
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve()
            helper.STATE = state = helper.ROOT / '.remote-dev'
            (state / 'logs').mkdir(parents=True)

            def staged(relative):
                path = state / relative
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b'x' * 5000)
                return path

            for name, code in (('passed', 0), ('failed', 1)):
                staged(f'artifacts/{name}/product/build/test-results/result.xml')
                log = state / 'logs' / (name + '.log')
                log.write_text('> Task :product:test\n')
                receipt = {'project': 'product', 'run_id': name, 'exit_code': code, 'log': str(log),
                           'pending_publications': [('product', ['build/test-results/result.xml'])]}
                with patch.object(helper, 'publish_artifacts'):
                    self.assertEqual(code, helper.publish_build(receipt))
                saved = json.loads(log.with_suffix('.json').read_text())
                self.assertEqual((str(state / 'artifacts' / name), ['product']),
                                 (saved['artifactDirectory'], saved['artifacts']))
            staged('artifacts/expired/product/build/test-results/result.xml')
            (state / 'logs/expired.log').write_text('> Task :product:test\n')
            (state / 'logs/expired.json').write_text(json.dumps({
                'project': 'product', 'run_id': 'expired', 'exit_code': 0, 'log': str(state / 'logs/expired.log'),
                'finished': (datetime.datetime.now() - datetime.timedelta(days=2)).isoformat(),
                'artifactDirectory': str(state / 'artifacts/expired'), 'artifacts': ['product']}))
            staged('slots/local-1/source-manifest.json')
            snapshots = ['snapshots/' + digit * 64 for digit in 'ab']
            for snapshot in snapshots:
                staged(snapshot + '/manifest.json')
            config = {'remote_limit_bytes': 10 ** 9, 'tmp_limit_bytes': 10 ** 9,
                      'minimum_free_bytes': 10 ** 12, 'minimum_idle_seconds': 900}

            def removed_after(hours):
                with patch.object(workspace_storage, 'open_paths', return_value=(set(), set())), \
                     patch.object(workspace_storage, 'managed_temps', return_value=([], [], [])), \
                     patch.object(workspace_storage, 'process_table', return_value={}), \
                     patch.object(workspace_storage.shutil, 'disk_usage', return_value=SimpleNamespace(free=0)), \
                     patch.object(workspace_storage.time, 'time', return_value=time.time() + hours * 3600):
                    report = workspace_storage.cleanup(helper.ROOT, state, config)
                return {Path(entry['path']).relative_to(state).as_posix() for entry in report['remote']['removed']}

            self.assertEqual({'slots/local-1', *snapshots, 'artifacts/expired', 'logs/expired.json', 'logs/expired.log'},
                             removed_after(0))
            self.assertEqual({'artifacts/failed'}, removed_after(7))
            self.assertEqual({'artifacts/passed', 'logs/passed.json', 'logs/passed.log', 'logs/failed.json', 'logs/failed.log'},
                             removed_after(25))

    def test_model_metadata_belongs_to_the_selected_build(self):
        helper = router()
        for runtime in (True, False):
            for relative, arguments, metadata in (
                    ('.', [':gradle:compileKotlin'], True),
                    ('.', ['--dry-run', ':gradle:compileKotlin'], False),
                    ('.', ['-m', ':gradle:compileKotlin'], False),
                    ('.', ['-p', 'dependeasy', ':gradle:compileKotlin'], False),
                    ('.', ['--project-dir=dependeasy', ':gradle:compileKotlin'], False),
                    ('.', ['-p=dependeasy', ':gradle:compileKotlin'], False),
                    ('dependeasy', [':gradle:compileKotlin'], False),
                    ('dependeasy', ['--project-dir', '..', 'help'], True)):
                with self.subTest(runtime=runtime, relative=relative, arguments=arguments), TemporaryDirectory() as temporary:
                    helper.ROOT = Path(temporary)
                    helper.STATE = helper.ROOT / '.remote-dev'
                    (helper.STATE / 'logs').mkdir(parents=True)
                    root = helper.ROOT / 'renamed-product'
                    (root / 'gradle').mkdir(parents=True)
                    (root / 'gradlew').touch()
                    if runtime:
                        (root / 'gradle/gradle-daemon-jvm.properties').write_text('toolchainVersion=25\n')
                    contract = root / 'build/dependeasy/remote/hosts.json'
                    contract.parent.mkdir(parents=True)
                    contract.write_text(json.dumps({'schema': 2, 'taskFamilies': {':exportBuildModel': 'metadata'}}))
                    helper.CONFIG['java_home'] = '/fixture/java'
                    with patch.dict(os.environ, {}, clear=True), \
                         patch.object(helper, 'cache_environment', return_value={}), \
                         patch.object(helper, 'remote_python') as remote, \
                         patch.object(helper, 'finish_build', return_value=0) as finish:
                        self.assertEqual(0, helper.build('renamed-product', relative, arguments, synchronize=False))
                        receipt = finish.call_args.args[0]
                        self.assertEqual(metadata, ':exportBuildModel' in receipt['remote_tasks'])
                        self.assertEqual(arguments, receipt['tasks'])
                        payload = json.loads(remote.call_args.kwargs['input'])['environment']
                        self.assertEqual('/fixture/java' if runtime else '/fixture/Library/Java/JavaVirtualMachines/corretto-21.0.8/Contents/Home', payload['JAVA_HOME'])
                        command = remote.call_args.args[3]
                        self.assertEqual(runtime, '-Dorg.gradle.java.home=/fixture/java' in command)
                        self.assertEqual(not runtime, '-Dorg.gradle.jvmargs=-Xmx8g' in command)
                        contract.unlink()
                        self.assertEqual(0, helper.build('renamed-product', '.', ['help'], synchronize=False))
                        self.assertNotIn(':exportBuildModel', finish.call_args.args[0]['remote_tasks'])
                    nested = root / 'dependeasy'
                    nested.mkdir(exist_ok=True)
                    (nested / 'settings.gradle.kts').touch()
                    self.assertFalse(helper.declared_gradle_runtime('renamed-product', '.', ['-p', 'dependeasy']))
                    self.assertEqual(runtime, helper.declared_gradle_runtime('renamed-product', '.', []))

    def test_worker_paths_live_under_the_worker_home(self):
        helper = router()
        self.assertEqual('/fixture', helper.WORKER_HOME)
        self.assertEqual('/fixture/Library/Java/JavaVirtualMachines', helper.WORKER_JDKS)
        self.assertEqual('/fixture/Library/Android/sdk', helper.WORKER_SDK)
        self.assertEqual('/srv/worker', helper.worker_home({'remote_root': '/srv/worker/dev/offload'}))
        self.assertEqual('/opt/worker', helper.worker_home({'remote_root': '/srv/worker/dev/offload', 'worker_home': '/opt/worker'}))

    def test_xcode_environment_comes_from_the_selected_build_contract(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve()
            helper.STATE = helper.ROOT / '.remote-dev'
            (helper.STATE / 'logs').mkdir(parents=True)
            root = helper.ROOT / 'reaktor'
            root.mkdir()
            (root / 'gradlew').touch()
            contract = root / 'build/dependeasy/remote/hosts.json'
            contract.parent.mkdir(parents=True)
            contract.write_text(json.dumps({'schema': 2, 'xcodeEnvironment': ['FIXTURE_XCODE_VALUE'],
                                            'environment': ['FIXTURE_OPTION', 'ORG_GRADLE_PROJECT_fixture.feature', 'DEPENDEASY_OPERATION_RUN_ID']}))
            helper.CONFIG['java_home'] = '/fixture/java'
            helper.CONFIG['forward_env'] = []
            helper.CONFIG['forward_env_prefixes'] = []
            with patch.dict(os.environ, {'FIXTURE_XCODE_VALUE': str(root / 'product'), 'FIXTURE_OPTION': '',
                                         'ORG_GRADLE_PROJECT_fixture.feature': 'true', 'DEPENDEASY_OPERATION_RUN_ID': 'run-fixture',
                                         'UNDECLARED_VALUE': 'excluded'}, clear=True), \
                 patch.object(helper, 'cache_environment', return_value={}), \
                 patch.object(helper, 'remote_python') as remote, \
                 patch.object(helper, 'finish_build', return_value=0):
                self.assertEqual(0, helper.build('reaktor', '.', ['help'], synchronize=False))
                payload = json.loads(remote.call_args.kwargs['input'])['environment']
                self.assertEqual(helper.REMOTE + '/reaktor/product', payload['FIXTURE_XCODE_VALUE'])
                self.assertEqual('', payload['FIXTURE_OPTION'])
                self.assertEqual('true', payload['ORG_GRADLE_PROJECT_fixture.feature'])
                self.assertEqual('run-fixture', payload['DEPENDEASY_OPERATION_RUN_ID'])
                self.assertNotIn('UNDECLARED_VALUE', payload)
                contract.write_text(json.dumps({'schema': 2, 'environment': ['invalid key']}))
                with self.assertRaisesRegex(ValueError, 'Invalid build option'):
                    helper.build('reaktor', '.', ['help'], synchronize=False)
                contract.write_text(json.dumps({'schema': 2, 'xcodeEnvironment': ['invalid-key']}))
                with self.assertRaisesRegex(ValueError, 'Invalid Xcode'):
                    helper.build('reaktor', '.', ['help'], synchronize=False)

    def test_declared_local_kernel_is_routed_before_capacity_selection(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve()
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.STATE.mkdir()
            contract = helper.ROOT / 'reaktor/build/dependeasy/remote/hosts.json'
            contract.parent.mkdir(parents=True)
            contract.write_text(json.dumps({'schema': 2, 'taskHosts': {':arbitraryKernel': {'execution': 'Local', 'platform': 'Macos'}}}))
            with patch.object(helper, 'additional_local_gradle') as isolated, \
                 patch.object(helper, 'local_capacity', return_value=(False, 'fixture busy')) as capacity, \
                 patch.object(helper, 'local_gradle', return_value=0) as local:
                self.assertEqual(0, helper.route_gradle('reaktor', '.', ['arbitraryKernel']))
                self.assertEqual(1, local.call_count)
                capacity.assert_not_called()

                with patch.object(helper.time, 'sleep', side_effect=AssertionError('Local build waits behind its own ticket')), \
                     patch.object(helper, 'claim_worker_slot', side_effect=AssertionError('Declared local build reached worker admission')):
                    self.assertEqual(0, helper.scheduled_gradle('reaktor', '.', ['arbitraryKernel']))
                self.assertEqual(2, local.call_count)
                isolated.assert_not_called()
                self.assertEqual([], list((helper.STATE / 'local-gradle.line').iterdir()))

    def test_app_run_frees_the_local_lease_once_its_app_runs_from_retained_jars(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve()
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.STATE.mkdir()
            launches = helper.ROOT / 'launches'
            launches.mkdir()
            (launches / 'earlier.classpath').write_text('jar')
            contract = helper.ROOT / 'reaktor/build/dependeasy/remote/hosts.json'
            contract.parent.mkdir(parents=True)
            contract.write_text(json.dumps({'schema': 2, 'taskHosts': {
                ':desk:run': {'execution': 'Local'}, ':desk:test': {'execution': 'Local'}}}))

            def free():
                with (helper.STATE / 'local-gradle.lock').open('a') as other:
                    try:
                        fcntl.flock(other, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    except BlockingIOError:
                        return False
                    fcntl.flock(other, fcntl.LOCK_UN)
                    return True

            observed = []

            def gradle(name, relative, args, on_line=None):
                on_line('> Task :desk:compileKotlin\n')
                on_line('> Task :desk:run\n')
                time.sleep(0.8)
                observed.append(free())
                (launches / 'mine.classpath').write_text('jar')
                deadline = time.monotonic() + 5
                while not free() and time.monotonic() < deadline:
                    time.sleep(0.05)
                observed.append(free())
                return 0

            with patch.object(helper, 'DESKTOP_LAUNCHES', launches), patch.object(helper, 'local_gradle', side_effect=gradle):
                self.assertEqual(0, helper.route_gradle('reaktor', '.', ['desk:run']))
            self.assertEqual([False, True], observed)

            with patch.object(helper, 'DESKTOP_LAUNCHES', launches), patch.object(helper, 'local_gradle', return_value=0) as local:
                self.assertEqual(0, helper.route_gradle('reaktor', '.', ['desk:test']))
                self.assertIsNone(local.call_args.kwargs['on_line'])

    def test_request_target_uses_its_declared_host_even_when_the_mac_is_busy(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve()
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.STATE.mkdir()
            root = helper.ROOT / 'reaktor'
            folder = root / 'build/dependeasy/contracts/gradle/requests'
            folder.mkdir(parents=True)
            content = json.dumps({'schema': 1, 'node': {'build': 'reaktor', 'project': ':', 'name': 'chosen'}}).encode()
            file = folder / (hashlib.sha256(content).hexdigest() + '.json')
            file.write_bytes(content)
            contract = root / 'build/dependeasy/remote/hosts.json'
            contract.parent.mkdir(parents=True)
            contract.write_text(json.dumps({'schema': 2, 'builds': {'reaktor': '.'}, 'taskHosts': {':chosen': {'execution': 'Local'}}}))
            with patch.object(helper, 'local_capacity') as capacity, patch.object(helper, 'local_gradle', return_value=0) as local:
                self.assertEqual(0, helper.route_gradle('reaktor', '.', ['bridge', '-Pdependeasy.gradleRequest=' + str(file)]))
                capacity.assert_not_called()
                self.assertEqual(1, local.call_count)
            file.write_bytes(content + b' ')
            with self.assertRaisesRegex(ValueError, 'content changed'):
                helper.route_gradle('reaktor', '.', ['bridge', '-Pdependeasy.gradleRequest=' + str(file)])

    def test_artifact_family_uses_declarations_without_task_name_guesses(self):
        helper = router()
        declared = {':arbitrary': 'apple', ':metadata': 'metadata', ':different': 'android'}
        self.assertEqual('apple', helper.artifact_family(['arbitrary', 'metadata'], declared))
        self.assertEqual('metadata', helper.artifact_family(['metadata'], declared))
        self.assertEqual('all', helper.artifact_family(['arbitrary', 'different'], declared))
        self.assertEqual('all', helper.artifact_family(['compileKotlinIosArm64'], declared))

    def test_excluded_tasks_and_option_values_are_not_requested_tasks(self):
        helper = router()
        declared = {':kernel:agentDist': 'jvm', ':exportBuildModel': 'metadata', ':kernel:test': 'verification'}
        self.assertEqual([':kernel:agentDist'], helper.gradle_tasks([':kernel:agentDist', '-x', ':exportBuildModel']))
        self.assertEqual('jvm', helper.artifact_family([':kernel:agentDist', '-x', ':exportBuildModel'], declared))
        self.assertEqual('jvm', helper.artifact_family([':kernel:agentDist', '--exclude-task', ':exportBuildModel',
                                                        '-P', 'flag=1', '--console', 'plain'], declared))
        options = {':kernel:test': [{'name': 'tests', 'type': 'String', 'multiple': True}],
                   ':arbitrary': [{'name': 'platform', 'type': 'String'}, {'name': 'count', 'type': 'Integer'},
                                  {'name': 'debug', 'type': 'Boolean'}]}
        self.assertEqual('verification', helper.artifact_family([':kernel:test', '--tests', '*ChangeChecksTest*',
                                                                 '--exclude-task=:exportBuildModel'], declared, options))
        declared.update({':arbitrary': 'apple', ':framework:check': 'verification'})
        options[':framework:check'] = options[':kernel:test']
        for arguments in (['--platform', 'ios'], ['--platform=ios'], ['--count', '2'], ['--count=2']):
            self.assertEqual([':arbitrary'], helper.gradle_tasks([':arbitrary', *arguments], options))
            self.assertEqual('apple', helper.artifact_family([':arbitrary', *arguments], declared, options))
        arguments = [':kernel:test', '--tests', ':not:a:task', '--tests=fixture.Two', ':framework:check', '--tests', 'fixture.Three']
        self.assertEqual([':kernel:test', ':framework:check'], helper.gradle_tasks(arguments, options))
        self.assertEqual('verification', helper.artifact_family(arguments, declared, options))
        self.assertEqual([':arbitrary', ':kernel:test'], helper.gradle_tasks([':arbitrary', '--debug', ':kernel:test'], options))
        self.assertEqual('all', helper.artifact_family([':arbitrary', '--unknown', 'ios'], declared, options))
        self.assertEqual('all', helper.artifact_family(['arbit', '--platform', 'ios'], declared, options))
        self.assertEqual('all', helper.artifact_family([':kernel:test', '--platform', 'ios'], declared, options))
        self.assertEqual('all', helper.artifact_family([':kernel:test', ':kernel:agentDist'], declared))

    def test_packaging_and_test_families_return_their_outputs_without_classes_or_libraries(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve() / 'local'
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.REMOTE) / 'bestbuds'
            outputs = {'package': ['modules/kernel/build/agent-dist/lib/kernel.jar',
                                   'targets/reaktorDesktop/build/compose/binaries/main/app/Hangar.app/Contents/Info.plist',
                                   'modules/code/build/distributions/kotlin-semantics.zip'],
                       'results': ['modules/kernel/build/test-results/test/TEST-Kernel.xml',
                                   'modules/kernel/build/reports/tests/test/index.html'],
                       'compiled': ['modules/kernel/build/libs/kernel.jar',
                                    'modules/kernel/build/classes/kotlin/main/Kernel.class',
                                    'modules/kernel/build/resources/main/kernel.properties'],
                       'native': ['.github_modules/hermes/build/test-results/legacy.xml',
                                  '.stash/fixture/native/hermes/build/test-results/generated.xml']}
            for path in sum(outputs.values(), []):
                (base / path).parent.mkdir(parents=True, exist_ok=True)
                (base / path).write_text(path)
            with patch.object(helper, 'remote_python', side_effect=local_worker), patch.object(helper, 'run', side_effect=rsync_from(base)):
                packaged = {file for file in helper.pull('bestbuds', 'jvm-run', family='jvm', publish=False) if not file.endswith('/')}
                tested = {file for file in helper.pull('bestbuds', 'test-run', family='verification', publish=False) if not file.endswith('/')}
            self.assertEqual(set(outputs['package'] + outputs['results']), packaged)
            self.assertEqual(set(outputs['results']), tested)

    def test_declared_jvm_archive_returns_without_unrelated_jars_or_compiled_trees(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve() / 'local'
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.REMOTE) / 'bestbuds'
            archive = 'modules/core/build/libs/core.jar'
            other = 'modules/other/build/libs/other.jar'
            for relative in (archive, other, 'modules/core/build/classes/kotlin/main/Core.class',
                             'modules/core/build/resources/main/core.properties',
                             'modules/core/build/reports/tests/test/index.html'):
                file = base / relative
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text(relative)
            with (base / archive).open('ab') as output:
                output.truncate(8 * 1024 * 1024 + 1)
            hosts = base / 'build/dependeasy/remote/hosts.json'
            hosts.parent.mkdir(parents=True)
            hosts.write_text(json.dumps({'schema': 2,
                'taskFamilies': {':core:jar': 'jvm', ':other:jar': 'jvm'},
                'publicOutputs': {':core:jar': [archive], ':other:jar': [other]},
                'outputRoots': {'jvm': ['reports', 'test-results'], 'metadata': []}}))
            with patch.object(helper, 'remote_python', side_effect=local_worker), patch.object(helper, 'run', side_effect=rsync_from(base)):
                files = helper.pull('bestbuds', 'archive-run', family='jvm', metadata=True, publish=False,
                                    observed_tasks=[':core:jar'])
            returned = {file for file in files if not file.endswith('/')}
            self.assertEqual({archive, 'modules/core/build/reports/tests/test/index.html',
                              'build/dependeasy/remote/hosts.json'}, returned)
            self.assertEqual(8 * 1024 * 1024 + 1,
                             (helper.STATE / 'artifacts/archive-run/bestbuds' / archive).stat().st_size)

    def test_private_request_is_bounded_and_only_one_contract_is_synchronized(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve()
            root = helper.ROOT / 'bestbuds'
            folder = root / 'build/dependeasy/contracts/gradle/requests'
            folder.mkdir(parents=True)
            content = json.dumps({'schema': 1, 'node': {'build': 'bestbuds', 'project': ':', 'name': 'checks'}}).encode()
            file = folder / (hashlib.sha256(content).hexdigest() + '.json')
            file.write_bytes(content)
            args = ['planBuildNode', '-Pdependeasy.gradleRequest=' + str(file)]
            with patch.object(helper, 'remote_python') as remote, patch.object(helper, 'run') as copy:
                self.assertEqual([], helper.synchronize_gradle_request('bestbuds', '.', args))
                self.assertEqual(2, remote.call_count)
                self.assertEqual(str(file), copy.call_args.args[0][2])
                file.write_bytes(content + b' ')
                with self.assertRaisesRegex(ValueError, 'content changed'):
                    helper.synchronize_gradle_request('bestbuds', '.', args)
                file.write_bytes(content)
                link = root / 'escape.json'
                link.symlink_to(file)
                with self.assertRaisesRegex(ValueError, 'escapes'):
                    helper.synchronize_gradle_request('bestbuds', '.', ['planBuildNode', '-Pdependeasy.gradleRequest=' + str(link)])
                self.assertEqual(1, copy.call_count)
                node_id = json.loads(content)['node']
                model_file = root / 'build/dependeasy/model.json'
                model = {'schema': 4, 'builds': [{'name': 'bestbuds', 'directory': '.'}], 'nodes': [{
                    'id': node_id, 'invocation': {
                        'type': 'dev.shibasis.dependeasy.model.Invocation.Gradle',
                        'tasks': [':checkApp', ':checkWeb']}}]}
                model_file.write_text(json.dumps(model))
                execute = ['executeBuildNode', '-Pdependeasy.gradleRequest=' + str(file)]
                self.assertEqual([':checkApp', ':checkWeb'], helper.synchronize_gradle_request('bestbuds', '.', execute))
                model['builds'][0]['name'] = 'other'
                model_file.write_text(json.dumps(model))
                self.assertEqual([':bestbuds:checkApp', ':bestbuds:checkWeb'], helper.synchronize_gradle_request('bestbuds', '.', execute))
                model_file.write_text(json.dumps(model).ljust(8 * 1024 * 1024 + 1))
                self.assertEqual([':bestbuds:checkApp', ':bestbuds:checkWeb'], helper.synchronize_gradle_request('bestbuds', '.', execute))
                with model_file.open('r+b') as oversized:
                    oversized.truncate(16 * 1024 * 1024 + 1)
                with self.assertRaisesRegex(ValueError, 'Build model exceeds the contract limit'):
                    helper.synchronize_gradle_request('bestbuds', '.', execute)
                for schema in [2, 3, 5]:
                    model['schema'] = schema
                    model_file.write_text(json.dumps(model))
                    with self.assertRaisesRegex(ValueError, 'exportBuildModel'):
                        helper.synchronize_gradle_request('bestbuds', '.', execute)

    def test_failure_returns_public_receipts_and_plans_without_private_requests(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve() / 'local'
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.REMOTE) / 'bestbuds'
            for category in ('plans', 'receipts', 'runs', 'contracts/gradle/requests'):
                file = base / 'build/dependeasy' / category / 'fixture.json'
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text('{}')
            def remote(source, *args, **kwargs):
                return subprocess.run([sys.executable, '-c', source, *args], **kwargs, check=True)
            def copy(argv, **kwargs):
                if argv[0] != 'rsync': return
                manifest = next(arg.split('=', 1)[1] for arg in argv if arg.startswith('--files-from='))
                destination = Path(argv[-1])
                for relative in Path(manifest).read_bytes().split(b'\0'):
                    if not relative: continue
                    relative = os.fsdecode(relative)
                    target = destination / relative
                    target.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(base / relative, target)
            with patch.object(helper, 'remote_python', side_effect=remote), patch.object(helper, 'run', side_effect=copy):
                files = helper.pull('bestbuds', 'fixture-run', successful=False, family='metadata', metadata=False)
            self.assertEqual({'build/dependeasy/' + category + '/fixture.json' for category in ('plans', 'receipts', 'runs')}, set(files))

    def test_automatic_collection_returns_current_protocol_evidence_without_old_history(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve() / 'local'
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.REMOTE) / 'bestbuds'
            historical = set()
            for category in ('plans', 'receipts', 'runs'):
                for index in range(30):
                    relative = f'build/dependeasy/{category}/old-{index}.json'
                    file = base / relative
                    file.parent.mkdir(parents=True, exist_ok=True)
                    file.write_text('{}')
                    historical.add(relative)
            time.sleep(0.05)
            started = time.time()
            time.sleep(0.05)
            current = {f'build/dependeasy/{category}/current.json' for category in ('plans', 'receipts', 'runs')}
            current.add('build/dependeasy/model.json')
            for relative in current:
                (base / relative).write_text('{}')
            hosts = base / 'build/dependeasy/remote/hosts.json'
            hosts.parent.mkdir(parents=True)
            hosts.write_text(json.dumps({'schema': 2, 'outputRoots': {'metadata': []}}))
            current.add('build/dependeasy/remote/hosts.json')
            with patch.object(helper, 'remote_python', side_effect=local_worker), \
                 patch.object(helper, 'run', side_effect=rsync_from(base)):
                for successful in (True, False):
                    files = helper.pull('bestbuds', 'current-' + str(successful), successful=successful,
                                        family='metadata', publish=False, report_since=started)
                    self.assertEqual(current, set(files))
                files = helper.pull('bestbuds', 'manual', family='metadata', publish=False)
                self.assertEqual(current | historical, set(files))
            self.assertTrue(all((base / relative).is_file() for relative in historical))

    def test_planning_never_transfers_or_installs_and_builds_still_do(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.PROJECTS = ['renamed-product', 'framework', 'unused']
            helper.REMOTE = '/worker'
            log = Path(temporary) / 'composite.log'
            log.write_text('> Task :dependeasy:gradle:jar UP-TO-DATE\n> Task :unknown:test\n')
            layout = {'schema': 2, 'builds': {'Product': '.', 'Framework': '../framework',
                      'dependeasy': '../framework/dependeasy', 'outside': '../../outside'},
                      'taskFamilies': {':publish': 'metadata'},
                      'taskOptions': {':publish': [{'name': 'output', 'type': 'String'}]}}
            receipt = {'project': 'renamed-product', 'remote_path': '/worker/renamed-product', 'log': str(log)}
            with patch.object(helper, 'remote_python', return_value=SimpleNamespace(stdout=json.dumps(layout))):
                owners, projects, families, options = helper.composite_artifacts(receipt)
                self.assertEqual({'renamed-product', 'framework'}, set(projects))
                self.assertEqual('framework', owners['dependeasy'])
                self.assertNotIn('outside', owners)
                self.assertEqual({':publish': 'metadata'}, families)
                self.assertEqual(layout['taskOptions'], options)
                log.write_text('> Task :ownTask UP-TO-DATE\n')
                self.assertEqual(['renamed-product'], list(helper.composite_artifacts(receipt)[1]))
                self.assertEqual(owners, {'renamed-product': 'renamed-product',
                                 **helper.declared_build_owners('/worker/renamed-product', layout, '/worker')})
            with self.assertRaisesRegex(ValueError, 'Invalid composite'):
                helper.declared_build_owners('/worker/product', {'schema': 2, 'builds': {'unsafe': '/outside'}}, '/worker')
        for flag in ('--dry-run', '-m', None):
            with self.subTest(flag=flag), TemporaryDirectory() as temporary:
                helper.STATE = Path(temporary)
                (helper.STATE / 'logs').mkdir()
                tasks = [':appAndroid:installRelease']
                receipt = {'project': 'fixture', 'run_id': 'run', 'tasks': tasks,
                           'remote_tasks': tasks + ([flag] if flag else []),
                           'log': str(helper.STATE / 'gradle.log')}
                responses = [SimpleNamespace(stdout=json.dumps(value)) for value in (
                    {'text': '> Task :appAndroid:installRelease SKIPPED\n> Task :release UP-TO-DATE\n> Task :reaktor:publish FROM-CACHE\n> Task :other NO-SOURCE\n', 'offset': 44, 'code': 0},
                    {'text': '', 'offset': 44, 'code': 0})]
                with patch.object(helper, 'remote_python', side_effect=responses), \
                     patch.object(helper, 'composite_artifacts', return_value=({'reaktor': 'reaktor', 'fixture': 'fixture'}, ['fixture', 'reaktor'], {}, {})) as graph, \
                     patch.object(helper, 'pull', return_value=['artifact.apk']) as pull, \
                     patch.object(helper, 'publish_artifacts'), \
                     patch.object(helper, 'pull_xcode_resources', return_value=[]) as xcode:
                    self.assertEqual(0, helper.finish_build(receipt))
                    self.assertEqual(flag is not None, receipt['dry_run'])
                    expected = 0 if flag else 1
                    self.assertEqual(expected, graph.call_count)
                    self.assertEqual(expected * 2, pull.call_count)
                    if expected:
                        self.assertEqual([':release', ':reaktor:publish'], pull.call_args_list[0].kwargs['observed_tasks'])
                        self.assertEqual([':publish'], pull.call_args_list[1].kwargs['observed_tasks'])
                    self.assertEqual(expected, xcode.call_count)
                    saved = json.loads((helper.STATE / 'logs/run.json').read_text())
                    self.assertEqual(expected * 2, saved['copied_files'])

    def test_declared_kotlin_exports_retain_dependency_context_without_copying_installed_packages(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve() / 'local'
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.REMOTE) / 'manna'
            export = Path('modules/app/build/dependeasy/kotlin/library')
            manifests = ('build/js/package.json', 'build/js/packages/Manna-app/package.json',
                         'build/js/packages_imported/graph/1.0/package.json')
            for relative in (*manifests, str(export / 'package.json')):
                file = base / relative
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text('{"name":"fixture","dependencies":{"sample":"1.0"}}')
            catalog = base / 'build/dependeasy/kotlin-exports.json'
            catalog.parent.mkdir(parents=True)
            catalog.write_text(json.dumps({'schemaVersion': 1, 'directories': ['modules/undeclared/library']}))
            hosts = base / 'build/dependeasy/remote/hosts.json'
            hosts.parent.mkdir()
            hosts.write_text(json.dumps({'schema': 2, 'kotlinExports': [str(export)]}))
            installed = base / 'build/js/packages/Manna-app/node_modules'
            installed.mkdir()
            (installed / 'do-not-copy.txt').write_text('installed dependency')
            link = base / export.parent / 'node_modules'
            link.symlink_to(os.path.relpath(installed, link.parent))
            receipt = base / export.parent / 'dependencies.properties'
            receipt.write_text('dependency=fixture')
            decoys = ('modules/stale-kt/old.js', 'modules/stale/ts/export/old.js', 'modules/undeclared/library/package.json')
            for relative in decoys:
                file = base / relative
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text('undeclared output')

            def remote(source, *args, **kwargs):
                return subprocess.run([sys.executable, '-c', source, *args], **kwargs, check=True)

            def copy(argv, **kwargs):
                if argv[0] == '/bin/cp':
                    shutil.copytree(Path(argv[-2]), Path(argv[-1]), symlinks=True, dirs_exist_ok=True)
                elif argv[0] == 'rsync':
                    command = [arg for arg in argv if not arg.startswith('--rsync-path=')]
                    command[-2] = str(base) + '/'
                    subprocess.run(command, check=True)

            with patch.object(helper, 'remote_python', side_effect=remote), patch.object(helper, 'run', side_effect=copy):
                files = helper.pull('manna', 'context-fixture', family='web')
            local = helper.ROOT / 'manna'
            self.assertTrue((local / export.parent / 'node_modules').is_symlink())
            self.assertEqual(os.readlink(link), os.readlink(local / export.parent / 'node_modules'))
            self.assertEqual(receipt.read_text(), (local / export.parent / receipt.name).read_text())
            for relative in manifests:
                self.assertEqual((base / relative).read_text(), (local / relative).read_text())
            self.assertFalse(any('do-not-copy' in item for item in files))
            self.assertFalse((local / 'build/js/packages/Manna-app/node_modules').exists())
            for relative in decoys:
                self.assertNotIn(relative, files)
                self.assertFalse((local / relative).exists())

    def test_generated_web_contracts_and_package_scripts_return_without_a_merge(self):
        helper = router()
        with TemporaryDirectory() as temporary:
            helper.ROOT = Path(temporary).resolve() / 'local'
            helper.STATE = helper.ROOT / '.remote-dev'
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.REMOTE) / 'bestbuds'
            artifacts = {
                'package.json': {'dependeasy': {'generatedScripts': ['deployWorker'], 'generatedPackages': ['targets/worker/package.json']}},
                'targets/worker/package.json': {'scripts': {'deploy': '../../gradlew :deployWorker'}},
                'build/dependeasy/web/site.json': {'schema': 1, 'component': 'site', 'directory': '../../../targets/worker'},
                'build/dependeasy/web/site.tsconfig.json': {'extends': '../../../base.json'},
                'build/dependeasy/cloudflare/fleet.json': {'schema': 1, 'workers': [{'configurations': {'prod': 'targets/worker/wrangler.dependeasy-prod.json'}}]},
                'targets/worker/wrangler.dependeasy-prod.json': {'name': 'fixture-worker'},
                'build/dependeasy/generated-package-scripts.json': {'obsolete': True},
                'build/dependeasy/apple/host.json': {'schema': 1, 'targets': [{'name': 'fixtureApp'}]},
                'build/dependeasy/release/fixture.json': {'schema': 1, 'product': 'fixture'},
                'config/apple-host/Bootstrap.swift': 'fixture',
                'config/apple-host/fixtureApp-Debug.xcconfig': 'fixture',
                'config/apple-host/fixtureApp-Release.xcconfig': 'fixture',
                'build/dependeasy/apple/signing-request.json': {'private': True},
                'build/dependeasy/apple/Signing.local.xcconfig': 'private',
            }
            decoys = {'build/dependeasy/generated-package-scripts.json', 'build/dependeasy/apple/signing-request.json',
                      'build/dependeasy/apple/Signing.local.xcconfig'}
            declared = sorted(set(artifacts) - decoys)
            hosts = base / 'build/dependeasy/remote/hosts.json'
            hosts.parent.mkdir(parents=True)
            policy = {'schema': 2, 'publicOutputs': {':publish': declared}, 'kotlinExports': [], 'outputRoots': {'web': [], 'metadata': []}}
            hosts.write_text(json.dumps(policy))
            for location, value in artifacts.items():
                file = base / location
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text(json.dumps(value))
            def remote(source, *args, **kwargs):
                return subprocess.run([sys.executable, '-c', source, *args], **kwargs, check=True)
            def copy(argv, **kwargs):
                if argv[0] == '/bin/cp':
                    shutil.copytree(Path(argv[-2]), Path(argv[-1]), dirs_exist_ok=True)
                    return
                if argv[0] != 'rsync': return
                manifest = next(arg.split('=', 1)[1] for arg in argv if arg.startswith('--files-from='))
                destination = Path(argv[-1])
                for relative in Path(manifest).read_bytes().split(b'\0'):
                    if not relative: continue
                    target = destination / os.fsdecode(relative)
                    target.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(base / os.fsdecode(relative), target)
            with patch.object(helper, 'remote_python', side_effect=remote), patch.object(helper, 'run', side_effect=copy):
                files = helper.pull('bestbuds', 'web-fixture', family='web', metadata=True)
            self.assertEqual(set(declared) | {'build/dependeasy/remote/hosts.json'}, set(files))
            self.assertEqual(artifacts['targets/worker/package.json'], json.loads((helper.ROOT / 'bestbuds/targets/worker/package.json').read_text()))
            # Transport reads only hosts.json; the owning consumer validates its content.
            for location in ('../escape.json', '/escape.json'):
                policy['publicOutputs'][':publish'] = [location]
                hosts.write_text(json.dumps(policy))
                with patch.object(helper, 'remote_python', side_effect=remote), self.assertRaises(subprocess.CalledProcessError) as failure:
                    helper.pull('bestbuds', 'invalid-reference', family='metadata')
                self.assertIn('Public output location escapes the workspace', failure.exception.stderr)
            policy['publicOutputs'][':publish'] = declared
            outside = Path(temporary) / 'private.json'
            outside.write_text('{}')
            escape = base / 'escaping-output.json'
            escape.symlink_to(outside)
            policy['publicOutputs'][':publish'] = ['escaping-output.json']
            hosts.write_text(json.dumps(policy))
            with patch.object(helper, 'remote_python', side_effect=remote), self.assertRaises(subprocess.CalledProcessError):
                helper.pull('bestbuds', 'symlink-escape', family='metadata')
            policy['publicOutputs'][':publish'] = declared
            policy['schema'] = 99
            hosts.write_text(json.dumps(policy))
            with patch.object(helper, 'remote_python', side_effect=remote), self.assertRaises(subprocess.CalledProcessError) as failure:
                helper.pull('bestbuds', 'invalid-hosts', family='metadata')
            self.assertIn('Unsupported remote hosts contract', failure.exception.stderr)
            for read in (helper.read_hosts_contract, helper.distribution_markers):
                with self.assertRaisesRegex(ValueError, 'Unsupported remote hosts contract'):
                    read(base)
            for value in ('[]', 'x' * (8 * 1024 * 1024 + 1)):
                hosts.write_text(value)
                with self.assertRaises(ValueError):
                    helper.read_hosts_contract(base)
                with patch.object(helper, 'remote_python', side_effect=remote), self.assertRaises(subprocess.CalledProcessError):
                    helper.pull('bestbuds', 'invalid-hosts', family='metadata')
            hosts.unlink()
            hosts.symlink_to(outside)
            with self.assertRaisesRegex(ValueError, 'Invalid remote hosts contract'):
                helper.read_hosts_contract(base)
            with patch.object(helper, 'remote_python', side_effect=remote), self.assertRaises(subprocess.CalledProcessError):
                helper.pull('bestbuds', 'invalid-hosts', family='metadata')


def local_worker(source, *args, **kwargs):
    return subprocess.run([sys.executable, '-c', source, *args], **kwargs, check=True)


def rsync_from(base):
    def copy(argv, **kwargs):
        if argv[0] != 'rsync': return
        manifest = next(arg.split('=', 1)[1] for arg in argv if arg.startswith('--files-from='))
        for relative in Path(manifest).read_bytes().split(b'\0'):
            if not relative: continue
            source, target = base / os.fsdecode(relative), Path(argv[-1]) / os.fsdecode(relative)
            if source.is_dir():
                target.mkdir(parents=True, exist_ok=True)
            else:
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(source, target)
    return copy


class AgentWorktreeTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.base = Path(temporary.name).resolve()
        self.helper = helper = router()
        helper.ROOT = self.base / 'local'
        helper.STATE = helper.ROOT / '.remote-dev'
        (helper.STATE / 'worktrees').mkdir(parents=True)
        helper.CONFIG['projects'] = helper.PROJECTS = ['bestbuds', 'reaktor']
        (helper.STATE / 'config.json').write_text(json.dumps(helper.CONFIG))
        self.pair = self.base / 'agents/pair'
        self.identity = 'a' * 64
        roots = []
        for name in helper.PROJECTS:
            source, checkout = helper.ROOT / name, self.pair / name
            source.mkdir()
            subprocess.run(['git', 'init', '-q', str(source)], check=True)
            (source / 'source.txt').write_text(name)
            subprocess.run(['git', '-C', str(source), 'add', '.'], check=True)
            subprocess.run(['git', '-C', str(source), '-c', 'user.name=Test', '-c', 'user.email=test@localhost',
                            'commit', '-qm', 'base'], check=True)
            subprocess.run(['git', '-C', str(source), 'worktree', 'add', '-q', '--detach', str(checkout)], check=True)
            roots.append({'source': str(source), 'path': str(checkout), 'baseline': 'fixture'})
        self.registration = helper.STATE / 'worktrees' / (self.identity + '.json')
        self.registration.write_text(json.dumps({'roots': roots}))

    def test_registered_pair_routes_and_publishes_without_touching_primary_outputs(self):
        import remote_build

        helper = self.helper
        primary = helper.ROOT
        self.assertEqual(('bestbuds', Path('modules/kernel')), helper.project_at(self.pair / 'bestbuds/modules/kernel'))
        self.assertEqual(self.pair, helper.ROOT)
        self.assertEqual(['bestbuds', 'reaktor'], helper.PROJECTS)
        own_remote = helper.slot_remote(0)
        self.assertNotEqual(helper.BASE_REMOTE, own_remote)
        self.assertIn('/agent-worktrees/' + self.identity + '/', own_remote)
        with patch.object(helper, 'prepare_slot') as prepare, helper.worker_slot(0):
            self.assertEqual(own_remote + '/.remote-dev', helper.LOCK_ROOT)
            prepare.assert_called_once_with(own_remote)
        main_output = primary / 'bestbuds/build/result.jar'
        main_output.parent.mkdir()
        main_output.write_text('main')
        helper.WORKTREE = None
        helper.record_publications('bestbuds', 'main-newer', ['build/result.jar'], time.time() + 100, set())
        helper.WORKTREE = self.identity
        staged = helper.STATE / 'artifacts/run/bestbuds/build/result.jar'
        staged.parent.mkdir(parents=True)
        staged.write_text('worktree')
        receipt = {'project': 'bestbuds', 'run_id': 'run', 'exit_code': 0, 'source_epoch': time.time(),
                   'publication': 'changed-files', 'pending_publications': [('bestbuds', ['build/result.jar'])]}
        (helper.STATE / 'logs').mkdir()
        lease = remote_build.publication_lease

        def unexpected_wait(*args):
            self.fail(f'Chose to wait despite the main checkout holding the lease: {args}')

        def fail_on_wait(state, checkout, run_id, on_wait, **options):
            return lease(state, checkout, run_id, unexpected_wait, **options)

        with remote_build.local_lease(helper.STATE, details={'folder': str(primary / 'bestbuds')}), \
             patch.object(remote_build, 'publication_lease', side_effect=fail_on_wait):
            self.assertEqual(0, helper.publish_build(receipt))
        self.assertEqual('worktree', (self.pair / 'bestbuds/build/result.jar').read_text())
        self.assertEqual('main', main_output.read_text())

    def test_unregistered_and_foreign_repositories_are_refused(self):
        helper = self.helper
        with self.assertRaises(SystemExit):
            helper.project_at(self.base / 'unknown/bestbuds')
        value = json.loads(self.registration.read_text())
        value['roots'][0]['source'] = value['roots'][1]['source']
        self.registration.write_text(json.dumps(value))
        with self.assertRaises(SystemExit):
            helper.project_at(self.pair / 'bestbuds')
        self.assertIsNone(helper.WORKTREE)

    def test_source_sync_targets_only_the_registered_pair_mirror(self):
        helper = self.helper
        primary = helper.ROOT
        helper.project_at(self.pair / 'bestbuds')
        (self.pair / 'bestbuds/source.txt').write_text('agent snapshot')
        commands = []
        def execute(argv, **kwargs):
            commands.append(list(map(str, argv)))
        with helper.worker_slot(1, prepare=False), patch.object(helper, 'run', side_effect=execute), \
             patch.object(helper, 'ssh', return_value=SimpleNamespace(stdout='')) as ssh, \
             patch.object(helper, 'remote_python') as remote:
            helper.sync(helper.PROJECTS)
            target = helper.REMOTE
        copies = [args for args in commands if args[0] == 'rsync']
        self.assertEqual({str(self.pair / name) + '/' for name in helper.PROJECTS}, {args[-2] for args in copies})
        self.assertTrue(all(args[-1].startswith('fixture:' + target + '/') for args in copies))
        self.assertTrue(all(call.args[1] == target for call in remote.call_args_list))
        self.assertEqual('bestbuds', (primary / 'bestbuds/source.txt').read_text())

    def test_resume_reselects_registered_workspace_and_its_slot(self):
        import workspace_storage
        helper = self.helper
        (helper.STATE / 'logs').mkdir()
        remote = helper.BASE_REMOTE + '/.remote-dev/agent-worktrees/' + self.identity + '/slots/job-1'
        receipt = {'run_id': 'run', 'project': 'bestbuds', 'workspace_root': str(self.pair), 'remote_root': remote, 'worker_slot': 1}
        (helper.STATE / 'logs/run.json').write_text(json.dumps(receipt))
        def finish(retained, lock):
            self.assertEqual(self.pair, helper.ROOT)
            self.assertEqual(remote, helper.REMOTE)
            return 0
        with patch.object(sys, 'argv', ['remote-dev', 'resume', 'run']), \
             patch.object(workspace_storage, 'automatic'), patch.object(helper, 'finish_build', side_effect=finish):
            self.assertEqual(0, helper._main())


class WorkerSlotTest(unittest.TestCase):
    def setUp(self):
        environment = patch.dict(os.environ)
        environment.start()
        self.addCleanup(environment.stop)
        os.environ.pop('REMOTE_DEV_WORKER_SLOTS', None)
        self.addCleanup(signal.signal, signal.SIGTERM, signal.getsignal(signal.SIGTERM))

    def helper(self, temporary, slots=2):
        helper = router()
        helper.ROOT = Path(temporary).resolve() / 'local'
        helper.STATE = helper.ROOT / '.remote-dev'
        (helper.STATE / 'logs').mkdir(parents=True)
        helper.CONFIG['worker_slots'] = slots
        (helper.STATE / 'config.json').write_text(json.dumps(helper.CONFIG))
        return helper

    def test_typed_android_release_routes_to_the_worker_and_publishes_the_apk(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.PROJECTS = ['fixture']
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            worker = Path(helper.REMOTE) / 'fixture'
            checkout = helper.ROOT / 'fixture'
            task = ':appAndroid:assembleRelease'
            apk = Path('targets/appAndroid/build/outputs/apk/release/fixture.apk')
            contract = {'schema': 2, 'builds': {'fixture': '.'}, 'taskFamilies': {task: 'android'},
                        'publicOutputs': {task: [str(apk)]}}
            for root in (worker, checkout):
                hosts = root / 'build/dependeasy/remote/hosts.json'
                hosts.parent.mkdir(parents=True)
                hosts.write_text(json.dumps(contract))
            options = {'appVersionCode': 46, 'feature.enabled': False, 'flavor': 'demo-rc'}
            args = [task, '-PappVersionCode=46', '-Pfeature.enabled=false', '-Pflavor=demo-rc']
            reported = []

            def worker_call(source, *arguments, **kwargs):
                if 'supervisor' in source and 'input' in kwargs:
                    argv = shlex.split(arguments[2])
                    self.assertEqual(args, argv[-len(args):])
                    destination = worker / apk
                    destination.parent.mkdir(parents=True)
                    destination.write_bytes(b'synthetic apk')
                    return
                if 'control_unknown' in source:
                    output = '' if reported else f'> Task {task}\n'
                    reported.append(output)
                    return SimpleNamespace(stdout=json.dumps({'text': output, 'offset': len(output), 'code': 0}))
                return local_worker(source, *arguments, **kwargs)

            def build(name, relative, arguments, index, lock):
                self.assertEqual(0, index)
                return helper.build(name, relative, arguments, synchronize=False, worker_lock=lock)

            def transport(argv, **kwargs):
                if argv[0] == '/bin/cp':
                    return subprocess.run(argv, check=True, **kwargs)
                self.assertEqual('rsync', argv[0])
                return rsync_from(worker)(argv, **kwargs)

            with patch.dict(os.environ, {helper.ROUTED_GRADLE_OPTIONS: json.dumps(options)}), \
                 patch.object(helper, 'worker_admission', return_value=(True, 'fixture capacity')), \
                 patch.object(helper, 'local_capacity', return_value=(False, 'local capacity unavailable')), \
                 patch.object(helper, 'local_gradle') as local, \
                 patch.object(helper, 'slot_build', side_effect=build), \
                 patch.object(helper, 'worker_head', return_value=('fixture-head', None)), \
                 patch.object(helper, 'cache_environment', return_value={}), \
                 patch.object(helper, 'remote_python', side_effect=worker_call), \
                 patch.object(helper, 'run', side_effect=transport), \
                 contextlib.redirect_stdout(io.StringIO()):
                os.environ.pop('REMOTE_DEV_GRADLE_HOST', None)
                self.assertEqual(0, helper.scheduled_gradle('fixture', Path('.'), args))
            local.assert_not_called()
            run = helper.LAST_RUN_ID
            receipt = json.loads((helper.STATE / 'logs' / f'{run}.json').read_text())
            self.assertEqual(helper.HOST, receipt['worker'])
            self.assertEqual(options, receipt['options'])
            self.assertEqual('android', receipt['artifact_family'])
            self.assertEqual('Finished', receipt['phase'])
            self.assertEqual(b'synthetic apk', (helper.STATE / 'artifacts' / run / 'fixture' / apk).read_bytes())
            self.assertEqual(b'synthetic apk', (checkout / apk).read_bytes())

    def test_receipt_options_must_match_a_single_command_line_property(self):
        helper = router()
        with patch.dict(os.environ, {helper.ROUTED_GRADLE_OPTIONS: '{"enabled":false}'}):
            for args in ([], ['-Penabled=true'], ['-Penabled=false', '-Penabled=true']):
                with self.assertRaisesRegex(ValueError, 'enabled'):
                    helper.routed_gradle_options(args)

    def test_a_waiting_router_observes_an_added_lane_without_relaunch(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary, slots=1)
            def add_lane(_):
                (helper.STATE / 'config.json').write_text(json.dumps(dict(helper.CONFIG, worker_slots=2)))
            with (helper.STATE / 'worker-gradle.lock').open('a') as active:
                fcntl.flock(active, fcntl.LOCK_EX)
                with patch.object(helper, 'worker_admission', return_value=(True, 'fixture capacity')) as admission, \
                     patch.object(helper, 'slot_build', return_value=0) as build, \
                     patch.object(helper.time, 'sleep', side_effect=add_lane) as pause, \
                     contextlib.redirect_stdout(io.StringIO()):
                    self.assertEqual(0, helper.queued_worker_gradle('bestbuds', '.', ['help']))
            self.assertEqual(1, helper.CONFIG['worker_slots'])
            pause.assert_called_once_with(5)
            admission.assert_called_once_with(1)
            self.assertEqual(1, build.call_args.args[3])

    def test_a_removed_lane_stops_new_admission_without_releasing_active_work(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary, slots=2)
            with (helper.STATE / 'worker-gradle.lock').open('a') as active:
                fcntl.flock(active, fcntl.LOCK_EX)
                with patch.object(helper, 'worker_admission', return_value=(True, 'fixture capacity')) as admission:
                    claimed, _ = helper.claim_worker_slot()
                    self.assertEqual(1, claimed[0])
                    claimed[1].close()
                    admission.reset_mock()
                    (helper.STATE / 'config.json').write_text(json.dumps(dict(helper.CONFIG, worker_slots=1)))
                    claimed, reason = helper.claim_worker_slot()
                    self.assertIsNone(claimed)
                    self.assertIn('occupied', reason)
                    admission.assert_not_called()
                    with (helper.STATE / 'worker-gradle.lock').open('a') as observed:
                        with self.assertRaises(BlockingIOError):
                            fcntl.flock(observed, fcntl.LOCK_EX | fcntl.LOCK_NB)

    def test_explicit_lane_override_is_retained_and_invalid_current_counts_refuse_admission(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary, slots=1)
            (helper.STATE / 'config.json').write_text(json.dumps(dict(helper.CONFIG, worker_slots=4)))
            with patch.object(helper, 'worker_admission') as admission:
                with self.assertRaisesRegex(ValueError, 'between 1 and 3'):
                    helper.claim_worker_slot()
                admission.assert_not_called()
            with patch.dict(os.environ, {'REMOTE_DEV_WORKER_SLOTS': '2'}):
                self.assertEqual(2, helper.worker_slot_count())
            with patch.dict(os.environ, {'REMOTE_DEV_WORKER_SLOTS': '4'}):
                with self.assertRaisesRegex(ValueError, 'between 1 and 3'):
                    helper.worker_slot_count()

    def test_a_second_job_runs_in_a_free_worker_slot_while_the_first_holds_the_worker(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            claimed = []
            def build_in_slot(name, relative, args, index, lock):
                with (helper.STATE / 'worker-slot-1.lock').open('a') as other:
                    with self.assertRaises(BlockingIOError):
                        fcntl.flock(other, fcntl.LOCK_EX | fcntl.LOCK_NB)
                claimed.append(index)
                return 0
            with (helper.STATE / 'worker-gradle.lock').open('a') as first:
                fcntl.flock(first, fcntl.LOCK_EX)
                with patch.object(helper, 'worker_admission', return_value=(True, 'fixture capacity')) as admission, \
                     patch.object(helper, 'slot_build', side_effect=build_in_slot), \
                     patch.object(helper.time, 'sleep') as pause:
                    self.assertEqual(0, helper.queued_worker_gradle('bestbuds', '.', [':engine:jvmTest']))
            self.assertEqual([1], claimed)
            admission.assert_called_once_with(1)
            pause.assert_not_called()
            with (helper.STATE / 'worker-slot-1.lock').open('a') as released:
                fcntl.flock(released, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with patch.object(helper, 'worker_admission', side_effect=[(False, 'unfinished job'), (True, 'fixture capacity')]) as admission, \
                 patch.object(helper, 'slot_build', side_effect=build_in_slot):
                self.assertEqual(0, helper.queued_worker_gradle('bestbuds', '.', [':engine:jvmTest']))
            self.assertEqual([1, 1], claimed)
            self.assertEqual([0, 1], [call.args[0] for call in admission.call_args_list])

    def test_one_slot_keeps_the_single_worker_queue(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary, slots=1)
            answers = iter([None, None, 3])
            output = io.StringIO()
            with (helper.STATE / 'worker-gradle.lock').open('a') as first:
                fcntl.flock(first, fcntl.LOCK_EX)
                with patch.object(helper, 'worker_admission') as admission, \
                     patch.object(helper, 'slot_build') as slot, \
                     patch.object(helper.time, 'sleep') as pause, contextlib.redirect_stdout(output):
                    self.assertEqual(3, helper.queued_worker_gradle('bestbuds', '.', ['help'], lambda: next(answers)))
            admission.assert_not_called()
            slot.assert_not_called()
            self.assertEqual(2, pause.call_count)
            self.assertEqual(1, output.getvalue().count('Both build hosts are occupied'))

    def test_an_unreachable_worker_ends_the_wait_with_its_reason(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            sandboxed = (False, 'worker capacity unavailable (ssh: connect to host m1-worker port 22: Operation not permitted)')
            with patch.object(helper, 'worker_admission', return_value=sandboxed), \
                 patch.object(helper, 'slot_build') as slot, \
                 patch.object(helper.time, 'sleep') as pause, contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(SystemExit) as stopped:
                    helper.queued_worker_gradle('bestbuds', '.', [':engine:jvmTest'])
            self.assertIn('sandbox', str(stopped.exception.code))
            slot.assert_not_called()
            pause.assert_not_called()
            clock = iter([0.0, 0.0, 300.0, 700.0])
            with patch.object(helper, 'worker_admission', return_value=(False, 'worker capacity unavailable (Connection timed out)')), \
                 patch.object(helper.time, 'monotonic', side_effect=lambda: next(clock)), \
                 patch.object(helper.time, 'sleep') as pause, contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(SystemExit) as stopped:
                    helper.queued_worker_gradle('bestbuds', '.', [':engine:jvmTest'])
            self.assertIn('unreachable for 10 minutes', str(stopped.exception.code))
            self.assertEqual(2, pause.call_count)
            with patch.object(helper, 'worker_admission', side_effect=[(False, 'worker capacity unavailable (Connection timed out)'),
                                                                       (False, 'worker capacity unavailable (Connection timed out)'),
                                                                       (True, 'fixture capacity'), (True, 'fixture capacity')]), \
                 patch.object(helper, 'slot_build', return_value=0), \
                 patch.object(helper.time, 'sleep'), contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(0, helper.queued_worker_gradle('bestbuds', '.', [':engine:jvmTest']))

    def test_worker_admission_reports_why_the_worker_cannot_be_reached(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            refused = subprocess.CalledProcessError(255, 'ssh', stderr='banner\nssh: connect to host m1-worker port 22: Operation not permitted\n')
            with patch.object(helper, 'remote_python', side_effect=refused):
                admitted, reason = helper.worker_admission(1)
            self.assertFalse(admitted)
            self.assertEqual('worker capacity unavailable (ssh: connect to host m1-worker port 22: Operation not permitted)', reason)

    def test_worker_admission_needs_free_memory_disk_and_an_idle_slot(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            gib = 1024 ** 3
            for index, observed, admitted, reason in (
                    (1, f'35 {100 * gib} 0', False, 'memory free'),
                    (1, f'80 {10 * gib} 0', False, 'disk free'),
                    (1, f'80 {100 * gib} 1', False, 'unfinished job'),
                    (1, f'80 {100 * gib} 0', True, '80% worker memory free'),
                    (0, f'35 {10 * gib} 0', True, '35% worker memory free'),
                    (0, f'80 {100 * gib} 1', False, 'unfinished job')):
                with self.subTest(observed=observed), \
                     patch.object(helper, 'remote_python', return_value=SimpleNamespace(stdout=observed)) as remote:
                    result, detail = helper.worker_admission(index)
                    self.assertEqual(admitted, result)
                    self.assertIn(reason, detail)
                    self.assertEqual(helper.slot_remote(index) + '/.remote-dev/gradle.lock',
                                     remote.call_args.args[2])
            with patch.object(helper, 'remote_python', side_effect=subprocess.CalledProcessError(255, 'ssh')):
                self.assertFalse(helper.worker_admission(1)[0])
            with (helper.STATE / 'worker-gradle.lock').open('a') as first:
                fcntl.flock(first, fcntl.LOCK_EX)
                with patch.object(helper, 'worker_admission', return_value=(False, 'fixture memory')):
                    claimed, reason = helper.claim_worker_slot()
                self.assertIsNone(claimed)
                self.assertIn('fixture memory', reason)
                with (helper.STATE / 'worker-slot-1.lock').open('a') as released:
                    fcntl.flock(released, fcntl.LOCK_EX | fcntl.LOCK_NB)

    def test_slot_job_runs_its_own_wrapper_lock_and_job_folder(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            (helper.ROOT / 'reaktor').mkdir()
            (helper.ROOT / 'reaktor/gradlew').touch()
            helper.CONFIG['java_home'] = '/fixture/java'
            slot = helper.BASE_REMOTE + '/.remote-dev/slots/job-1'
            with patch.dict(os.environ, {}, clear=True), \
                 patch.object(helper, 'cache_environment', return_value={}), \
                 patch.object(helper, 'remote_python') as remote, \
                 patch.object(helper, 'finish_build', return_value=0) as finish:
                with helper.worker_slot(1, 'changed-files', prepare=False):
                    self.assertEqual(0, helper.build('reaktor', '.', ['help'], synchronize=False))
            payload = json.loads(remote.call_args.kwargs['input'])['environment']
            command = remote.call_args.args[3]
            receipt = finish.call_args.args[0]
            self.assertEqual(slot + '/.remote-dev', payload['REMOTE_DEV_JOB_ROOT'])
            self.assertEqual(slot + '/.remote-dev', payload['REMOTE_DEV_LOCK_ROOT'])
            self.assertEqual(slot, remote.call_args.args[1])
            self.assertIn(slot + '/.remote-dev/run-gradle', command)
            self.assertIn('--max-workers=6', command)
            self.assertEqual((1, 'changed-files', slot), (receipt['worker_slot'], receipt['publication'], receipt['remote_root']))
            self.assertIsInstance(receipt['source_epoch'], float)
            self.assertEqual((helper.BASE_REMOTE, None, None, None),
                             (helper.REMOTE, helper.LOCK_ROOT, helper.SLOT, helper.PUBLICATION))

    def test_slot_sync_waits_only_for_its_own_unfinished_job(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            with patch.object(helper, 'ssh') as ssh:
                with helper.worker_slot(2, prepare=False):
                    helper.sync([])
                helper.sync([])
            self.assertIn(helper.BASE_REMOTE + '/.remote-dev/slots/job-2/.remote-dev/gradle.lock', ssh.call_args_list[0].args[0])
            self.assertIn(helper.BASE_REMOTE + '/.remote-dev/gradle.lock ', ssh.call_args_list[1].args[0])

    def test_changed_files_pull_takes_this_jobs_outputs_whole_distributions_and_missing_files(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.REMOTE) / 'bestbuds'
            def write(relative):
                file = base / relative
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text('worker')
            for relative in ('build/libs/kept.jar', 'build/libs/missing.jar', 'build/agent-dist/lib/stale.jar',
                             'cloud/build/observability-dist/lib/stale.jar',
                             'build/compose/binaries/main/app/Hangar.app/Contents/Info.plist'):
                write(relative)
            hosts = base / 'build/dependeasy/remote/hosts.json'
            hosts.parent.mkdir(parents=True)
            hosts.write_text(json.dumps({'schema': 2, 'distributionDirectories': ['cloud/build/observability-dist']}))
            local = helper.ROOT / 'bestbuds'
            (local / 'build/libs').mkdir(parents=True)
            (local / 'build/libs/kept.jar').write_text('local')
            (local / 'build/compose/binaries/main/app').mkdir(parents=True)
            time.sleep(0.05)
            since = time.time()
            time.sleep(0.05)
            write('build/libs/fresh.jar')
            write('build/agent-dist/lib/fresh.jar')
            write('cloud/build/observability-dist/lib/fresh.jar')
            unverified = {}
            with patch.object(helper, 'remote_python', side_effect=local_worker), \
                 patch.object(helper, 'run', side_effect=rsync_from(base)):
                files = helper.pull('bestbuds', 'slot-run', family='all', agent_distribution=True, publish=False,
                                    since=since, unverified=unverified)
            self.assertEqual({'build/libs/fresh.jar', 'build/libs/missing.jar', 'build/agent-dist/lib/',
                              'build/agent-dist/lib/fresh.jar', 'build/agent-dist/lib/stale.jar',
                              'cloud/build/observability-dist/', 'cloud/build/observability-dist/lib/',
                              'cloud/build/observability-dist/lib/fresh.jar', 'cloud/build/observability-dist/lib/stale.jar',
                              'build/dependeasy/remote/hosts.json'}, set(files))
            self.assertEqual({'bestbuds': ['build/dependeasy/remote/hosts.json', 'build/libs/missing.jar']}, unverified)
            release = 'build/dependeasy/release/fixture.json'
            write(release)
            (local / release).parent.mkdir(parents=True)
            (local / release).write_text('old checkout')
            hosts = base / 'build/dependeasy/remote/hosts.json'
            hosts.parent.mkdir(exist_ok=True)
            hosts.write_text(json.dumps({'schema': 2, 'publicOutputs': {':apple:release': [release]},
                                         'outputRoots': {'metadata': []}, 'kotlinExports': []}))
            time.sleep(0.05)
            since = time.time()
            time.sleep(0.05)
            for observed, successful, expected in (([], True, False), ([':apple:release'], False, False), ([':apple:release'], True, True)):
                with patch.object(helper, 'remote_python', side_effect=local_worker), patch.object(helper, 'run', side_effect=rsync_from(base)):
                    review = {}
                    files = helper.pull('bestbuds', 'public-output', successful=successful, family='metadata',
                                        publish=False, since=since, unverified=review, observed_tasks=observed)
                self.assertEqual(expected, release in files)
                self.assertNotIn(release, review.get('bestbuds', []))
            helper.publish_artifacts('bestbuds', 'public-output', files, True, since)
            self.assertEqual('worker', (local / release).read_text())

    def test_pull_uses_the_checkout_layout_for_reaktor_artifacts(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            slot = Path(temporary).resolve() / 'worker'
            base = slot / 'reaktor'
            local = helper.ROOT / 'reaktor'
            scripts = ('plane-origin/reaktor-core/build.gradle.kts',
                       'plane-views/compose-flow/build.gradle.kts', 'reaktor-flat/build.gradle')
            for script in scripts:
                (local / script).parent.mkdir(parents=True)
                (local / script).touch()
            old = ('reaktor-core/ts/dist/core.js', 'compose-flow/build/reports/index.html',
                   'reaktor-tooling/build/libs/tooling.jar', 'dependeasy/gradle/build/test-results/TEST.xml')
            current = ('plane-origin/reaktor-core/ts/dist/core.js', 'plane-views/compose-flow/build/reports/index.html',
                       'reaktor-flat/build/libs/flat.jar', 'build/libs/root.jar', 'tools/example/dist/index.js')
            for relative in (*old, *current, 'reaktor-core/build.gradle.kts'):
                (base / relative).parent.mkdir(parents=True, exist_ok=True)
                (base / relative).write_text(relative)
            contract = base / 'build/dependeasy/remote/hosts.json'
            contract.parent.mkdir(parents=True)
            contract.write_text(json.dumps({'schema': 2, 'publicOutputs': {':legacy': [old[0]]}}))

            files = helper.pull('reaktor', 'plane-layout', publish=False, since=time.time() + 60,
                                observed_tasks=[':legacy'], local_slot=slot)
            self.assertEqual({*current, 'build/dependeasy/remote/hosts.json'}, set(files))
            self.assertEqual([], helper.publish_artifacts('reaktor', 'plane-layout', files, True))
            for relative in current:
                self.assertEqual(relative, (local / relative).read_text())
            for relative in old:
                self.assertFalse((local / relative).exists(), relative)

    def test_resume_withholds_flat_reaktor_paths_in_old_snapshots(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            local = helper.ROOT / 'reaktor'
            project = 'plane-platform/reaktor-web'
            (local / project).mkdir(parents=True)
            (local / project / 'build.gradle.kts').touch()
            snapshot = helper.STATE / 'artifacts/old-layout/reaktor'
            current = f'{project}/build/reports/check.txt'
            old = 'reaktor-web/js/dist/index.js'
            for relative in (current, old):
                (snapshot / relative).parent.mkdir(parents=True)
                (snapshot / relative).write_text(relative)

            self.assertEqual([old], helper.publish_artifacts('reaktor', 'old-layout', [current, old], True))
            self.assertEqual(current, (local / current).read_text())
            self.assertFalse((local / 'reaktor-web').exists())
            self.assertTrue((snapshot / old).is_file())

    def test_pull_and_resume_skip_retired_artifact_roots(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            slot = Path(temporary).resolve() / 'worker'
            project = helper.ROOT / 'product'
            project.mkdir(exist_ok=True)
            old = 'targets/site/dist/index.html'
            current = 'targets/other/dist/index.html'
            (helper.ROOT / '.dependeasy-ownership.json').write_text(json.dumps({
                'retiredArtifactRoots': {'product': ['targets/site']},
            }))
            for relative in (old, current):
                file = slot / 'product' / relative
                file.parent.mkdir(parents=True)
                file.write_text(relative)

            files = helper.pull('product', 'active', publish=False, since=time.time() + 60, local_slot=slot)
            self.assertEqual([current], files)
            snapshot = helper.STATE / 'artifacts' / 'active' / 'product' / old
            snapshot.parent.mkdir(parents=True)
            snapshot.write_text(old)
            self.assertEqual([old], helper.publish_artifacts('product', 'active', [*files, old], True))
            self.assertEqual(current, (project / current).read_text())
            self.assertFalse((project / 'targets/site').exists())

    def test_flat_reaktor_checkout_keeps_its_artifact_locations(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            slot = Path(temporary).resolve() / 'worker'
            local = helper.ROOT / 'reaktor'
            files = ('reaktor-core/build/reports/check.txt', 'dependeasy/gradle/build/reports/check.txt')
            for relative in ('reaktor-core/build.gradle.kts', 'dependeasy/settings.gradle.kts'):
                (local / relative).parent.mkdir(parents=True)
                (local / relative).touch()
            for relative in files:
                artifact = slot / 'reaktor' / relative
                artifact.parent.mkdir(parents=True)
                artifact.write_text(relative)

            manifest = helper.pull('reaktor', 'flat-layout', publish=False, since=time.time() + 60, local_slot=slot)
            self.assertEqual(set(files), set(manifest))
            self.assertEqual([], helper.publish_artifacts('reaktor', 'flat-layout', manifest, True))
            for relative in files:
                self.assertEqual(relative, (local / relative).read_text())

    def test_older_sources_never_replace_a_newer_runs_outputs_and_distributions_move_whole(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            def stage(run_id, files):
                contract = helper.STATE / 'artifacts' / run_id / 'bestbuds/build/dependeasy/remote/hosts.json'
                contract.parent.mkdir(parents=True)
                contract.write_text(json.dumps({'schema': 2, 'distributionDirectories': ['cloud/build/custom-runtime']}))
                for relative, text in files.items():
                    file = helper.STATE / 'artifacts' / run_id / 'bestbuds' / relative
                    file.parent.mkdir(parents=True, exist_ok=True)
                    file.write_text(text)
                return [*files, 'cloud/build/custom-runtime/']
            newer = stage('newer', {'build/libs/shared.jar': 'newer', 'cloud/build/custom-runtime/lib/a.jar': 'newer'})
            older = stage('older', {'build/libs/shared.jar': 'older', 'build/libs/only-older.jar': 'older',
                                    'cloud/build/custom-runtime/lib/a.jar': 'older', 'cloud/build/custom-runtime/lib/b.jar': 'older'})
            self.assertEqual([], helper.publish_artifacts('bestbuds', 'newer', newer, True, 200.0))
            withheld = helper.publish_artifacts('bestbuds', 'older', older, True, 100.0)
            self.assertEqual({'build/libs/shared.jar', 'cloud/build/custom-runtime/lib/a.jar', 'cloud/build/custom-runtime/lib/b.jar',
                              'cloud/build/custom-runtime/'}, set(withheld))
            local = helper.ROOT / 'bestbuds'
            self.assertEqual('newer', (local / 'build/libs/shared.jar').read_text())
            self.assertEqual('older', (local / 'build/libs/only-older.jar').read_text())
            self.assertEqual(['a.jar'], sorted(path.name for path in (local / 'cloud/build/custom-runtime/lib').iterdir()))
            self.assertEqual('newer', (local / 'cloud/build/custom-runtime/lib/a.jar').read_text())
            replacement = stage('replacement', {'cloud/build/custom-runtime/lib/b.jar': 'replacement'})
            self.assertEqual([], helper.publish_artifacts('bestbuds', 'replacement', replacement, True))
            self.assertEqual(['b.jar'], sorted(path.name for path in (local / 'cloud/build/custom-runtime/lib').iterdir()))

    def test_web_bundles_publish_whole_and_up_to_date_producers_repair_stale_local_chunks(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.REMOTE) / 'bestbuds'
            bundle = 'targets/site/dist'
            contract = base / 'build/dependeasy/remote/hosts.json'
            contract.parent.mkdir(parents=True)
            policy = {'schema': 2, 'bundleDirectories': [bundle],
                      'publicOutputs': {':site:bundle': [bundle]}}
            contract.write_text(json.dumps(policy))
            for relative, content in {'index.html': 'current', 'assets/index-current.js': 'current',
                                      'assets/vendor.js': 'unchanged dependency'}.items():
                file = base / bundle / relative
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text(content)
            local = helper.ROOT / 'bestbuds' / bundle
            (local / 'assets').mkdir(parents=True)
            (local / 'assets/index-old.js').write_text('obsolete')
            time.sleep(0.05)
            since = time.time()
            time.sleep(0.05)
            # Every producer file predates this run: the successful UP-TO-DATE task
            # still proves ownership of the complete bundle, including empty dirs.
            with patch.object(helper, 'remote_python', side_effect=local_worker), \
                 patch.object(helper, 'run', side_effect=rsync_from(base)):
                files = helper.pull('bestbuds', 'bundle', family='web', publish=False,
                                    since=since, observed_tasks=[':site:bundle'])
            self.assertIn(bundle + '/', files)
            self.assertIn(bundle + '/assets/vendor.js', files)
            self.assertEqual([], helper.publish_artifacts('bestbuds', 'bundle', files, True, since))
            self.assertFalse((local / 'assets/index-old.js').exists())
            self.assertEqual('current', (local / 'index.html').read_text())
            self.assertEqual(['index-current.js', 'vendor.js'], sorted(p.name for p in (local / 'assets').iterdir()))
            older = helper.STATE / 'artifacts/older/bestbuds'
            shutil.copytree(base, older)
            (older / bundle / 'assets/index-current.js').write_text('old run')
            held = helper.publish_artifacts('bestbuds', 'older', files, True, since - 1)
            self.assertIn(bundle + '/', held)
            self.assertEqual('current', (local / 'assets/index-current.js').read_text())
            time.sleep(0.05)
            next_sync = time.time()
            time.sleep(0.05)
            (local / 'assets/index-new-local.js').write_text('new local build')
            held = helper.publish_artifacts('bestbuds', 'older', files, True, next_sync)
            self.assertIn(bundle + '/', held)
            self.assertEqual('new local build', (local / 'assets/index-new-local.js').read_text())
            for invalid in ('', '.', '../source', '/source'):
                contract.write_text(json.dumps(dict(policy, bundleDirectories=[invalid])))
                with self.assertRaises(ValueError):
                    helper.distribution_markers(base)
                with patch.object(helper, 'remote_python', side_effect=local_worker), self.assertRaises(subprocess.CalledProcessError):
                    helper.pull('bestbuds', 'invalid-bundle', family='web', publish=False)
            (base / 'linked').symlink_to(base / 'targets', target_is_directory=True)
            contract.write_text(json.dumps(dict(policy, bundleDirectories=['linked/site/dist'])))
            with self.assertRaisesRegex(ValueError, 'traverse a link'):
                helper.distribution_markers(base)

    def test_unverified_copy_never_replaces_a_file_the_checkout_gained(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            snapshot = helper.STATE / 'artifacts/run/bestbuds/build/libs'
            snapshot.mkdir(parents=True)
            (snapshot / 'old.jar').write_text('worker')
            (snapshot / 'gone.jar').write_text('worker')
            local = helper.ROOT / 'bestbuds/build/libs'
            local.mkdir(parents=True)
            (local / 'old.jar').write_text('local')
            files = ['build/libs/old.jar', 'build/libs/gone.jar']
            self.assertEqual(['build/libs/old.jar'], helper.publish_artifacts('bestbuds', 'run', files, True, 300.0, files))
            self.assertEqual('local', (local / 'old.jar').read_text())
            self.assertEqual('worker', (local / 'gone.jar').read_text())
            fresh = helper.STATE / 'artifacts/fresh/bestbuds/build/libs'
            fresh.mkdir(parents=True)
            (fresh / 'gone.jar').write_text('fresh')
            self.assertEqual([], helper.publish_artifacts('bestbuds', 'fresh', ['build/libs/gone.jar'], True, 1.0))
            self.assertEqual('fresh', (local / 'gone.jar').read_text())

    def test_copy_back_never_restores_classes_this_checkout_no_longer_has(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.REMOTE) / 'bestbuds'
            removed = 'build/classes/kotlin/jvm/test/dev/shibasis/GraphCanvasMotionTest.class'
            for relative in (removed, 'build/libs/missing.jar'):
                file = base / relative
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text('17 Oct')
            (helper.ROOT / 'bestbuds').mkdir(parents=True)
            time.sleep(0.05)
            since = time.time()
            unverified = {}
            with patch.object(helper, 'remote_python', side_effect=local_worker), \
                 patch.object(helper, 'run', side_effect=rsync_from(base)):
                files = helper.pull('bestbuds', 'run', family='all', publish=False, since=since, unverified=unverified)
            self.assertNotIn(removed, files)
            self.assertEqual({'bestbuds': ['build/libs/missing.jar']}, unverified)

    def test_a_worker_run_never_replaces_what_this_mac_wrote_after_its_sources_were_synced(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            library = 'modules/app/build/dependeasy/kotlin/library/Manna-app.mjs'
            local = helper.ROOT / 'manna' / library
            def publish(run_id, text, synced):
                file = helper.STATE / 'artifacts' / run_id / 'manna' / library
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_text(text)
                return helper.publish_artifacts('manna', run_id, [library], True, synced)
            def moment():
                time.sleep(0.05)
                at = time.time()
                time.sleep(0.05)
                return at
            self.assertEqual([], publish('earlier', 'earlier worker', moment()))
            deploy = moment()
            local.write_text('local build')
            self.assertEqual([library], publish('deploy', 'older worker', deploy))
            self.assertEqual('local build', local.read_text())
            self.assertEqual([], publish('later', 'later worker', moment()))
            self.assertEqual('later worker', local.read_text())
            slow, quick = moment(), moment()
            self.assertEqual([], publish('slow', 'synced first', slow))
            self.assertEqual([], publish('quick', 'synced second', quick))
            self.assertEqual('synced second', local.read_text())
            self.assertEqual([library], publish('stale', 'synced before quick', slow))
            self.assertEqual('synced second', local.read_text())

    def test_slot_collection_uses_the_worker_job_start_and_trims_a_full_disk(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            receipt = {'project': 'bestbuds', 'run_id': 'run', 'tasks': ['help'], 'remote_tasks': ['help'],
                       'log': str(helper.STATE / 'gradle.log'), 'publication': 'changed-files', 'source_epoch': 50.0}
            responses = [SimpleNamespace(stdout=json.dumps({'text': text, 'offset': 1, 'code': 0, 'started': 123.5}))
                         for text in ('x', '')]
            def pull(name, run_id, *args, since=None, unverified=None, **kwargs):
                unverified[name] = ['build/libs/missing.jar']
                return ['build/libs/missing.jar']
            with helper.worker_slot(1, 'changed-files', prepare=False), \
                 patch.object(helper, 'remote_python', side_effect=responses), \
                 patch.object(helper, 'composite_artifacts', return_value=({}, ['bestbuds'], {}, {})), \
                 patch.object(helper, 'pull', side_effect=pull) as collect, \
                 patch.object(helper, 'pull_xcode_resources', return_value=[]), \
                 patch.object(helper, 'trim_worker_slot', return_value=4) as trim, \
                 patch.object(helper, 'publish_artifacts', return_value=[]) as publish:
                self.assertEqual(0, helper.finish_build(receipt))
            self.assertEqual(123.5, collect.call_args.kwargs['since'])
            self.assertEqual(123.5, collect.call_args.kwargs['report_since'])
            trim.assert_called_once_with(helper.BASE_REMOTE + '/.remote-dev/slots/job-1', helper.worker_disk_floor())
            publish.assert_called_once_with('bestbuds', 'run', ['build/libs/missing.jar'], True, 50.0, ['build/libs/missing.jar'])
            saved = json.loads((helper.STATE / 'logs/run.json').read_text())
            self.assertEqual((4, {'bestbuds': 1}), (saved['worker_slot_trimmed'], saved['unverified_copies']))

    def test_resume_returns_to_the_receipts_slot(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            slot = helper.BASE_REMOTE + '/.remote-dev/slots/job-1'
            receipt = {'run_id': 'run', 'project': 'bestbuds', 'remote_root': slot, 'worker_slot': 1,
                       'publication': 'changed-files', 'workspace_root': str(helper.ROOT)}
            (helper.STATE / 'logs/run.json').write_text(json.dumps(receipt))
            seen = []
            def finish(saved, lock):
                with (helper.STATE / 'worker-slot-1.lock').open('a') as other:
                    with self.assertRaises(BlockingIOError):
                        fcntl.flock(other, fcntl.LOCK_EX | fcntl.LOCK_NB)
                seen.append((helper.REMOTE, helper.LOCK_ROOT, helper.SLOT, helper.PUBLICATION))
                return 0
            with patch.object(sys, 'argv', ['remote-dev', 'resume', 'run']), \
                 patch('workspace_storage.automatic'), \
                 patch.object(helper, 'finish_build', side_effect=finish):
                self.assertEqual(0, helper._main())
            self.assertEqual([(slot, slot + '/.remote-dev', 1, 'changed-files')], seen)
            receipt['remote_root'] = helper.BASE_REMOTE
            (helper.STATE / 'logs/run.json').write_text(json.dumps(receipt))
            with patch.object(sys, 'argv', ['remote-dev', 'resume', 'run']), patch('workspace_storage.automatic'), \
                 self.assertRaisesRegex(SystemExit, 'outside its slot'):
                helper._main()

    def test_resume_takes_over_only_a_run_whose_router_exited_with_its_outputs_staged(self):
        import workspace_storage
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            router_process = subprocess.Popen(['/bin/sleep', '30'])
            saved = helper.STATE / 'logs/run.json'
            receipt = {'run_id': 'run', 'project': 'bestbuds', 'remote_root': helper.BASE_REMOTE,
                       'workspace_root': str(helper.ROOT), 'exit_code': 0,
                       'owner': workspace_storage.run_owner(router_process.pid),
                       'pending_publications': [['bestbuds', ['app.apk']]]}
            saved.write_text(json.dumps(receipt))
            def resume():
                with patch.object(sys, 'argv', ['remote-dev', 'resume', 'run']), patch('workspace_storage.automatic'), \
                     patch.object(helper, 'finish_build', return_value=0) as finish:
                    try:
                        return helper._main(), finish.call_args
                    except ValueError as error:
                        return str(error), finish.call_args
            try:
                self.assertEqual(('Run run still belongs to process %d; wait for it instead of resuming' % router_process.pid, None), resume())
            finally:
                router_process.kill()
                router_process.wait()
            saved.write_text(json.dumps(dict(receipt, abandoned='2026-10-24T12:00:00')))
            self.assertEqual(('The staged outputs of run run expired after its router exited; build again', None), resume())
            (helper.STATE / 'artifacts/run/bestbuds').mkdir(parents=True)
            code, call = resume()
            self.assertEqual(0, code)
            claimed = call.args[0]
            self.assertEqual(os.getpid(), claimed['owner']['pid'])
            self.assertNotIn('abandoned', claimed)
            self.assertEqual(claimed, json.loads(saved.read_text()))

    def test_a_worker_receipt_names_the_router_that_owns_it(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            (helper.ROOT / 'reaktor').mkdir()
            (helper.ROOT / 'reaktor/gradlew').touch()
            helper.CONFIG['java_home'] = '/fixture/java'
            with patch.dict(os.environ, {}, clear=True), \
                 patch.object(helper, 'cache_environment', return_value={}), \
                 patch.object(helper, 'remote_python') as worker, \
                 patch.object(helper, 'finish_build', return_value=0) as finish:
                helper.REMOTE = helper.BASE_REMOTE + '/.remote-dev/slots/job-1'
                self.assertEqual(0, helper.build('reaktor', '.', ['help'], synchronize=False))
            self.assertEqual(helper.BASE_REMOTE,
                             json.loads(worker.call_args.kwargs['input'])['environment']['DEPENDEASY_NATIVE_SEED_ROOT'])
            [saved] = (helper.STATE / 'logs').glob('*.json')
            owner = json.loads(saved.read_text())['owner']
            self.assertEqual(os.getpid(), owner['pid'])
            self.assertTrue(owner['started'])
            self.assertEqual(owner, finish.call_args.args[0]['owner'])

    def test_new_slot_is_seeded_from_worker_sources_without_outputs_or_stale_git_locks(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.BASE_REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.BASE_REMOTE)
            project = base / 'reaktor'
            (project / 'src').mkdir(parents=True)
            (project / 'src/Main.kt').write_text('fun main() {}')
            (project / 'build/classes').mkdir(parents=True)
            (project / 'build/classes/Main.class').write_text('output')
            subprocess.run(['git', 'init', '--quiet', str(project)], check=True)
            subprocess.run(['git', '-C', str(project), '-c', 'user.name=fixture', '-c', 'user.email=fixture@example.com',
                            'commit', '--quiet', '--allow-empty', '-m', 'fixture'], check=True)
            (project / '.git/index.lock').write_text('')
            broken = base / 'manna'
            (broken / 'src').mkdir(parents=True)
            subprocess.run(['git', 'init', '--quiet', str(broken)], check=True)
            branch = (broken / '.git/HEAD').read_text().split()[-1]
            (broken / '.git' / branch).write_text('1' * 40 + '\n')
            state = base / '.remote-dev'
            state.mkdir()
            (state / 'run-gradle').write_text('#!/bin/bash\n')
            (state / 'reaktor.source.json').write_text('["src/Main.kt"]')
            helper.PROJECTS = ['reaktor', 'manna']
            slot = base / '.remote-dev/slots/job-1'
            with patch.object(helper, 'remote_python', side_effect=local_worker):
                helper.prepare_slot(str(slot))
                (slot / 'reaktor/src/Main.kt').write_text('changed in slot')
                helper.prepare_slot(str(slot))
            head = lambda path: subprocess.check_output(['git', '-C', str(path), 'rev-parse', 'HEAD'], text=True)
            self.assertEqual(head(project), head(slot / 'reaktor'))
            self.assertEqual('changed in slot', (slot / 'reaktor/src/Main.kt').read_text())
            self.assertFalse((slot / 'reaktor/build').exists())
            self.assertFalse((slot / 'reaktor/.git/index.lock').exists())
            self.assertTrue((slot / 'manna/src').is_dir())
            self.assertFalse((slot / 'manna/.git').exists())
            self.assertEqual('#!/bin/bash\n', (slot / '.remote-dev/run-gradle').read_text())
            self.assertEqual('["src/Main.kt"]', (slot / '.remote-dev/reaktor.source.json').read_text())
            self.assertTrue((slot / '.remote-dev/jobs').is_dir())

    def test_product_layout_slot_keeps_absorbed_submodules_and_refuses_a_store_outside_it(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.BASE_REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.BASE_REMOTE)
            def git(directory, *args):
                return subprocess.check_output(['git', '-C', str(directory), '-c', 'user.name=Fixture',
                                                '-c', 'user.email=fixture@example.test', *args], text=True).strip()
            sdk = Path(temporary).resolve() / 'sdk'
            sdk.mkdir()
            (sdk / 'S.kt').write_text('sdk')
            git(sdk, 'init', '-q')
            git(sdk, 'add', '.')
            git(sdk, 'commit', '-qm', 'sdk')
            project = base / 'reaktor'
            (project / 'src').mkdir(parents=True)
            (project / 'src/Main.kt').write_text('fun main() {}')
            git(project, 'init', '-q')
            git(project, 'add', '.')
            git(project, 'commit', '-qm', 'reaktor')
            git(project, '-c', 'protocol.file.allow=always', 'submodule', 'add', '-q', str(sdk), 'vendor/sdk')
            git(project, 'commit', '-qm', 'sdk')
            (base / '.remote-dev').mkdir()
            helper.PROJECTS = ['reaktor']
            slot = base / '.remote-dev/slots/job-1'
            with patch.object(helper, 'remote_python', side_effect=local_worker):
                helper.prepare_slot(str(slot))
            self.assertTrue((slot / 'reaktor/vendor/sdk/.git').is_file())
            self.assertEqual((slot / 'reaktor/.git/modules/vendor/sdk').resolve(),
                             Path(git(slot / 'reaktor/vendor/sdk', 'rev-parse', '--absolute-git-dir')).resolve())
            self.assertEqual(git(sdk, 'rev-parse', 'HEAD'), git(slot / 'reaktor/vendor/sdk', 'rev-parse', 'HEAD'))
            (base / 'manna/vendor/x').mkdir(parents=True)
            (base / 'manna/vendor/x/.git').write_text(f'gitdir: {project}/.git/modules/vendor/sdk\n')
            helper.PROJECTS = ['reaktor', 'manna']
            with patch.object(helper, 'remote_python', side_effect=lambda *args, **kwargs:
                              local_worker(*args, stderr=subprocess.PIPE, **kwargs)), \
                    self.assertRaises(subprocess.CalledProcessError) as caught:
                helper.prepare_slot(str(slot))
            self.assertIn(f'{base}/manna/vendor/x/.git is a gitfile whose Git store the slot does not get',
                          caught.exception.stderr.decode())
            self.assertFalse((slot / 'manna').exists())

    def test_product_layout_slot_drops_the_root_store_and_reseeds_root_layout_copies(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.BASE_REMOTE = str(Path(temporary).resolve() / 'worker')
            base = Path(helper.BASE_REMOTE)
            project = base / 'reaktor'
            (project / 'src').mkdir(parents=True)
            (project / 'src/Main.kt').write_text('product layout')
            subprocess.run(['git', 'init', '--quiet', str(project)], check=True)
            subprocess.run(['git', '-C', str(project), '-c', 'user.name=fixture', '-c', 'user.email=fixture@example.com',
                            'commit', '--quiet', '--allow-empty', '-m', 'fixture'], check=True)
            (base / '.remote-dev').mkdir()
            helper.PROJECTS = ['reaktor']
            slot = base / '.remote-dev/slots/job-1'
            (slot / '.git').mkdir(parents=True)
            (slot / '.git/HEAD').write_text('ref: refs/heads/main\n')
            (slot / '.git.seeding').mkdir()
            (slot / 'reaktor/src').mkdir(parents=True)
            (slot / 'reaktor/src/Main.kt').write_text('root layout copy')
            with patch.object(helper, 'remote_python', side_effect=local_worker):
                helper.prepare_slot(str(slot))
            self.assertFalse(os.path.lexists(slot / '.git'))
            self.assertFalse(os.path.lexists(slot / '.git.seeding'))
            self.assertTrue((slot / 'reaktor/.git').is_dir())
            self.assertEqual('product layout', (slot / 'reaktor/src/Main.kt').read_text())
            head = lambda path: subprocess.check_output(['git', '-C', str(path), 'rev-parse', 'HEAD'], text=True)
            self.assertEqual(head(project), head(slot / 'reaktor'))

    def test_slot_trim_keeps_sources_git_and_unfinished_jobs(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.BASE_REMOTE = str(Path(temporary).resolve() / 'worker')
            slot = Path(helper.BASE_REMOTE) / '.remote-dev/slots/job-1'
            for relative in ('reaktor/src/Main.kt', 'reaktor/build/classes/Main.class', 'reaktor/.gradle/cache.bin',
                             'reaktor/.git/build/keep', '.remote-dev/jobs/run/output.log', 'reaktor/settings.gradle.kts',
                             '.stash/reaktor/native/hermes/.git/HEAD', '.stash/root/native/keep', 'root/README.md'):
                (slot / relative).parent.mkdir(parents=True, exist_ok=True)
                (slot / relative).write_text('fixture')
            with patch.object(helper, 'remote_python', side_effect=local_worker):
                (slot / '.remote-dev/gradle.lock').mkdir()
                self.assertEqual(0, helper.trim_worker_slot(str(slot)))
                (slot / '.remote-dev/gradle.lock').rmdir()
                self.assertEqual(0, helper.trim_worker_slot(str(slot), floor=0))
                self.assertEqual(3, helper.trim_worker_slot(str(slot)))
                with self.assertRaises(ValueError):
                    helper.trim_worker_slot(helper.BASE_REMOTE)
            self.assertTrue((slot / 'reaktor/src/Main.kt').exists())
            self.assertTrue((slot / 'reaktor/.git/build/keep').exists())
            self.assertTrue((slot / '.remote-dev/jobs/run/output.log').exists())
            self.assertFalse((slot / 'reaktor/build').exists())
            self.assertFalse((slot / 'reaktor/.gradle').exists())
            self.assertFalse((slot / '.stash/reaktor/native').exists())
            self.assertTrue((slot / '.stash/root/native/keep').exists())

    def test_run_gradle_holds_the_slot_lock_and_reports_into_the_slot_job(self):
        script = Path(__file__).with_name('run-gradle')
        with TemporaryDirectory() as temporary:
            root = Path(temporary)
            (root / 'jobs/run').mkdir(parents=True)
            environment = dict(os.environ, REMOTE_DEV_LOCK_ROOT=str(root), REMOTE_DEV_JOB_ROOT=str(root),
                               REMOTE_DEV_RUN_ID='run')
            probe = 'test -d "$REMOTE_DEV_LOCK_ROOT/gradle.lock" && exit 3'
            finished = subprocess.run(['/bin/bash', str(script), '/bin/sh', '-c', probe], cwd=root, env=environment)
            self.assertEqual(3, finished.returncode)
            self.assertEqual('3', (root / 'jobs/run/exitcode').read_text().strip())
            self.assertFalse((root / 'gradle.lock').exists())
            (root / 'gradle.lock').mkdir()
            refused = subprocess.run(['/bin/bash', str(script), '/usr/bin/true'], cwd=root, env=environment,
                                     capture_output=True, text=True)
            self.assertEqual(75, refused.returncode)
            self.assertEqual('75', (root / 'jobs/run/exitcode').read_text().strip())
            self.assertTrue((root / 'gradle.lock').is_dir())

            (root / 'gradle.lock').rmdir()
            product = root / 'bestbuds'
            (product / 'config').mkdir(parents=True)
            (product / 'config/release.env').write_text('FIXTURE_OPTION=file\nFIXTURE_EMPTY=file\nFIXTURE_DEFAULT=default\n')
            environment.update(FIXTURE_OPTION='caller "quoted" $(false)', FIXTURE_EMPTY='')
            probe = ('test "$FIXTURE_OPTION" = \'caller "quoted" $(false)\' && '
                     'test "$FIXTURE_EMPTY" = "" && test "$FIXTURE_DEFAULT" = default')
            finished = subprocess.run(['/bin/bash', str(script), '/bin/sh', '-c', probe], cwd=product, env=environment)
            self.assertEqual(0, finished.returncode)
            self.assertEqual('0', (root / 'jobs/run/exitcode').read_text().strip())

    def test_worker_programs_compile_before_dispatch(self):
        tree = ast.parse(Path(__file__).with_name('remote-dev').read_text())
        source = Path(__file__).with_name('hosts_contract.py').read_text()
        programs = [(source + '\n' if node.func.id in {'remote_contract_python', 'invoke'} else '') + node.args[0].value for node in ast.walk(tree)
                    if isinstance(node, ast.Call) and getattr(node.func, 'id', None) in {'remote_python', 'remote_contract_python', 'invoke'}
                    and node.args and isinstance(node.args[0], ast.Constant)]
        self.assertGreaterEqual(len(programs), 10)
        for program in programs:
            compile(program, '<worker-program>', 'exec')

    def test_delta_sync_checks_preserved_timestamps_and_removes_deleted_sources(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            remote = Path(helper.REMOTE)
            (remote / '.remote-dev').mkdir(parents=True)
            project = helper.ROOT / 'fixture'; project.mkdir()
            destination = remote / 'fixture'; destination.mkdir()
            for name in ['A.kt', 'B.kt', 'C.kt']:
                (project / name).write_text('old')
            transferred = []
            def copy(argv, **kwargs):
                if argv[0] == 'scp':
                    shutil.copy2(argv[2], Path(argv[-1].split(':', 1)[1]))
                    return
                manifest = next(arg.split('=', 1)[1] for arg in argv if arg.startswith('--files-from='))
                transferred.append((argv[1], Path(manifest).read_bytes().split(b'\0')[:-1]))
                command = [arg for arg in argv[:-1] if not arg.startswith('--rsync-path=')]
                subprocess.run(command + [str(destination) + '/'], check=True)
            with patch.object(helper, 'ssh'), patch.object(helper, 'run', side_effect=copy), \
                    patch.object(helper, 'remote_python', side_effect=local_worker), contextlib.redirect_stdout(io.StringIO()):
                helper.sync(['fixture'])
                source = project / 'A.kt'; before = source.stat()
                source.write_text('new'); os.utime(source, ns=(before.st_atime_ns, before.st_mtime_ns))
                (project / 'C.kt').unlink()
                helper.sync(['fixture'], transfer_files={'fixture': ['A.kt']})
                self.assertEqual(('-ac', [b'A.kt']), transferred[-1])
                self.assertEqual('new', (destination / 'A.kt').read_text())
                self.assertEqual('old', (destination / 'B.kt').read_text())
                self.assertFalse((destination / 'C.kt').exists())
                manifest = json.loads((remote / '.remote-dev/fixture.source.json').read_text())
                self.assertIn('B.kt', manifest)
                self.assertNotIn('C.kt', manifest)

    def test_sync_coalesces_transport_without_losing_git_updates_or_dirty_sources(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.REMOTE = str(Path(temporary).resolve() / 'worker with spaces')
            remote = Path(helper.REMOTE)
            (remote / '.remote-dev').mkdir(parents=True)
            project = helper.ROOT / 'fixture'; project.mkdir()
            def git(*args):
                return subprocess.check_output(['git', '-C', str(project), *args], text=True).strip()
            git('init', '--quiet')
            source = project / 'source.txt'; source.write_text('committed')
            git('add', '.')
            git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.test', 'commit', '--quiet', '-m', 'first')
            first = git('rev-parse', 'HEAD')
            source.write_text('dirty source')
            def execute(argv, **kwargs):
                argv = list(map(str, argv))
                self.assertNotEqual('scp', argv[0])
                argv = [arg.removeprefix('fixture:') for arg in argv if not arg.startswith('--rsync-path=')]
                return subprocess.run(argv, check=True, **kwargs)
            def shell(command, **kwargs):
                return subprocess.run(['/bin/sh', '-c', command], check=True, **kwargs)
            with patch.object(helper, 'ssh', side_effect=shell) as transport, \
                    patch.object(helper, 'run', side_effect=execute), \
                    patch.object(helper, 'remote_python', side_effect=local_worker) as programs, \
                    contextlib.redirect_stdout(io.StringIO()):
                helper.sync(['fixture'])
                destination = remote / 'fixture'
                self.assertEqual(first, subprocess.check_output(['git', '-C', str(destination), 'rev-parse', 'HEAD'], text=True).strip())
                self.assertEqual('dirty source', (destination / 'source.txt').read_text())
                self.assertEqual(3, transport.call_count)  # lease, prepare/head, changed-head reset
                self.assertEqual(1, programs.call_count)  # streamed manifest and deletion reconciliation
                transport.reset_mock(); programs.reset_mock()
                helper.sync(['fixture'])
                self.assertEqual(2, transport.call_count)  # unchanged head needs no reset
                self.assertEqual(1, programs.call_count)
                source.unlink(); (project / 'replacement.txt').write_text('next')
                git('add', '-A')
                git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.test', 'commit', '--quiet', '-m', 'second')
                helper.sync(['fixture'])
                self.assertEqual(git('rev-parse', 'HEAD'), subprocess.check_output(['git', '-C', str(destination), 'rev-parse', 'HEAD'], text=True).strip())
                self.assertFalse((destination / 'source.txt').exists())
                self.assertEqual('next', (destination / 'replacement.txt').read_text())

    def test_frozen_sync_keeps_staged_submodules_absent_from_the_parent_commit(self):
        import remote_build
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.PROJECTS = ['fixture']
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            remote = Path(helper.REMOTE)
            (remote / '.remote-dev').mkdir(parents=True)
            project = helper.ROOT / 'fixture'; project.mkdir()
            def git(repository, *args):
                return subprocess.check_output(['git', '-C', str(repository), *args], text=True).strip()
            def commit(repository):
                git(repository, 'add', '.')
                git(repository, '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.test',
                    'commit', '--quiet', '-m', 'fixture')
            git(project, 'init', '--quiet')
            (project / '.gitignore').write_text('vendor/\n')
            (project / 'root.txt').write_text('root')
            commit(project)
            dependency = project / 'vendor/sdk'; dependency.mkdir(parents=True)
            git(dependency, 'init', '--quiet')
            source = dependency / '.agents/skills.json'; source.parent.mkdir()
            source.write_text('{"frozen":true}')
            commit(dependency)
            head = git(dependency, 'rev-parse', 'HEAD')
            git(project, 'update-index', '--add', '--cacheinfo', f'160000,{head},vendor/sdk')
            with contextlib.redirect_stdout(io.StringIO()):
                identity = remote_build.freeze(helper)
                helper.ROOT = remote_build.materialize(helper, identity, 'worker')
            self.assertNotIn('vendor/sdk/.agents/skills.json', helper.source_files('fixture'))
            def execute(argv, **kwargs):
                argv = [str(arg).removeprefix('fixture:') for arg in argv if not str(arg).startswith('--rsync-path=')]
                return subprocess.run(argv, check=True, **kwargs)
            with patch.object(helper, 'ssh', side_effect=lambda command, **kwargs:
                              subprocess.run(['/bin/sh', '-c', command], check=True, **kwargs)), \
                    patch.object(helper, 'run', side_effect=execute), \
                    patch.object(helper, 'remote_python', side_effect=local_worker), \
                    contextlib.redirect_stdout(io.StringIO()):
                helper.sync(['fixture'], frozen=True)
            self.assertEqual(source.read_text(), (remote / 'fixture/vendor/sdk/.agents/skills.json').read_text())
            self.assertEqual(head, git(remote / 'fixture/vendor/sdk', 'rev-parse', 'HEAD'))
            transferred = json.loads((remote / '.remote-dev/fixture.source.json').read_text())
            self.assertIn('vendor/sdk/.agents/skills.json', transferred)

    def test_sync_keeps_a_matching_local_properties_byte_for_byte(self):
        with TemporaryDirectory() as temporary:
            helper = self.helper(temporary)
            helper.REMOTE = str(Path(temporary).resolve() / 'worker')
            (Path(helper.REMOTE) / '.remote-dev').mkdir(parents=True)
            project = helper.ROOT / 'fixture'
            project.mkdir()
            (project / 'build.gradle.kts').write_text('')
            def copy(argv, **kwargs):
                destination = Path(argv[-1].split(':', 1)[1])
                if argv[0] == 'scp':
                    shutil.copy2(argv[2], destination)
                    return
                manifest = next(arg.split('=', 1)[1] for arg in argv if arg.startswith('--files-from='))
                for relative in map(os.fsdecode, filter(None, Path(manifest).read_bytes().split(b'\0'))):
                    (destination / relative).parent.mkdir(parents=True, exist_ok=True)
                    shutil.copy2(project / relative, destination / relative)
            synced = Path(helper.REMOTE) / 'fixture/local.properties'
            with patch.object(helper, 'ssh'), patch.object(helper, 'run', side_effect=copy), \
                    patch.object(helper, 'remote_python', side_effect=local_worker), contextlib.redirect_stdout(io.StringIO()):
                matching = 'sdk.dir=/fixture/Library/Android/sdk\nbestbuds.devTools=true\n\n'
                (project / 'local.properties').write_text(matching)
                helper.sync(['fixture'])
                self.assertEqual(matching, synced.read_text())
                (project / 'local.properties').write_text('bestbuds.devTools=true\nsdk.dir=/elsewhere\nkotlin.apple.cocoapods.bin=/opt/pod\n')
                helper.sync(['fixture'])
                self.assertEqual('bestbuds.devTools=true\nsdk.dir=/fixture/Library/Android/sdk\n', synced.read_text())


class RootLayoutTest(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.base = Path(temporary.name).resolve()
        self.helper = helper = router()
        helper.ROOT = self.base / 'local'
        helper.STATE = helper.ROOT / '.remote-dev'
        (helper.STATE / 'logs').mkdir(parents=True)
        helper.CONFIG['projects'] = helper.PROJECTS = ['bestbuds', 'reaktor']
        (helper.STATE / 'config.json').write_text(json.dumps(helper.CONFIG))
        helper.REMOTE = helper.BASE_REMOTE = str(self.base / 'worker')
        helper.WHOLE_WORKER = True
        self.remote = Path(helper.REMOTE)
        (self.remote / '.remote-dev').mkdir(parents=True)
        self.write('.gitignore', '/*\n!/.gitignore\n!/README.md\n!/bestbuds/\n!/reaktor/\n!/gymbuddy/\n')
        self.write('README.md', 'root')
        self.write('bestbuds/B.kt', 'bestbuds')
        self.write('reaktor/.gitignore', 'ignored.txt\n')
        self.write('reaktor/src/R.kt', 'reaktor')
        self.write('gymbuddy/G.kt', 'gymbuddy')
        self.write('site/index.html', 'site')
        self.git(helper.ROOT, 'init', '-q')
        self.git(helper.ROOT, 'add', '.')
        self.commit(helper.ROOT)
        sdk = helper.ROOT / 'reaktor/vendor/sdk'
        self.write('reaktor/vendor/sdk/S.kt', 'sdk')
        self.git(sdk, 'init', '-q')
        self.git(sdk, 'add', '.')
        self.commit(sdk)
        self.sdk = self.git(sdk, 'rev-parse', 'HEAD')
        self.git(helper.ROOT, 'update-index', '--add', '--cacheinfo', f'160000,{self.sdk},reaktor/vendor/sdk')
        self.commit(helper.ROOT)
        self.write('reaktor/src/New.kt', 'untracked')
        self.write('reaktor/ignored.txt', 'ignored')

    def write(self, relative, text):
        path = self.helper.ROOT / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)
        return path

    def git(self, directory, *args):
        return subprocess.check_output(['git', '-C', str(directory), '-c', 'user.name=Fixture',
                                        '-c', 'user.email=fixture@example.test', *args], text=True).strip()

    def commit(self, directory, message='fixture'):
        self.git(directory, 'commit', '-qm', message)

    @contextlib.contextmanager
    def worker(self):
        commands = []
        def execute(argv, **kwargs):
            argv = [str(arg).removeprefix('fixture:') for arg in argv if not str(arg).startswith('--rsync-path=')]
            commands.append(argv)
            if argv[0] == 'scp':
                shutil.copy2(argv[2], argv[3])
                return None
            return subprocess.run(argv, check=True, **kwargs)
        self.output = io.StringIO()
        with patch.object(self.helper, 'ssh', side_effect=lambda command, **kwargs:
                          subprocess.run(['/bin/sh', '-c', command], check=True, **kwargs)), \
                patch.object(self.helper, 'run', side_effect=execute), \
                patch.object(self.helper, 'remote_python', side_effect=local_worker), \
                contextlib.redirect_stdout(self.output):
            yield commands

    def offline(self):
        real = subprocess.run
        def guarded(argv, *args, **kwargs):
            if argv[0] in {'ssh', 'rsync', 'scp'} or 'push' in argv:
                raise AssertionError(f'A dry run ran {argv}')
            return real(argv, *args, **kwargs)
        return patch('subprocess.run', side_effect=guarded)

    def tree(self, root):
        return {str(path.relative_to(root)): None if path.is_dir() else path.read_bytes() for path in root.rglob('*')}

    def old_layout(self):
        old = self.remote / 'reaktor'
        (old / 'src').mkdir(parents=True)
        (old / 'src/Old.kt').write_text('old layout')
        self.git(old, 'init', '-q')
        self.git(old, 'add', '.')
        self.commit(old)
        return self.git(old, 'rev-parse', 'HEAD')

    def absorbed_layout(self):
        self.old_layout()
        old = self.remote / 'reaktor'
        source = self.base / 'inner-source'
        source.mkdir()
        (source / 'I.kt').write_text('inner')
        self.git(source, 'init', '-q')
        self.git(source, 'add', '.')
        self.commit(source)
        add = ['-c', 'protocol.file.allow=always', 'submodule', 'add', '-q']
        self.git(old, *add, str(self.helper.ROOT / 'reaktor/vendor/sdk'), 'vendor/sdk')
        self.commit(old, 'sdk')
        sdk = old / 'vendor/sdk'
        self.git(sdk, *add, str(source), 'inner')
        self.commit(sdk, 'inner')
        return sdk, sdk / 'inner'

    def failing_worker(self):
        return patch.object(self.helper, 'remote_python', side_effect=lambda *args, **kwargs:
                            local_worker(*args, stderr=subprocess.PIPE, **kwargs))

    def test_absorbed_submodules_keep_their_stores_through_retire_sync_and_restore(self):
        helper, remote = self.helper, self.remote
        sdk, inner = self.absorbed_layout()
        self.assertEqual('gitdir: ../../.git/modules/vendor/sdk', (sdk / '.git').read_text().strip())
        self.assertEqual('gitdir: ../../../.git/modules/vendor/sdk/modules/inner', (inner / '.git').read_text().strip())
        self.assertNotEqual(self.sdk, self.git(sdk, 'rev-parse', 'HEAD'))
        with self.worker() as commands:
            self.assertEqual(self.sdk, helper.sync(helper.PROJECTS)[Path('reaktor/vendor/sdk')])
            self.assertIn(['git', '-C', str(helper.ROOT / 'reaktor/vendor/sdk'), 'push', '--quiet',
                           f'{remote}/reaktor/vendor/sdk', '+HEAD:refs/remotes/source/current'], commands)
        path = next((helper.STATE / 'logs').glob('retired-git-*.json'))
        record = json.loads(path.read_text())
        self.assertEqual([['reaktor/.git/modules/vendor/sdk/modules/inner', 'reaktor/vendor/sdk/inner/.git',
                           'gitdir: ../../../.git/modules/vendor/sdk/modules/inner'],
                          ['reaktor/.git/modules/vendor/sdk', 'reaktor/vendor/sdk/.git', 'gitdir: ../../.git/modules/vendor/sdk']],
                         record['unabsorbed'])
        self.assertEqual(record, json.loads((remote / f'.remote-dev/retired-git/{record["stamp"]}.json').read_text()))
        self.assertIn(f'Moved fixture:{remote}/reaktor/.git/modules/vendor/sdk to {remote}/reaktor/vendor/sdk/.git, '
                      'so that submodule keeps its store', self.output.getvalue())
        for folder in (sdk, inner):
            self.assertTrue((folder / '.git').is_dir())
            self.assertEqual(str(folder), self.git(folder, 'rev-parse', '--show-toplevel'))
            self.assertEqual('', subprocess.run(['git', 'config', '--file', str(folder / '.git/config'), 'core.worktree'],
                                                capture_output=True, text=True).stdout)
        self.assertEqual(self.sdk, self.git(sdk, 'rev-parse', 'HEAD'))
        self.assertEqual('', self.git(sdk, 'status', '--porcelain', '--untracked-files=no'))
        self.assertEqual('inner', (inner / 'I.kt').read_text())
        retired = remote / f'.remote-dev/retired-git/reaktor-{record["stamp"]}.git'
        self.assertTrue((retired / 'HEAD').is_file())
        self.assertFalse((retired / 'modules/vendor/sdk').exists())
        with self.worker() as commands:
            helper.sync(helper.PROJECTS)
            self.assertFalse([argv for argv in commands if 'push' in argv])
        self.assertEqual(1, len(list((helper.STATE / 'logs').glob('retired-git-*.json'))))
        with self.worker():
            helper.restore_git(path)
        self.assertTrue((remote / 'reaktor/.git').is_dir())
        self.assertEqual(str(remote / 'reaktor'), self.git(remote / 'reaktor', 'rev-parse', '--show-toplevel'))
        self.assertTrue((sdk / '.git').is_dir())
        self.assertIn(f'{self.sdk} vendor/sdk', self.git(remote / 'reaktor', 'submodule', 'status'))
        self.assertIn(f'Kept as standalone stores, which work in both layouts: {remote}/reaktor/vendor/sdk/inner/.git, '
                      f'{remote}/reaktor/vendor/sdk/.git.', self.output.getvalue())

    def test_a_submodule_gitfile_that_leads_nowhere_stops_sync_before_anything_changes(self):
        helper, remote = self.helper, self.remote
        self.old_layout()
        (remote / 'reaktor/vendor/sdk').mkdir(parents=True)
        (remote / 'reaktor/vendor/sdk/.git').write_text('gitdir: ../../.git/modules/gone\n')
        before = self.tree(remote)
        with self.worker() as commands, self.assertRaisesRegex(SystemExit, re.escape(
                f'Sync stopped on fixture: {remote}/reaktor/vendor/sdk/.git does not lead to a Git store '
                '(gitdir: ../../.git/modules/gone); nothing on this host was changed.')):
            helper.sync(helper.PROJECTS)
        self.assertEqual(before, self.tree(remote))
        self.assertFalse([argv for argv in commands if 'push' in argv or argv[0] == 'rsync'])
        self.assertEqual([], list((helper.STATE / 'logs').glob('retired-git-*.json')))

    def test_a_submodule_git_folder_that_is_not_a_store_stops_sync_before_the_push(self):
        helper, remote = self.helper, self.remote
        with self.worker():
            helper.sync(helper.PROJECTS)
        shutil.rmtree(remote / 'reaktor/vendor/sdk/.git')
        (remote / 'reaktor/vendor/sdk/.git').mkdir()
        with self.worker() as commands, self.assertRaisesRegex(SystemExit, re.escape(
                f'Sync stopped: fixture:{remote}/reaktor/vendor/sdk/.git does not lead to a Git store, so nothing was '
                'pushed to reaktor/vendor/sdk.')):
            helper.sync(helper.PROJECTS)
        self.assertFalse([argv for argv in commands if 'push' in argv])

    def test_a_slot_refuses_a_gitfile_whose_store_it_does_not_get(self):
        helper, remote = self.helper, self.remote
        with self.worker():
            helper.sync(helper.PROJECTS)
        tool = remote / 'reaktor/tools/x'
        tool.mkdir(parents=True)
        (tool / '.git').write_text('gitdir: ../../.git/modules/tools/x\n')
        slot = remote / '.remote-dev/slots/job-1'
        with self.failing_worker(), self.assertRaises(subprocess.CalledProcessError) as caught:
            helper.prepare_slot(str(slot))
        self.assertIn(f'{remote}/reaktor/tools/x/.git is a gitfile whose Git store the slot does not get',
                      caught.exception.stderr.decode())
        self.assertTrue((slot / 'bestbuds/B.kt').is_file())
        self.assertFalse((slot / 'reaktor').exists())

    def slots_held(self):
        held = []
        for index in range(self.helper.MAX_WORKER_SLOTS):
            with (self.helper.STATE / (self.helper.slot_lock_name(index) + '.lock')).open('a') as lock:
                try:
                    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError:
                    held.append(index)
        return held

    def test_sync_and_restore_git_hold_every_worker_slot_and_pass_the_maintenance_gate(self):
        helper = self.helper
        helper.WHOLE_WORKER = False
        (helper.STATE / 'maintenance.json').write_text(json.dumps({'active': True}))
        seen = []
        sync, restore = helper.sync, helper.restore_git
        def watched_sync(names):
            seen.append(('sync', self.slots_held(), helper.WHOLE_WORKER))
            return sync(names)
        def watched_restore(path):
            seen.append(('restore-git', self.slots_held(), helper.WHOLE_WORKER))
            return restore(path)
        with self.worker(), patch.object(helper, 'sync', side_effect=watched_sync), \
                patch.object(helper, 'restore_git', side_effect=watched_restore):
            with patch.object(sys, 'argv', ['remote-dev', 'sync']):
                self.assertEqual(0, helper._main())
            record = next((helper.STATE / 'logs').glob('retired-git-*.json'))
            with patch.object(sys, 'argv', ['remote-dev', 'restore-git', str(record)]):
                self.assertEqual(0, helper._main())
        self.assertEqual([('sync', [0, 1, 2], True), ('restore-git', [0, 1, 2], True)], seen)
        self.assertEqual([], self.slots_held())
        self.assertFalse(helper.WHOLE_WORKER)
        self.assertFalse((self.remote / '.git').exists())
        with patch.object(sys, 'argv', ['remote-dev', 'build', 'reaktor']), self.assertRaisesRegex(RuntimeError, 'maintenance window'):
            helper._main()

    def test_whole_worker_commands_refuse_while_any_slot_job_runs_on_the_worker(self):
        helper, remote = self.helper, self.remote
        for busy in ('.remote-dev/slots/job-2/.remote-dev/gradle.lock',
                     '.remote-dev/agent-worktrees/' + 'b' * 64 + '/slots/job-0/.remote-dev/gradle.lock'):
            lock = remote / busy
            lock.mkdir(parents=True)
            before = self.tree(remote)
            with self.worker(), self.assertRaises(subprocess.CalledProcessError) as caught:
                helper.sync(helper.PROJECTS)
            self.assertEqual(75, caught.exception.returncode)
            self.assertEqual(before, self.tree(remote))
            lock.rmdir()
        with self.worker():
            helper.sync(helper.PROJECTS)
        self.assertEqual(self.git(helper.ROOT, 'rev-parse', 'HEAD'), self.git(remote, 'rev-parse', 'HEAD'))

    def test_a_sync_without_every_worker_slot_leaves_the_worker_layout_alone(self):
        helper, remote = self.helper, self.remote
        helper.WHOLE_WORKER = False
        self.old_layout()
        before = self.tree(remote)
        with self.worker() as commands, self.assertRaisesRegex(SystemExit, re.escape(
                f'Sync stopped on fixture: {remote} still needs its Git layout changed (product stores to retire or a root '
                'store to create), and only remote-dev sync changes it, while it holds every worker slot')):
            helper.sync(helper.PROJECTS)
        self.assertEqual(before, self.tree(remote))
        self.assertFalse([argv for argv in commands if 'push' in argv or argv[0] == 'rsync'])
        with self.worker(), helper.whole_worker():
            helper.sync(helper.PROJECTS)
        self.assertFalse(helper.WHOLE_WORKER)
        with self.worker():
            helper.sync(helper.PROJECTS)
        self.assertFalse((remote / 'reaktor/.git').exists())
        self.assertEqual(self.git(helper.ROOT, 'rev-parse', 'HEAD'), self.git(remote, 'rev-parse', 'HEAD'))

    def test_sync_refuses_to_drop_a_folder_with_its_own_store_from_the_cone(self):
        helper, remote = self.helper, self.remote
        with self.worker():
            helper.sync(helper.PROJECTS)
        self.git(remote / 'reaktor', 'init', '-q')
        helper.PROJECTS = ['bestbuds']
        before = self.tree(remote)
        with self.worker(), self.assertRaisesRegex(SystemExit, re.escape(
                'Sync stopped on fixture: reaktor would leave the sparse cone of the root store on this host while it holds '
                'its own .git, and Git would then delete that folder; nothing on this host was changed.')):
            helper.sync(['bestbuds'])
        self.assertEqual(before, self.tree(remote))
        self.assertEqual(['bestbuds', 'reaktor'], self.git(remote, 'sparse-checkout', 'list').split())
        self.assertEqual('reaktor', (remote / 'reaktor/src/R.kt').read_text())

    def test_a_retire_step_that_fails_part_way_leaves_its_record_here_for_restore_git(self):
        helper, remote = self.helper, self.remote
        sdk, inner = self.absorbed_layout()
        (remote / 'reaktor/.git/modules/vendor/sdk/config.lock').write_text('')
        with self.worker(), self.assertRaises(subprocess.CalledProcessError):
            helper.sync(helper.PROJECTS)
        path = next((helper.STATE / 'logs').glob('retired-git-*.json'))
        record = json.loads(path.read_text())
        kept = remote / f'.remote-dev/retired-git/{record["stamp"]}.json'
        self.assertEqual(record, json.loads(kept.read_text()))
        self.assertEqual(['reaktor/.git/modules/vendor/sdk/modules/inner', 'reaktor/vendor/sdk/inner/.git',
                          'gitdir: ../../../.git/modules/vendor/sdk/modules/inner'], record['unabsorbed'][0])
        self.assertIn(f'The retire step on fixture failed part way; its record is saved as {path}; undo with: ',
                      self.output.getvalue())
        self.assertIn(f' restore-git {path}\n', self.output.getvalue())
        self.assertTrue((inner / '.git').is_dir())
        self.assertTrue((sdk / '.git').is_file())
        self.assertTrue((remote / 'reaktor/.git').is_dir())
        self.assertFalse((remote / '.git').exists())
        with self.worker():
            self.assertEqual(0, helper.restore_git(path))
        self.assertEqual(str(sdk), self.git(sdk, 'rev-parse', '--show-toplevel'))
        self.assertEqual(str(inner), self.git(inner, 'rev-parse', '--show-toplevel'))
        self.assertEqual(1, len(json.loads(path.read_text())['restores']))
        self.assertEqual(1, len(json.loads(kept.read_text())['restores']))

    def test_restore_git_moves_the_root_store_aside_only_once_every_store_is_back(self):
        helper, remote = self.helper, self.remote
        self.old_layout()
        with self.worker():
            helper.sync(helper.PROJECTS)
        path = next((helper.STATE / 'logs').glob('retired-git-*.json'))
        stamp = json.loads(path.read_text())['stamp']
        kept = remote / f'.remote-dev/retired-git/{stamp}.json'
        retired = next((remote / '.remote-dev/retired-git').glob('reaktor-*.git'))
        elsewhere = self.base / 'elsewhere.git'
        retired.rename(elsewhere)
        with self.worker():
            self.assertEqual(1, helper.restore_git(path))
        self.assertIn('Not restored: reaktor/.git has no store of its own yet', self.output.getvalue())
        self.assertTrue((remote / '.git').is_dir())
        self.assertEqual([[]], [entry['moved'] for entry in json.loads(kept.read_text())['restores']])
        elsewhere.rename(retired)
        with self.worker():
            self.assertEqual(0, helper.restore_git(path))
        self.assertTrue((remote / 'reaktor/.git').is_dir())
        self.assertFalse((remote / '.git').exists())
        self.assertEqual(1, len(list((remote / '.remote-dev/retired-git').glob('root-*.git'))))
        (remote / '.git').mkdir()
        with self.worker():
            self.assertEqual(0, helper.restore_git(path))
        self.assertTrue((remote / '.git').is_dir())
        self.assertEqual(3, len(json.loads(kept.read_text())['restores']))

    def test_restore_git_takes_the_root_store_away_only_after_every_newer_record_is_back(self):
        helper, remote = self.helper, self.remote
        self.old_layout()
        with self.worker():
            helper.sync(helper.PROJECTS)
        first = next((helper.STATE / 'logs').glob('retired-git-*.json'))
        joined = remote / 'gymbuddy'
        joined.mkdir()
        (joined / 'Old.kt').write_text('old layout')
        self.git(joined, 'init', '-q')
        self.git(joined, 'add', '.')
        self.commit(joined)
        helper.PROJECTS = ['bestbuds', 'reaktor', 'gymbuddy']
        with self.worker():
            helper.sync(helper.PROJECTS)
        second = next(path for path in (helper.STATE / 'logs').glob('retired-git-*.json') if path != first)
        newer = json.loads(second.read_text())
        self.assertEqual((True, False), (json.loads(first.read_text())['created_root'], newer['created_root']))
        second.unlink()
        before = self.tree(remote)
        with self.worker():
            self.assertEqual(1, helper.restore_git(first))
        printed = self.output.getvalue()
        self.assertEqual(before, self.tree(remote))
        self.assertIn('Not restored: this record takes the root store on fixture away, but newer retire records are not '
                      f'fully restored yet:\n  {newer["stamp"]}: gymbuddy/.git not back\nNothing on fixture was changed.',
                      printed)
        self.assertLess(printed.index(f' restore-git {second}\n'), printed.index(f' restore-git {first}\n'))
        self.assertEqual(newer, json.loads(second.read_text()))
        self.assertNotIn('restores', json.loads(first.read_text()))
        with self.worker():
            self.assertEqual(0, helper.restore_git(second))
        self.assertTrue((joined / '.git').is_dir())
        self.assertTrue((remote / '.git').is_dir())
        with self.worker():
            self.assertEqual(0, helper.restore_git(first))
        self.assertEqual(str(remote / 'reaktor'), self.git(remote / 'reaktor', 'rev-parse', '--show-toplevel'))
        self.assertEqual(str(joined), self.git(joined, 'rev-parse', '--show-toplevel'))
        self.assertFalse((remote / '.git').exists())
        self.assertEqual(1, len(list((remote / '.remote-dev/retired-git').glob('root-*.git'))))

    def test_a_restore_retried_with_a_record_a_dropped_connection_left_stale_keeps_a_new_root_store(self):
        helper, remote = self.helper, self.remote
        self.old_layout()
        with self.worker():
            helper.sync(helper.PROJECTS)
        path = next((helper.STATE / 'logs').glob('retired-git-*.json'))
        kept = remote / f'.remote-dev/retired-git/{json.loads(path.read_text())["stamp"]}.json'
        def dropped(*args, **kwargs):
            local_worker(*args, **kwargs)
            raise subprocess.CalledProcessError(255, ['ssh', 'fixture'])
        with self.worker(), patch.object(helper, 'remote_python', side_effect=dropped), \
                self.assertRaises(subprocess.CalledProcessError):
            helper.restore_git(path)
        self.assertNotIn('restores', json.loads(path.read_text()))
        source, aside = json.loads(kept.read_text())['restores'][0]['moved'][-1]
        self.assertEqual('.git', source)
        self.assertTrue((remote / aside / 'HEAD').is_file())
        self.git(remote, 'init', '-q')
        with self.worker():
            self.assertEqual(0, helper.restore_git(path))
        self.assertTrue((remote / '.git/HEAD').is_file())
        self.assertEqual([remote / aside], list((remote / '.remote-dev/retired-git').glob('root-*.git')))
        self.assertIn(f'An earlier restore of this record moved fixture:{remote}/.git to {remote}/{aside}; the record here '
                      f'missed that and now lists it, and {remote}/.git stays as it is.', self.output.getvalue())
        local, worker = json.loads(path.read_text())['restores'], json.loads(kept.read_text())['restores']
        self.assertEqual(worker[0], local[0])
        self.assertEqual([[], []], [local[1]['moved'], worker[1]['moved']])
        kept.unlink()
        with self.worker():
            self.assertEqual(0, helper.restore_git(path))
        self.assertTrue((remote / '.git/HEAD').is_file())
        self.assertNotIn('An earlier restore', self.output.getvalue())
        self.assertEqual([remote / aside], list((remote / '.remote-dev/retired-git').glob('root-*.git')))

    def test_a_restore_whose_record_write_fails_part_way_leaves_the_worker_copy_whole(self):
        helper, remote = self.helper, self.remote
        self.old_layout()
        with self.worker():
            helper.sync(helper.PROJECTS)
        path = next((helper.STATE / 'logs').glob('retired-git-*.json'))
        kept = remote / f'.remote-dev/retired-git/{json.loads(path.read_text())["stamp"]}.json'
        whole = kept.read_text()
        def small_files():
            resource.setrlimit(resource.RLIMIT_FSIZE, (64, 64))
        with self.worker(), patch.object(helper, 'remote_python', side_effect=lambda *args, **kwargs: local_worker(
                *args, preexec_fn=small_files, stderr=subprocess.PIPE, **kwargs)), \
                self.assertRaises(subprocess.CalledProcessError) as caught:
            helper.restore_git(path)
        self.assertIn('File too large', caught.exception.stderr)
        self.assertEqual(whole, kept.read_text())
        self.assertFalse((remote / '.git').exists())
        with self.worker():
            self.assertEqual(0, helper.restore_git(path))
        retired = remote / '.remote-dev/retired-git'
        self.assertEqual(1, len(list(retired.glob('root-*.git'))))
        self.assertEqual([], list(retired.glob('*.writing')))
        self.assertEqual(1, len(json.loads(kept.read_text())['restores']))

    def test_restore_git_stops_while_a_retire_record_on_the_worker_cannot_be_read(self):
        helper, remote = self.helper, self.remote
        self.old_layout()
        with self.worker():
            helper.sync(helper.PROJECTS)
        path = next((helper.STATE / 'logs').glob('retired-git-*.json'))
        kept = remote / f'.remote-dev/retired-git/{json.loads(path.read_text())["stamp"]}.json'
        whole = kept.read_text()
        kept.write_text(whole[:40])
        before = self.tree(remote)
        with self.worker():
            self.assertEqual(1, helper.restore_git(path))
        self.assertEqual(before, self.tree(remote))
        self.assertIn(f'Not restored: these retire records on fixture cannot be read: {kept}. Without them restore-git '
                      'cannot tell what earlier restores moved', self.output.getvalue())
        kept.write_text(whole)
        newer = remote / '.remote-dev/retired-git/99991231-235959-999999.json'
        newer.write_text('{"host": "fixture", "remote_root"')
        before = self.tree(remote)
        with self.worker():
            self.assertEqual(1, helper.restore_git(path))
        self.assertEqual(before, self.tree(remote))
        self.assertIn(f'cannot be read: {newer}. Without them', self.output.getvalue())
        newer.unlink()
        with self.worker():
            self.assertEqual(0, helper.restore_git(path))
        self.assertTrue((remote / 'reaktor/.git').is_dir())
        self.assertFalse((remote / '.git').exists())

    def test_restore_git_keeps_a_root_store_that_a_newer_record_created(self):
        helper, remote = self.helper, self.remote
        with self.worker():
            helper.sync(helper.PROJECTS)
        first = next((helper.STATE / 'logs').glob('retired-git-*.json'))
        (remote / '.git').rename(remote / '.remote-dev/retired-git/root-moved-by-hand.git')
        with self.worker():
            helper.sync(helper.PROJECTS)
        second = next(path for path in (helper.STATE / 'logs').glob('retired-git-*.json') if path != first)
        records = [json.loads(record.read_text()) for record in (first, second)]
        self.assertEqual([([], True), ([], True)], [(record['renamed'], record['created_root']) for record in records])
        before = self.tree(remote)
        with self.worker():
            self.assertEqual(1, helper.restore_git(first))
        self.assertEqual(before, self.tree(remote))
        self.assertIn(f'\n  {records[1]["stamp"]}: the root store it created still in place\n', self.output.getvalue())
        with self.worker():
            self.assertEqual(0, helper.restore_git(second))
        self.assertFalse((remote / '.git').exists())
        with self.worker():
            self.assertEqual(0, helper.restore_git(first))
        self.assertEqual(2, len(list((remote / '.remote-dev/retired-git').glob('root-*.git'))))

    def test_sync_stamps_retire_records_in_utc_and_never_before_an_existing_one(self):
        helper, remote = self.helper, self.remote
        self.old_layout()
        future = remote / '.remote-dev/retired-git/99991231-235959-999999.json'
        future.parent.mkdir(parents=True)
        future.write_text('{}')
        before = self.tree(remote)
        with self.worker(), self.assertRaisesRegex(SystemExit, re.escape(
                'Sync stopped on fixture: the newest retire record here, 99991231-235959-999999.json, does not sort '
                'before the stamp of this sync')):
            helper.sync(helper.PROJECTS)
        self.assertEqual(before, self.tree(remote))
        future.unlink()
        with self.worker():
            helper.sync(helper.PROJECTS)
        stamp = json.loads(next((helper.STATE / 'logs').glob('retired-git-*.json')).read_text())['stamp']
        written = datetime.datetime.strptime(stamp, '%Y%m%d-%H%M%S-%f').replace(tzinfo=datetime.timezone.utc)
        self.assertLess(abs(datetime.datetime.now(datetime.timezone.utc) - written), datetime.timedelta(minutes=5))

    def test_dry_run_prints_every_worker_step_and_changes_nothing(self):
        helper, remote = self.helper, self.remote
        self.old_layout()
        before, output = self.tree(remote), io.StringIO()
        with patch.object(sys, 'argv', ['remote-dev', 'sync', '--dry-run']), self.offline(), contextlib.redirect_stdout(output):
            self.assertEqual(0, helper._main())
        printed = output.getvalue()
        self.assertEqual(before, self.tree(remote))
        self.assertEqual([], list((helper.STATE / 'logs').glob('retired-git-*.json')))
        self.assertTrue(printed.startswith('[dry run] ssh -o BatchMode=yes fixture '), printed)
        self.assertIn('/fixture/.remote-dev/gradle.lock', printed.splitlines()[0])
        for product in ('bestbuds', 'reaktor'):
            self.assertRegex(printed, rf'\[dry run\] rename fixture:{re.escape(str(remote))}/{product}/\.git to '
                                      rf'{re.escape(str(remote))}/\.remote-dev/retired-git/{product}-[0-9-]+\.git if it is a folder')
            self.assertIn(f'[dry run] rsync -a --from0 ', printed)
            self.assertIn(f' {helper.ROOT}/{product}/ fixture:{remote}/{product}/\n', printed)
        self.assertIn(f'[dry run] git -C {helper.ROOT} push --quiet fixture:{remote} +HEAD:refs/remotes/source/current\n', printed)
        self.assertIn(f'[dry run] git -C {helper.ROOT}/reaktor/vendor/sdk push --quiet fixture:{remote}/reaktor/vendor/sdk '
                      '+HEAD:refs/remotes/source/current\n', printed)
        self.assertIn(f"[dry run] ssh -o BatchMode=yes fixture 'git -C {remote} reset --mixed --no-refresh refs/remotes/source/current'\n", printed)
        self.assertEqual(3, printed.count(', worker program '))
        self.assertIn('[dry run] move each submodule store kept inside a product .git on fixture into its submodule folder\n',
                      printed)
        self.assertTrue((remote / 'reaktor/.git').is_dir())
        self.assertFalse((remote / '.git').exists())

    def test_retire_record_and_restore_git_put_the_product_stores_back(self):
        helper, remote = self.helper, self.remote
        previous = self.old_layout()
        with self.worker():
            helper.sync(helper.PROJECTS)
        records = list((helper.STATE / 'logs').glob('retired-git-*.json'))
        self.assertEqual(1, len(records))
        record = json.loads(records[0].read_text())
        stamp = record['stamp']
        self.assertEqual({'host': 'fixture', 'remote_root': str(remote), 'stamp': stamp, 'created_root': True,
                          'renamed': [['reaktor/.git', f'.remote-dev/retired-git/reaktor-{stamp}.git']]}, record)
        self.assertEqual(record, json.loads((remote / f'.remote-dev/retired-git/{stamp}.json').read_text()))
        self.assertIn(f'Retired fixture:{remote}/reaktor/.git to {remote}/.remote-dev/retired-git/reaktor-{stamp}.git', self.output.getvalue())
        self.assertIn(f' restore-git {records[0]}\n', self.output.getvalue())
        before, output = self.tree(remote), io.StringIO()
        with patch.object(sys, 'argv', ['remote-dev', 'restore-git', str(records[0]), '--dry-run']), self.offline(), \
                contextlib.redirect_stdout(output):
            self.assertEqual(0, helper._main())
        self.assertIn(f'[dry run] rename fixture:{remote}/.remote-dev/retired-git/reaktor-{stamp}.git back to {remote}/reaktor/.git',
                      output.getvalue())
        self.assertIn(f'[dry run] rename fixture:{remote}/.git to {remote}/.remote-dev/retired-git/root-', output.getvalue())
        self.assertIn('[dry run] stop before any rename if the copy of this record on fixture cannot be read\n'
                      '[dry run] stop before any rename if a newer retire record on fixture cannot be read or is not fully '
                      'restored\n', output.getvalue())
        self.assertEqual(before, self.tree(remote))
        helper.DRY_RUN = False
        with self.worker():
            helper.restore_git(records[0])
        retired = remote / '.remote-dev/retired-git'
        self.assertEqual(previous, self.git(remote / 'reaktor', 'rev-parse', 'HEAD'))
        self.assertEqual(str(remote / 'reaktor'), self.git(remote / 'reaktor', 'rev-parse', '--show-toplevel'))
        self.assertFalse((remote / '.git').exists())
        self.assertEqual(1, len(list(retired.glob('root-*.git'))))
        self.assertEqual([], list(retired.glob('reaktor-*.git')))
        self.assertEqual(2, len(json.loads(records[0].read_text())['restores'][0]['moved']))
        (remote / '.git').mkdir()
        with self.worker():
            helper.restore_git(records[0])
        self.assertEqual([], json.loads(records[0].read_text())['restores'][1]['moved'])
        self.assertIn('Left in place', self.output.getvalue())
        self.assertTrue((remote / '.git').is_dir())
        forged = helper.STATE / 'logs/forged.json'
        forged.write_text(json.dumps({**record, 'renamed': [['../elsewhere/.git', '.remote-dev/retired-git/x.git']]}))
        with self.assertRaisesRegex(SystemExit, 'outside the retire step'):
            helper.restore_git(forged)

    def test_another_remote_root_must_be_new_or_a_scratch_root_and_serves_only_sync(self):
        helper = self.helper
        self.assertEqual(('/srv/offload', None), helper.remote_root('/srv/offload', None))
        self.assertEqual(('/srv/rehearsal', '/srv/rehearsal'), helper.remote_root('/srv/offload', '/srv/rehearsal'))
        for override in ['srv/rehearsal', '/srv/../rehearsal', '/srv/rehearsal/', '/srv', '/', '/srv/offload',
                         '/srv/offload/inner']:
            with self.assertRaises(SystemExit, msg=override):
                helper.remote_root('/srv/offload', override)
        scratch = self.base / 'rehearsal'
        helper.REMOTE = helper.BASE_REMOTE = helper.SCRATCH_ROOT = str(scratch)
        with self.worker():
            helper.sync(helper.PROJECTS)
        self.assertEqual('/fixture', json.loads((scratch / '.remote-dev/scratch-root.json').read_text())['configured_root'])
        self.assertEqual(self.git(helper.ROOT, 'rev-parse', 'HEAD'), self.git(scratch, 'rev-parse', 'HEAD'))
        self.assertIn(f'undo with: REMOTE_DEV_REMOTE_ROOT={scratch} ', self.output.getvalue())
        self.assertFalse((self.remote / '.git').exists())
        record = next((helper.STATE / 'logs').glob('retired-git-*.json'))
        with self.worker():
            helper.sync(helper.PROJECTS)
        self.assertEqual([record], list((helper.STATE / 'logs').glob('retired-git-*.json')))
        taken = self.base / 'taken'
        (taken / 'keep').mkdir(parents=True)
        helper.REMOTE = helper.BASE_REMOTE = helper.SCRATCH_ROOT = str(taken)
        with self.worker(), self.assertRaises(subprocess.CalledProcessError):
            helper.sync(helper.PROJECTS)
        self.assertEqual(['keep'], [path.name for path in taken.iterdir()])
        with self.assertRaisesRegex(SystemExit, 'records fixture:' + re.escape(str(scratch))):
            helper.restore_git(record)
        with patch.object(sys, 'argv', ['remote-dev', 'status']), self.assertRaisesRegex(SystemExit, 'only for sync and restore-git'):
            helper._main()

    def test_worktree_router_uses_control_state_only_if_registered(self):
        helper = self.helper
        worktree = self.base / 'checkout'
        self.git(helper.ROOT, 'worktree', 'add', '--quiet', '--detach', str(worktree))
        self.assertEqual(worktree, helper.launch_workspace(worktree))
        with patch('cluster_locations.workspace_root', return_value=worktree), \
                patch.object(sys, 'argv', ['remote-dev', 'gradle']), patch.dict(os.environ):
            os.environ.pop('REMOTE_DEV_WORKSPACE_ROOT', None)
            unregistered = router((helper.STATE,))
            self.assertEqual(worktree / '.remote-dev', unregistered.STATE)
            self.assertEqual(worktree, unregistered.ROOT)
        entry = helper.STATE / 'worktrees' / (hashlib.sha256(str(worktree).encode()).hexdigest() + '.json')
        entry.parent.mkdir()
        entry.write_text(json.dumps({'roots': [
            {'source': str(helper.ROOT / name), 'path': str(worktree / name)}
            for name in helper.PROJECTS
        ]}))
        self.assertEqual(helper.ROOT, helper.launch_workspace(worktree))
        override = self.base / 'override'
        override_state = override / '.remote-dev'
        override_state.mkdir(parents=True)
        (override_state / 'config.json').write_text(json.dumps(helper.CONFIG))
        fixture_states = (helper.STATE, override_state)
        with patch('cluster_locations.workspace_root', return_value=worktree), \
                patch.object(sys, 'argv', ['remote-dev', 'gradle']), patch.dict(os.environ):
            os.environ.pop('REMOTE_DEV_WORKSPACE_ROOT', None)
            automatic = router(fixture_states)
            self.assertEqual(helper.STATE, automatic.STATE)
            self.assertEqual(helper.ROOT, automatic.ROOT)
            os.environ['REMOTE_DEV_WORKSPACE_ROOT'] = str(override)
            explicit = router(fixture_states)
            self.assertEqual(override_state, explicit.STATE)
            self.assertEqual(override, explicit.ROOT)
            with patch('cluster_locations.workspace_root', return_value=helper.ROOT):
                explicit_with_local_state = router(fixture_states)
            self.assertEqual(helper.STATE, explicit_with_local_state.STATE)
            self.assertEqual(override, explicit_with_local_state.ROOT)

    def test_each_worker_slot_uses_its_checkout_shared_config(self):
        import remote_build
        helper = self.helper
        first = self.write('config/cloud/cloud.json', 'synthetic-first')
        self.write('config/.stash/generated.json', 'generated')
        self.write('.stash/root/kotlin/generated', 'generated')
        first.chmod(0o644)
        first.parent.chmod(0o755)
        first.parent.parent.chmod(0o755)
        self.write('.reaktor/shared-config', 'bestbuds\n')
        self.write('settings.gradle.kts', 'synthetic-settings')
        ownership = json.dumps({'privateBuilds': ['bestbuds'], 'locations': {'bestbuds': {
            'paper/reaktor-graph-v2': ['papers/reaktor-graph-v2'],
        }}})
        policy = self.write('.dependeasy-ownership.json', ownership)
        self.write('dependeasy/settings.gradle.kts', '')
        self.write('reaktor/settings.gradle.kts', '')
        self.write('bestbuds/settings.gradle.kts', '')
        self.write('bestbuds/.reaktor/shared-config', '')
        self.write('bestbuds/records/.archive-paths', 'report:dated-report\n')
        self.write('bestbuds/records/dated-report/receipt.json', '{}')
        figure = self.write('papers/reaktor-graph-v2/figure.txt', 'paper')
        helper.CONFIG['source_roots'] = {'bestbuds': []}
        self.assertNotIn('papers', helper.source_roots(helper.ROOT, ['bestbuds'], helper.CONFIG['source_roots']))
        helper.CONFIG['source_roots']['bestbuds'].append('papers')
        self.git(helper.ROOT, 'add', '-f', '.reaktor/shared-config', 'bestbuds/.reaktor/shared-config', 'bestbuds/records', 'papers')
        self.commit(helper.ROOT)
        helper.PROJECTS = ['bestbuds', 'reaktor', 'dependeasy']
        with self.worker():
            helper.sync(helper.PROJECTS)
        with contextlib.redirect_stdout(io.StringIO()):
            identity = remote_build.freeze(helper)
        helper.REMOTE = str(self.base / 'other-slot')
        (Path(helper.REMOTE) / '.remote-dev').mkdir(parents=True)
        first.write_text('synthetic-other')
        with self.worker():
            helper.sync(helper.PROJECTS)
        second = Path(helper.REMOTE)
        self.assertEqual('synthetic-first', (self.remote / 'config/cloud/cloud.json').read_text())
        self.assertEqual('synthetic-other', (second / 'config/cloud/cloud.json').read_text())
        for root in (self.remote, second):
            self.assertEqual('synthetic-settings', (root / 'settings.gradle.kts').read_text())
            self.assertEqual(0o600, (root / 'config/cloud/cloud.json').stat().st_mode & 0o777)
            self.assertEqual(0o700, (root / 'config/cloud').stat().st_mode & 0o777)
            self.assertEqual(0o700, (root / 'config').stat().st_mode & 0o777)
            self.assertEqual('bestbuds\n', (root / '.reaktor/shared-config').read_text())
            self.assertEqual('.reaktor/shared-config', self.git(
                root, 'ls-files', '--error-unmatch', '--', '.reaktor/shared-config'))
            self.assertEqual(policy.read_bytes(), (root / policy.name).read_bytes())
            self.assertFalse((root / 'bestbuds/records/dated-report/receipt.json').exists())
            self.assertIn('papers', self.git(root, 'sparse-checkout', 'list').splitlines())
            self.assertEqual(figure.read_bytes(), (root / figure.relative_to(helper.ROOT)).read_bytes())
            self.assertEqual('.reaktor/shared-config', self.git(
                root / 'bestbuds', 'ls-files', '--error-unmatch', '--', '.reaktor/shared-config'))
            self.assertTrue((root / 'bestbuds/.reaktor/shared-config').is_file())
            self.assertFalse((root / 'config/.stash').exists())
            self.assertFalse((root / '.stash').exists())
        self.assertEqual(0o644, first.stat().st_mode & 0o777)
        (second / 'config/cloud/cloud.json').chmod(0o644)
        (second / 'config/cloud').chmod(0o755)
        with self.worker():
            helper.sync(helper.PROJECTS)
        self.assertEqual(0o600, (second / 'config/cloud/cloud.json').stat().st_mode & 0o777)
        self.assertEqual(0o700, (second / 'config/cloud').stat().st_mode & 0o777)
        first.unlink()
        policy.unlink()
        with self.worker():
            helper.sync(helper.PROJECTS)
        self.assertFalse((second / 'config/cloud/cloud.json').exists())
        self.assertFalse((second / policy.name).exists())
        with self.worker():
            frozen = remote_build.materialize(helper, identity, 'worker')
            helper.ROOT = frozen
            helper.sync(helper.PROJECTS, frozen=True)
        self.assertEqual('synthetic-first', (second / 'config/cloud/cloud.json').read_text())
        self.assertEqual(0o600, (second / 'config/cloud/cloud.json').stat().st_mode & 0o777)
        self.assertEqual(0o700, (second / 'config/cloud').stat().st_mode & 0o777)
        self.assertEqual('synthetic-settings', (second / 'settings.gradle.kts').read_text())
        self.assertEqual(ownership, (second / policy.name).read_text())
        self.assertFalse((second / 'bestbuds/records/dated-report/receipt.json').exists())
        self.assertEqual(b'paper', (second / 'papers/reaktor-graph-v2/figure.txt').read_bytes())

    def test_inventory_reads_each_product_from_the_root_repository(self):
        helper = self.helper
        self.assertEqual(Path('.'), helper.source_repository('reaktor'))
        self.assertIsNone(helper.source_repository('site'))
        self.assertEqual([Path('.'), Path('reaktor/vendor/sdk')], helper.source_repositories('reaktor'))
        self.assertEqual([Path('.')], helper.source_repositories('bestbuds'))
        self.assertEqual(['.gitignore', 'src/New.kt', 'src/R.kt', 'vendor/sdk/S.kt'], helper.source_files('reaktor'))
        self.assertEqual(['B.kt'], helper.source_files('bestbuds'))
        self.assertEqual(['index.html'], helper.source_files('site'))

    def test_sync_includes_sibling_project_sources_without_registering_another_build(self):
        helper, remote = self.helper, self.remote
        self.write('.gitignore', (helper.ROOT / '.gitignore').read_text() + '!/.dependeasy-ownership.json\n!/tools/\n!/site/\n')
        policy = self.write('.dependeasy-ownership.json',
                            json.dumps({'privateBuilds': ['bestbuds'], 'projectRoots': helper.PROJECTS}))
        self.write('bestbuds/settings.gradle.kts',
                   'includeWithPath("nested", "../tools/core")\nincludeWithPath("site", "../tools/site")\n')
        self.write('tools/core/build.gradle.kts', '')
        self.write('tools/site/build.gradle.kts', '')
        self.write('tools/site/index.html', 'site')
        self.write('tools/.gitignore', 'node_modules/\n')
        self.write('tools/site/node_modules/cache.txt', 'ignored')
        self.git(helper.ROOT, 'add', '.gitignore', '.dependeasy-ownership.json', 'bestbuds/settings.gradle.kts', 'tools')
        self.commit(helper.ROOT, 'declare sibling projects')
        self.write('tools/core/Dirty.kt', 'untracked source')
        with self.worker():
            helper.sync(helper.PROJECTS)

        self.assertEqual(['bestbuds', 'reaktor'], helper.PROJECTS)
        self.assertEqual(['bestbuds', 'reaktor', 'tools'],
                         self.git(remote, 'sparse-checkout', 'list').split())
        self.assertEqual('untracked source', (remote / 'tools/core/Dirty.kt').read_text())
        self.assertEqual('site', (remote / 'tools/site/index.html').read_text())
        self.assertFalse((remote / 'tools/site/node_modules').exists())
        self.assertEqual(policy.read_bytes(), (remote / policy.name).read_bytes())
        policy.unlink()
        with self.worker():
            helper.sync(helper.PROJECTS)
        self.assertFalse((remote / policy.name).exists())

    def test_sync_pushes_the_root_once_retires_old_product_stores_and_limits_the_index(self):
        helper, remote = self.helper, self.remote
        old = remote / 'reaktor'
        (old / 'src').mkdir(parents=True)
        (old / 'src/Old.kt').write_text('old layout')
        self.git(old, 'init', '-q')
        self.git(old, 'add', '.')
        self.commit(old)
        (remote / '.remote-dev/reaktor.source.json').write_text(json.dumps(['src/Old.kt']))
        head = self.git(helper.ROOT, 'rev-parse', 'HEAD')
        with self.worker() as commands:
            self.assertEqual({Path('.'): head, Path('reaktor/vendor/sdk'): self.sdk}, helper.sync(helper.PROJECTS))
            self.assertEqual(2, len([argv for argv in commands if 'push' in argv]))
            self.assertEqual(head, self.git(remote, 'rev-parse', 'HEAD'))
            self.assertEqual(head, self.git(remote / 'reaktor', 'rev-parse', 'HEAD'))
            self.assertEqual(self.sdk, self.git(remote / 'reaktor/vendor/sdk', 'rev-parse', 'HEAD'))
            self.assertFalse((remote / 'reaktor/.git').exists())
            self.assertEqual(1, len(list((remote / '.remote-dev/retired-git').glob('reaktor-*.git'))))
            self.assertFalse((remote / 'reaktor/src/Old.kt').exists())
            self.assertFalse((remote / 'reaktor/ignored.txt').exists())
            self.assertEqual('untracked', (remote / 'reaktor/src/New.kt').read_text())
            self.assertEqual('sdk', (remote / 'reaktor/vendor/sdk/S.kt').read_text())
            self.assertEqual('bestbuds', (remote / 'bestbuds/B.kt').read_text())
            self.assertFalse((remote / 'gymbuddy').exists())
            self.assertEqual(['bestbuds', 'reaktor'], self.git(remote, 'sparse-checkout', 'list').split())
            outside = self.git(remote, 'ls-files', '-t', '--', 'gymbuddy').splitlines()
            self.assertTrue(outside and all(line.startswith('S ') for line in outside))
            self.assertEqual('', self.git(remote, 'status', '--porcelain', '--untracked-files=no', '--', 'bestbuds', 'reaktor'))
            self.assertEqual('reaktor/src/New.kt', self.git(helper.ROOT, 'ls-files', '--others', '--exclude-standard'))
            self.assertEqual(['bestbuds/local.properties', 'reaktor/local.properties', 'reaktor/src/New.kt'],
                             self.git(remote, 'ls-files', '--others', '--exclude-standard').splitlines())
            self.assertEqual(head, helper.SYNCED[(helper.REMOTE, '.')])
            commands.clear()
            helper.sync(helper.PROJECTS)
            self.assertFalse([argv for argv in commands if 'push' in argv])
            (helper.ROOT / 'reaktor/src/R.kt').unlink()
            self.write('bestbuds/C.kt', 'next')
            self.git(helper.ROOT, 'add', '-A', 'reaktor/src', 'bestbuds')
            self.commit(helper.ROOT, 'second')
            helper.sync(helper.PROJECTS)
            self.assertEqual(1, len([argv for argv in commands if 'push' in argv]))
            self.assertFalse((remote / 'reaktor/src/R.kt').exists())
            self.assertEqual('next', (remote / 'bestbuds/C.kt').read_text())
            self.assertEqual(self.git(helper.ROOT, 'rev-parse', 'HEAD'), self.git(remote / 'bestbuds', 'rev-parse', 'HEAD'))
            exclude = remote / '.git/info/exclude'
            self.assertEqual(1, exclude.read_text().count('# remote-dev: rules of the source root .gitignore\n'))
            self.write('.gitignore', (helper.ROOT / '.gitignore').read_text() + '/notes/\n')
            helper.sync(helper.PROJECTS)
            self.assertEqual(1, exclude.read_text().count('# remote-dev: rules of the source root .gitignore\n'))
            self.assertIn('!/reaktor/\n!/gymbuddy/\n/notes/\n# remote-dev: end of the source root .gitignore\n',
                          exclude.read_text())

    def test_receipt_head_is_the_worker_head_only_when_it_is_the_synced_revision(self):
        helper = self.helper
        with self.worker():
            helper.sync(helper.PROJECTS)
            head = self.git(helper.ROOT, 'rev-parse', 'HEAD')
            self.assertEqual((head, None), helper.worker_head('reaktor'))
            helper.SYNCED[(helper.REMOTE, '.')] = '0' * 40
            observed, reason = helper.worker_head('reaktor')
            self.assertIsNone(observed)
            self.assertIn('not at the synced revision ' + '0' * 40, reason)
            self.assertEqual((None, None), helper.worker_head('site'))
            helper.REMOTE = str(self.base / 'elsewhere')
            observed, reason = helper.worker_head('reaktor')
            self.assertIsNone(observed)
            self.assertIn('could not read HEAD', reason)

    def test_new_slot_takes_the_root_store_and_replaces_old_layout_copies(self):
        helper, remote = self.helper, self.remote
        with self.worker():
            helper.sync(helper.PROJECTS)
        (remote / '.git/index.lock').write_text('')
        (remote / 'bestbuds/.git').mkdir()
        (remote / 'bestbuds/.git/HEAD').write_text('ref: refs/heads/main\n')
        slot = remote / '.remote-dev/slots/job-1'
        (slot / 'reaktor/.git').mkdir(parents=True)
        (slot / 'reaktor/build').mkdir()
        (slot / 'reaktor/build/Stale.class').write_text('stale')
        with patch.object(helper, 'remote_python', side_effect=local_worker):
            helper.prepare_slot(str(slot))
        self.assertTrue((slot / '.git').is_dir())
        self.assertFalse((slot / '.git/index.lock').exists())
        self.assertFalse((slot / 'reaktor/.git').exists())
        self.assertFalse((slot / 'bestbuds/.git').exists())
        self.assertFalse((slot / 'reaktor/build').exists())
        self.assertEqual('reaktor', (slot / 'reaktor/src/R.kt').read_text())
        self.assertEqual(str(slot), self.git(slot / 'reaktor', 'rev-parse', '--show-toplevel'))
        self.assertEqual(self.git(helper.ROOT, 'rev-parse', 'HEAD'), self.git(slot / 'reaktor', 'rev-parse', 'HEAD'))
        self.assertEqual(self.sdk, self.git(slot / 'reaktor/vendor/sdk', 'rev-parse', 'HEAD'))
        self.assertEqual(['bestbuds', 'reaktor'], self.git(slot, 'sparse-checkout', 'list').split())

    def test_frozen_root_snapshot_carries_the_root_revision_to_the_worker(self):
        import remote_build
        import remote_retention
        helper, remote = self.helper, self.remote
        policy = self.write('.dependeasy-ownership.json', json.dumps({'privateBuilds': [], 'projectRoots': helper.PROJECTS}))
        head = self.git(helper.ROOT, 'rev-parse', 'HEAD')
        with contextlib.redirect_stdout(io.StringIO()):
            identity = remote_build.freeze(helper)
        manifest = json.loads((helper.STATE / 'snapshots' / identity / 'manifest.json').read_text())
        self.assertEqual({'.': head, 'reaktor/vendor/sdk': self.sdk}, manifest['repositories'])
        self.assertEqual({'bestbuds': '.', 'reaktor': '.'}, manifest['projects'])
        self.assertIn(policy.name, manifest['files'])
        slot = remote_retention.configured_slot_roots(helper.STATE, helper.CONFIG)[0] / 'worker'
        (slot / 'reaktor/.git').mkdir(parents=True)
        (slot / 'reaktor/vendor/sdk').mkdir(parents=True)
        (slot / 'reaktor/vendor/sdk/.git').write_text('gitdir: ../../../elsewhere\n')
        (slot / 'source-manifest.json').write_text(json.dumps({'files': {}, 'repositories': {'reaktor': 'f' * 40}}))
        self.assertEqual(slot, remote_build.materialize(helper, identity, 'worker'))
        self.assertTrue((slot / 'reaktor/vendor/sdk/.git').is_dir())
        self.assertEqual(self.sdk, self.git(slot / 'reaktor/vendor/sdk', 'rev-parse', 'HEAD'))
        self.assertTrue((slot / '.git').is_dir())
        self.assertFalse((slot / 'reaktor/.git').exists())
        self.assertEqual(str(slot), self.git(slot / 'reaktor', 'rev-parse', '--show-toplevel'))
        self.assertEqual(head, self.git(slot / 'reaktor', 'rev-parse', 'HEAD'))
        self.assertEqual(['bestbuds', 'reaktor'], self.git(slot, 'sparse-checkout', 'list').split())
        helper.ROOT = slot
        helper.REMOTE = str(remote / '.remote-dev/slots/worker')
        frozen = Path(helper.REMOTE)
        (frozen / '.remote-dev').mkdir(parents=True)
        with self.worker():
            helper.sync(helper.PROJECTS, frozen=True)
            remote_build.verify_worker(helper, identity)
        self.assertEqual(head, self.git(frozen, 'rev-parse', 'HEAD'))
        self.assertEqual(policy.read_bytes(), (frozen / policy.name).read_bytes())
        self.assertEqual(self.sdk, self.git(frozen / 'reaktor/vendor/sdk', 'rev-parse', 'HEAD'))
        self.assertEqual('untracked', (frozen / 'reaktor/src/New.kt').read_text())
        self.assertEqual(['bestbuds', 'reaktor'], self.git(frozen, 'sparse-checkout', 'list').split())
        self.assertIn('# remote-dev: rules of the source root .gitignore\n/*\n', (frozen / '.git/info/exclude').read_text())
        (frozen / 'reaktor/vendor/sdk/.git').rename(frozen / 'reaktor/vendor/sdk/.git-aside')
        with self.worker(), self.failing_worker(), self.assertRaises(subprocess.CalledProcessError) as caught:
            remote_build.verify_worker(helper, identity)
        self.assertIn('Worker repository has no readable Git store at reaktor/vendor/sdk/.git', caught.exception.stderr.decode())

    def test_registered_root_worktree_routes_into_its_top_and_a_plain_copy_does_not(self):
        helper = self.helper
        top = self.base / 'agents/pair/dev'
        self.git(helper.ROOT, 'worktree', 'add', '-q', '--detach', str(top))
        copy = self.base / 'agents/copy/dev'
        for name in helper.PROJECTS:
            (copy / name).mkdir(parents=True)
        registration = helper.STATE / 'worktrees' / ('c' * 64 + '.json')
        registration.parent.mkdir()
        def rows(checkout):
            return json.dumps({'roots': [{'source': str(helper.ROOT / name), 'path': str(checkout / name),
                                          'checkout': str(checkout)} for name in helper.PROJECTS]})
        registration.write_text(rows(copy))
        with self.assertRaises(SystemExit):
            helper.project_at(copy / 'bestbuds')
        registration.write_text(rows(top))
        self.assertEqual(('bestbuds', Path('modules')), helper.project_at(top / 'bestbuds/modules'))
        self.assertEqual(top, helper.ROOT)
        self.assertEqual(['bestbuds', 'reaktor'], helper.PROJECTS)
        self.assertEqual('c' * 64, helper.WORKTREE)
        self.assertEqual(Path('.'), helper.source_repository('reaktor'))

    def test_a_root_worktree_may_hold_a_configured_product_the_workspace_has_not_got_yet(self):
        helper = self.helper
        top = self.base / 'agents/move/dev'
        self.git(helper.ROOT, 'worktree', 'add', '-q', '--detach', str(top))
        (top / '.gitignore').write_text((top / '.gitignore').read_text() + '!/dependeasy/\n')
        (top / 'dependeasy/src').mkdir(parents=True)
        (top / 'dependeasy/src/D.kt').write_text('dependeasy')
        self.git(top, 'add', '.')
        self.commit(top)
        registration = helper.STATE / 'worktrees' / ('d' * 64 + '.json')
        registration.parent.mkdir()
        registration.write_text(json.dumps({'roots': [{'source': str(helper.ROOT / name), 'path': str(top / name),
                                                       'checkout': str(top)}
                                                      for name in ('bestbuds', 'reaktor', 'dependeasy')]}))
        with self.assertRaises(SystemExit):
            helper.project_at(top / 'dependeasy/src')
        self.assertIsNone(helper.WORKTREE)
        helper.CONFIG['projects'] = ['bestbuds', 'reaktor', 'dependeasy']
        (helper.STATE / 'config.json').write_text(json.dumps(helper.CONFIG))
        self.assertEqual(('dependeasy', Path('src')), helper.project_at(top / 'dependeasy/src'))
        self.assertEqual((top, ['bestbuds', 'reaktor', 'dependeasy'], 'd' * 64),
                         (helper.ROOT, helper.PROJECTS, helper.WORKTREE))
        self.assertEqual(Path('.'), helper.source_repository('dependeasy'))
        self.assertFalse(os.path.lexists(self.base / 'local/dependeasy'))

    def test_a_product_the_workspace_has_not_got_routes_only_from_a_worktree_of_the_workspace_repository(self):
        helper = self.helper
        helper.CONFIG['projects'] = ['bestbuds', 'reaktor', 'dependeasy']
        (helper.STATE / 'config.json').write_text(json.dumps(helper.CONFIG))
        registry = helper.STATE / 'worktrees'
        registry.mkdir()
        copy = self.base / 'agents/copy/dev'
        (copy / 'dependeasy').mkdir(parents=True)
        elsewhere = self.base / 'elsewhere'
        (elsewhere / 'dependeasy').mkdir(parents=True)
        (elsewhere / 'dependeasy/D.kt').write_text('dependeasy')
        self.git(elsewhere, 'init', '-q')
        self.git(elsewhere, 'add', '.')
        self.commit(elsewhere)
        foreign = self.base / 'agents/foreign/dev'
        self.git(elsewhere, 'worktree', 'add', '-q', '--detach', str(foreign))
        missing = self.base / 'agents/missing/dev'
        self.git(helper.ROOT, 'worktree', 'add', '-q', '--detach', str(missing))
        for top in (copy, foreign, missing):
            (registry / ('e' * 64 + '.json')).write_text(json.dumps({'roots': [
                {'source': str(helper.ROOT / 'dependeasy'), 'path': str(top / 'dependeasy'), 'checkout': str(top)}]}))
            with self.subTest(top=top.parent.name), self.assertRaises(SystemExit):
                helper.project_at(top / 'dependeasy')
        self.assertIsNone(helper.WORKTREE)
        self.assertEqual(self.base / 'local', helper.ROOT)



class UnregisteredWorktreeBuildTest(unittest.TestCase):
    def checkout(self, temporary):
        root = Path(temporary).resolve()
        source = root / 'dev'
        (source / 'reaktor').mkdir(parents=True)
        control = root / 'other/.remote-dev'
        control.mkdir(parents=True)
        (control / 'config.json').write_text(json.dumps({'host': 'worker', 'remote_root': '/fixture', 'projects': ['reaktor']}))
        environment = {'PATH': os.environ.get('PATH', ''), 'HOME': str(root),
                       'GIT_AUTHOR_NAME': 'cluster', 'GIT_AUTHOR_EMAIL': 'cluster@example.invalid',
                       'GIT_COMMITTER_NAME': 'cluster', 'GIT_COMMITTER_EMAIL': 'cluster@example.invalid'}
        def git(*arguments):
            subprocess.run(['git', '-C', str(source), *arguments], check=True, capture_output=True, env=environment)
        git('init', '-q', '-b', 'main')
        (source / 'reaktor/README.md').write_text('source\n')
        git('add', '-A')
        git('commit', '-qm', 'source')
        worktree = root / 'worktrees/lane'
        git('worktree', 'add', '-q', '-b', 'lane', str(worktree))
        shutil.copytree(Path(__file__).resolve().parent, worktree / 'reaktor/plane-machines/reaktor-cluster/tooling',
                        ignore=shutil.ignore_patterns('__pycache__', 'test_*'))
        wrapper = worktree / 'reaktor/gradlew'
        wrapper.write_text('#!/bin/sh\nprintf \'%s\\n\' "worker=$REMOTE_DEV_WORKER" "$@"\nexit 7\n')
        wrapper.chmod(0o755)
        return control, worktree

    def route(self, worktree, *arguments, **environment):
        tooling = worktree / 'reaktor/plane-machines/reaktor-cluster/tooling'
        inherited = {key: value for key, value in os.environ.items()
                     if not key.startswith(('REMOTE_DEV_', 'DEPENDEASY_', 'GIT_'))}
        return subprocess.run([sys.executable, str(tooling / 'remote-dev'), 'gradle', '--project-dir',
                               str(worktree / 'reaktor'), '--', *arguments], cwd=worktree, capture_output=True,
                              text=True, timeout=60, env={**inherited, **environment})

    def test_an_unregistered_worktree_builds_locally_under_the_machine_lease(self):
        with TemporaryDirectory() as temporary:
            control, worktree = self.checkout(temporary)
            build = self.route(worktree, ':app:test', '--offline', 'two words')
            self.assertEqual(7, build.returncode, build.stderr)
            self.assertEqual(['worker=1', ':app:test', '--offline', 'two words'], build.stdout.splitlines())
            self.assertIn(f'{worktree} is not registered for routed builds', build.stderr)
            self.assertIn('holds the local Gradle lease', build.stderr)
            self.assertNotIn('Traceback', build.stderr)
            self.assertFalse((worktree / '.remote-dev').exists())
            self.assertEqual({'config.json', 'local-gradle.line', 'local-gradle.lock'},
                             {path.name for path in control.iterdir()})

    def test_an_explicit_workspace_without_configuration_still_refuses(self):
        with TemporaryDirectory() as temporary:
            control, worktree = self.checkout(temporary)
            elsewhere = Path(temporary).resolve() / 'elsewhere/workspace'
            elsewhere.mkdir(parents=True)
            build = self.route(worktree, ':app:test', REMOTE_DEV_WORKSPACE_ROOT=str(elsewhere))
            self.assertNotEqual(0, build.returncode)
            self.assertNotIn('worker=', build.stdout)
            self.assertIn('config.json', build.stderr)
            self.assertEqual({'config.json'}, {path.name for path in control.iterdir()})


class SourceBuildPackagePreservationTest(unittest.TestCase):
    def test_source_tree_build_package_is_not_excluded_while_module_build_output_is(self):
        helper = router()
        self.assertFalse(helper.source_excluded('mobile/src/commonMain/kotlin/build/reaktor/App.kt', set()))
        self.assertFalse(helper.source_excluded('app/src/main/java/build/example/Main.kt', set()))
        self.assertTrue(helper.source_excluded('mobile/build/outputs/apk/debug/app.apk', set()))
        self.assertTrue(helper.source_excluded('build/reports/tests/index.html', set()))

    def test_slot_caches_preserves_src_build_package_and_marks_module_build_output(self):
        import remote_retention
        with TemporaryDirectory() as temporary:
            root = Path(temporary)
            src_pkg = root / 'app/src/commonMain/kotlin/build/reaktor'
            src_pkg.mkdir(parents=True)
            (src_pkg / 'App.kt').write_text('package build.reaktor\n')
            out_dir = root / 'app/build/outputs'
            out_dir.mkdir(parents=True)
            (out_dir / 'app.jar').write_text('jar')
            caches = remote_retention.slot_caches(root)
            self.assertIn(root / 'app/build', caches)
            self.assertNotIn(root / 'app/src/commonMain/kotlin/build', caches)


if __name__ == '__main__':
    unittest.main()
