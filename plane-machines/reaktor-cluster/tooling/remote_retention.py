"""Bound disposable local build payloads; retain source, receipts and diagnostics."""
import contextlib
import datetime
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import time


MAX_LOCAL_SLOTS = 4
LOCAL_LANE_LOCKS = ('local-gradle', *(f'local-slot-{index}' for index in range(1, MAX_LOCAL_SLOTS)))
WORKER_LANE_LOCKS = ('worker-gradle', 'worker-slot-1', 'worker-slot-2')

MARKER = '.payload-pruned.json'
DIAGNOSTICS = {'reports', 'test-results', 'hangar-flows', 'hangar-shards', 'dependeasy'}
GENERATED = {'build', '.gradle', '.kotlin', '.cxx', 'node_modules'}



def configured_slot_roots(state, config=None):
    state = Path(state).absolute()
    if state != Path(os.path.normpath(state)):
        raise ValueError('State path must be normalized')
    if config is None:
        path = state / 'config.json'
        config = json.loads(path.read_text()) if path.exists() else {}
    value = config.get('local_slots_root', str(state / 'slots'))
    if not isinstance(value, str) or not value or '\n' in value or '\0' in value:
        raise ValueError('Invalid configured slot root')
    configured = Path(value)
    if not configured.is_absolute() or configured != Path(os.path.normpath(value)) or '..' in configured.parts:
        raise ValueError('Slot root must be absolute and normalized')
    if configured.parent != state or configured.name not in {'slots', 'slots.noindex'}:
        raise ValueError('Slot root must be a managed state child')
    roots = [configured] + [state / name for name in ('slots', 'slots.noindex') if os.path.lexists(state / name)]
    for path in roots:
        if any(parent.is_symlink() for parent in (path, *path.parents)):
            raise ValueError('Slot roots and their ancestors must be real directories')
        if path.exists() and not path.is_dir():
            raise ValueError('Slot root is not a directory')
    return tuple(dict.fromkeys(roots))


def receipt_root_matches(receipt, expected):
    original = receipt.get('remote_root')
    if original is None:
        return not any(part.endswith('.noindex') for part in Path(expected).parts)
    return original == expected


def require_admission(state):
    marker = Path(state) / 'maintenance.json'
    if os.path.lexists(marker):
        if marker.is_symlink() or not marker.is_file():
            raise RuntimeError('Maintenance gate is unreadable; admission refused')
        value = json.loads(marker.read_text())
        if value.get('active') is not False:
            raise RuntimeError('Reviewed maintenance window: new work is not admitted')


def read_json(path):
    try:
        value = json.loads(path.read_text())
        return value if isinstance(value, dict) else {}
    except (OSError, ValueError):
        return {}


def abandoned(receipt):
    """When storage cleanup found the run's router gone; any other value in the field is someone else's note."""
    try:
        return datetime.datetime.fromisoformat(receipt.get('abandoned'))
    except (TypeError, ValueError):
        return None


def allocated_bytes(path):
    # du counts hard links once within each tree and does not traverse symlinks.
    result = subprocess.run(['du', '-sk', str(path)], capture_output=True, text=True, check=True)
    return int(result.stdout.split()[0]) * 1024


def payloads(helper):
    archive = helper.STATE / 'artifacts'
    for root in sorted(archive.iterdir(), reverse=True) if archive.exists() else []:
        if root.is_symlink() or not root.is_dir() or read_json(root / MARKER).get('complete'):
            continue
        receipt = read_json(helper.STATE / 'logs' / (root.name + '.json'))
        if not receipt.get('finished') and not abandoned(receipt):
            continue
        family = receipt.get('artifact_family') or helper.artifact_family(receipt.get('tasks', []))
        projects = tuple(p.name for p in root.iterdir() if p.is_dir() and not p.is_symlink())
        successful = (bool(receipt.get('finished')) and receipt.get('exit_code') == 0
                      and not receipt.get('copy_error') and not (root / MARKER).exists())
        yield root, tuple((name, family) for name in projects) if successful else ()
    runs = helper.STATE / 'runs'
    for run in sorted(runs.iterdir(), reverse=True) if runs.exists() else []:
        if run.is_symlink() or not run.is_dir():
            continue
        root = run / 'artifacts'
        receipt = read_json(run / 'receipt.json')
        if (root.is_dir() and not root.is_symlink() and not read_json(root / MARKER).get('complete')
                and receipt.get('finished') and not receipt.get('workerMayContinue')):
            yield root, ()  # Isolated evidence is never an rsync reference.


def trim_payload(root):
    """Keep only declared report subtrees, without following their symlinks."""
    marker = {'pruned': datetime.datetime.now().isoformat(), 'retained': sorted(DIAGNOSTICS),
              'complete': False}
    # An interrupted cleanup must never leave a partial rsync reference eligible.
    (root / MARKER).write_text(json.dumps(marker) + '\n')
    removed = 0
    for directory, dirs, files in os.walk(root, topdown=False, followlinks=False):
        path = Path(directory)
        parts = path.relative_to(root).parts
        if any(part == 'build' and i + 1 < len(parts) and parts[i + 1] in DIAGNOSTICS
               for i, part in enumerate(parts)):
            continue
        for filename in files:
            if path == root and filename == MARKER:
                continue
            (path / filename).unlink()
            removed += 1
        for name in dirs:
            entry = path / name
            if entry.is_symlink():
                entry.unlink()
            elif not any(entry.iterdir()):
                entry.rmdir()
    marker['complete'] = True
    (root / MARKER).write_text(json.dumps(marker) + '\n')
    return removed


def slot_caches(root):
    paths = []
    for directory, dirs, _ in os.walk(root, followlinks=False):
        rel_parts = Path(directory).relative_to(root).parts
        for name in list(dirs):
            path = Path(directory) / name
            if name == '.git' or path.is_symlink():
                dirs.remove(name)
            elif name in GENERATED and not (name == 'build' and 'src' in rel_parts):
                dirs.remove(name)
                paths.append(path)
    return paths


def cache_bytes(paths):
    if not paths:
        return 0
    result = subprocess.run(['du', '-sk', *map(str, paths)], capture_output=True, text=True, check=True)
    return sum(int(line.split()[0]) * 1024 for line in result.stdout.splitlines())


def trim_slot(root, protected=lambda path: False, record=lambda path: None):
    paths = [path for path in slot_caches(root) if not protected(path)]
    for path in paths:
        shutil.rmtree(path)
        record(path)
    return list(map(str, paths))


@contextlib.contextmanager
def idle_locks(state, wait=False, held_locks=(), worker_only=False):
    names = WORKER_LANE_LOCKS if worker_only else (
        'graph-activity', 'workspace', *LOCAL_LANE_LOCKS, *WORKER_LANE_LOCKS, 'capture')
    while True:
        with contextlib.ExitStack() as locks:
            blocked = None
            for name in names:
                if name in held_locks:
                    continue
                lock = locks.enter_context((state / (name + '.lock')).open('a'))
                try:
                    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError:
                    blocked = name
                    break
            if blocked is None:
                yield True
                return
            if not wait:
                yield False
                return
        # Builds can hold a worker lease while acquiring the local publication
        # lease. Release every cleanup lock before waiting for either host.
        print(f'Waiting for {blocked} lock before cleanup', file=sys.stderr if worker_only else sys.stdout, flush=True)
        time.sleep(1)


def mirror_registrations(state, directory, archived=False):
    root = state / directory
    if root.is_symlink():
        raise ValueError(f'Unexpected symbolic link at {directory}')
    try:
        paths = list(root.iterdir())
    except FileNotFoundError:
        return []
    names = []
    for path in paths:
        if not re.fullmatch(r'[a-f0-9]{64}\.json', path.name):
            continue
        if archived:
            info = path.lstat()
            if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid() or not read_json(path).get('roots'):
                continue
        names.append(path.stem)
    return sorted(names)


def retire_missing_worktrees(state, min_age_seconds=2 * 60 * 60, dry_run=False):
    """Move worktree registrations whose local checkouts no longer exist into worktrees-retired."""
    live_dir = state / 'worktrees'
    retired_dir = state / 'worktrees-retired'
    if not live_dir.is_dir() or live_dir.is_symlink():
        return []
    now = time.time()
    retired = []
    for path in sorted(live_dir.iterdir()):
        if not re.fullmatch(r'[a-f0-9]{64}\.json', path.name) or path.is_symlink():
            continue
        try:
            info = path.lstat()
            if not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid():
                continue
            if min_age_seconds > 0 and now - info.st_mtime < min_age_seconds:
                continue
            document = read_json(path)
            roots = document.get('roots')
            if not isinstance(roots, list) or not roots:
                continue
            if not all(isinstance(entry, dict) and isinstance(entry.get('source'), str)
                       and isinstance(entry.get('path'), str) for entry in roots):
                continue
            if not any(os.path.lexists(entry['source']) for entry in roots):
                continue
            if any(os.path.lexists(entry['path']) for entry in roots):
                continue
            retired.append(path.stem)
            if not dry_run:
                retired_dir.mkdir(parents=True, exist_ok=True)
                destination = retired_dir / path.name
                if not destination.exists():
                    path.replace(destination)
                else:
                    path.unlink(missing_ok=True)
        except OSError:
            continue
    return retired


def cleanup_worker_mirrors(helper, dry_run=False, wait=False):
    try:
        source = Path(__file__).with_name('worker_mirror_retention.py').read_text()

        def worker(action, **arguments):
            response = helper.remote_python(source, action, helper.BASE_REMOTE, json.dumps(arguments),
                                            capture_output=True, text=True)
            return json.loads(response.stdout)

        with contextlib.nullcontext(True) if dry_run else idle_locks(helper.STATE, wait, worker_only=True) as idle:
            if not idle:
                return {'skipped': 'a worker slot is in use'}
            newly_retired = retire_missing_worktrees(helper.STATE, dry_run=dry_run)
            live = mirror_registrations(helper.STATE, 'worktrees')
            retired = mirror_registrations(helper.STATE, 'worktrees-retired', archived=True)
            if dry_run and newly_retired:
                live = [name for name in live if name not in newly_retired]
                retired = sorted(set(retired) | set(newly_retired))
            report = worker('inspect', live=live, retired=retired)
            if newly_retired:
                report['retired_missing_registrations'] = newly_retired
            if dry_run:
                return report
            for entry in report['eligible']:
                name = entry['name']
                try:
                    if (name in mirror_registrations(helper.STATE, 'worktrees')
                            or name not in mirror_registrations(helper.STATE, 'worktrees-retired', archived=True)):
                        outcome = {**entry, 'reason': 'registration changed since inspection'}
                    else:
                        outcome = worker('remove', expected=entry)
                except (OSError, subprocess.SubprocessError, ValueError) as error:
                    outcome = {**entry, 'reason': 'worker removal did not complete', 'error': type(error).__name__}
                report['kept' if 'reason' in outcome else 'removed'].append(outcome)
            return report
    except (OSError, subprocess.SubprocessError, ValueError) as error:
        detail = (getattr(error, 'stderr', None) or str(error)).strip().splitlines()
        return {'skipped': detail[-1] if detail else type(error).__name__}


def cleanup(helper, dry_run=False, trim_slots=False, wait=False, held_locks=()):
    """Skip busy workspaces; every mutating build owns at least one of these locks."""
    with idle_locks(helper.STATE, wait, held_locks) as idle, contextlib.ExitStack() as stack:
        if not idle:
            return {'skipped': 'build or source capture in progress'}
        config = helper.CONFIG
        budget = int(config.get('artifact_retention_mib', 8192)) * 1024 * 1024
        slot_budget = int(config.get('slot_retention_mib', 4096)) * 1024 * 1024
        if budget < 0 or slot_budget < 0:
            raise ValueError('Retention budgets must be nonnegative')
        report_path = helper.STATE / 'retention.json'
        before = shutil.disk_usage(helper.STATE).free
        report = {'started': datetime.datetime.now().isoformat(), 'dry_run': dry_run,
                  'free_bytes_before': before, 'artifact_budget_bytes': budget,
                  'slot_budget_bytes': slot_budget, 'pruned_payloads': [], 'trimmed_slots': []}
        import workspace_storage
        protected = workspace_storage.path_guard(workspace_storage.verified_artifacts(helper.STATE))
        start = time.time()
        ledger = None if dry_run else stack.enter_context(workspace_storage.removal_ledger(helper.STATE))

        def record(section, path, **fields):
            workspace_storage.append_removal(ledger, start, section, {'path': str(path), **fields})

        entries = sorted(payloads(helper), key=lambda item: item[0].parent.name
                         if item[0].name == 'artifacts' else item[0].name, reverse=True)
        retained, covered = 0, set()
        for root, keys in entries:
            size = allocated_bytes(root)
            needed = bool(set(keys) - covered)
            if protected(root) or needed and retained + size <= budget:
                retained += size
                covered.update(keys)
                continue
            report['pruned_payloads'].append({'path': str(root), 'allocated_bytes_before': size})
            if not dry_run:
                count = trim_payload(root)
                record('retention-payload', root, removed_files=count)
                print(f'Pruned generated payload: {root}', flush=True)
        slots = [slot for base in configured_slot_roots(helper.STATE, helper.CONFIG) if base.exists() for slot in sorted(base.iterdir())]
        for slot in slots:
            if slot.is_symlink() or not slot.is_dir():
                continue
            if trim_slots or cache_bytes(slot_caches(slot)) > slot_budget:
                report['trimmed_slots'].append(str(slot))
                if not dry_run:
                    report.setdefault('removed_slot_directories', []).extend(
                        trim_slot(slot, protected, lambda path: record('retention-slot', path)))
                    print(f'Trimmed isolated build caches: {slot}', flush=True)
        report['retained_payload_bytes'] = retained
        report['free_bytes_after'] = shutil.disk_usage(helper.STATE).free
        report['finished'] = datetime.datetime.now().isoformat()
        if not dry_run:
            report_path.write_text(json.dumps(report, indent=2) + '\n')
        return report


def automatic(helper, held_locks=()):
    report = helper.STATE / 'retention.json'
    interval = int(helper.CONFIG.get('retention_interval_seconds', 0))
    if interval < 0:
        print('Local build retention deferred: interval must be nonnegative', flush=True)
        return
    if report.exists() and time.time() - report.stat().st_mtime < interval:
        return
    try:
        cleanup(helper, held_locks=held_locks)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print(f'Local build retention deferred: {error}', flush=True)
