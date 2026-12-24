"""Workspace cache budgets. Never follows symlinks or evicts open/active work."""
import contextlib
from concurrent.futures import ThreadPoolExecutor
import datetime
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time

import remote_retention
from cluster_locations import state_root, workspace_root
from hosts_contract import composite_projects, declared_source_roots, desktop_distributions, private_source, read_hosts_contract


TOOLS = Path(__file__).resolve().parent
ROOT = workspace_root(__file__)
STATE = state_root(ROOT)
GENERATED = remote_retention.GENERATED | {'.github_modules', 'Pods', 'DerivedData', 'xcode-derived',
                                        'SourcePackages', 'ModuleCache.noindex', 'Intermediates.noindex',
                                        'Index.noindex', 'SDKStatCaches.noindex', '.build'}
TEMP_PREFIXES = ('tmp', '.tmp', 'included', 'konan_temp', 'gradle', 'kotlin', 'jansi',
                 'reaktor', 'bestbuds', 'manna', 'gymbuddy', 'nexergy', 'hangar',
                 'claude-', 'codex-', 'webmcp', 'chromium-webmcp', 'pnpm-verify')
PROTECTED_NAMES = {'config.json', 'config', '.env', 'dev-auth-fixtures.json',
                   'dev-auth-fixtures.dev.json', 'docker-migration', 'build-cache',
                   'workspace.lock', *(name + '.lock' for name in remote_retention.LOCAL_LANE_LOCKS), 'worker-gradle.lock', 'worker-slot-1.lock',
                   'worker-slot-2.lock', 'publications.sqlite3', 'capture.lock',
                   'storage.lock', 'graph-activity.lock', 'storage-budget.json', 'storage-removals.jsonl', 'retention.json',
                   'storage-cleanup-20261013.json', 'cleanup-20261003.json',
                   'config.toml', 'kubeconfig', 'id_rsa', 'id_ed25519', 'credentials',
                   '.netrc', '.npmrc', '.pgpass', 'e2ee-candidate-20261029'}
SECRET_SUFFIXES = {'.key', '.keystore', '.jks', '.p12', '.p8', '.mobileprovision', '.pem', '.env'}
ROUTER = re.compile(r'''(?:^|[\s/'"])remote-dev(?:$|[\s'"])''')


def inside(path, root):
    return path == root or root in path.parents


def charged_sizes(paths):
    """Count every hard-link name, so the cap also holds for Finder's apparent size."""
    paths = [Path(p) for p in paths if os.path.lexists(p)]
    if not paths:
        return {}
    def measure(options):
        sizes = {path: 0 for path in paths}
        # Compiler temp roots can contain thousands of entries; stay below ARG_MAX.
        for start in range(0, len(paths), 128):
            batch = paths[start:start + 128]
            result = subprocess.run(['du', *options, *map(str, batch)],
                                    capture_output=True, text=True)
            if result.returncode:
                # Temp files can disappear while another process finishes its work.
                if all('No such file or directory' in line for line in result.stderr.splitlines()):
                    batch = [path for path in batch if os.path.lexists(path)]
                    result = subprocess.run(['du', *options, *map(str, batch)],
                                            capture_output=True, text=True) if batch else None
                if result and result.returncode:
                    raise OSError('Cannot measure managed storage: ' + result.stderr.strip()[:300])
            if result:
                for line in result.stdout.splitlines():
                    count, name = line.split('\t', 1)
                    path = Path(name)
                    sizes[path] = max(sizes.get(path, 0), int(count) * 1024)
        return sizes

    with ThreadPoolExecutor(max_workers=2) as scans:
        apparent, allocated = scans.map(measure, (['-A', '-l', '-sk'], ['-l', '-sk']))
    return {path: max(apparent.get(path, 0), allocated.get(path, 0)) for path in apparent.keys() | allocated.keys()}


def charged_bytes(paths):
    return sum(charged_sizes(paths).values())


def physical_sizes(paths):
    """Single-pass physical disk usage (deduplicating hardlinks & APFS clones)."""
    paths = [Path(p) for p in paths if os.path.lexists(p)]
    if not paths:
        return {}
    sizes = {path: 0 for path in paths}
    for start in range(0, len(paths), 128):
        batch = paths[start:start + 128]
        result = subprocess.run(['du', '-sk', *map(str, batch)],
                                capture_output=True, text=True)
        if result.returncode:
            if all('No such file or directory' in line for line in result.stderr.splitlines()):
                batch = [path for path in batch if os.path.lexists(path)]
                result = subprocess.run(['du', '-sk', *map(str, batch)],
                                        capture_output=True, text=True) if batch else None
            if result and result.returncode:
                raise OSError('Cannot measure managed storage: ' + result.stderr.strip()[:300])
        if result:
            for line in result.stdout.splitlines():
                count, name = line.split('\t', 1)
                path = Path(name)
                sizes[path] = max(sizes.get(path, 0), int(count) * 1024)
    return sizes


def physical_bytes(paths):
    return sum(physical_sizes(paths).values())


def open_paths():
    result = subprocess.run(['lsof', '-nP', '-u', str(os.getuid()), '-F', 'fn'],
                            capture_output=True, text=True, timeout=60)
    if result.returncode not in (0, 1) or not result.stdout:
        raise OSError('Cannot establish which temporary files are in use')
    files, working = set(), set()
    descriptor = None
    for line in result.stdout.splitlines():
        if line.startswith('f'):
            descriptor = line[1:]
        elif line.startswith('n/'):
            value = line[1:].removesuffix(' (deleted)')
            path = Path(os.path.realpath(value))
            (working if descriptor == 'cwd' else files).add(path)
    return files, working


def in_use(path, files, working, roots):
    path = Path(os.path.realpath(path))
    if any(inside(active, path) for active in files):
        return True
    native_workspace = native_checkout_workspace(path)
    for active in working:
        if any(inside(active, root) and active != root for root in roots):
            if inside(active, path) or inside(path, active) or (native_workspace is not None and inside(active, native_workspace)):
                return True
    return False


def use_index(files, working, roots):
    file_parents = {parent for path in files for parent in (path, *path.parents)}
    cwds = {path for path in working if any(inside(path, root) and path != root for root in roots)}
    cwd_parents = {parent for path in cwds for parent in (path, *path.parents)}
    return file_parents, cwds, cwd_parents


def indexed_in_use(path, index):
    path = Path(os.path.realpath(path))
    file_parents, cwds, cwd_parents = index
    return (path in file_parents or path in cwd_parents or native_checkout_workspace(path) in cwd_parents
            or any(parent in cwds for parent in (path, *path.parents)))


def temp_roots(root=ROOT):
    roots = []
    for base in [root, *(p for p in root.iterdir() if p.is_dir() and not p.is_symlink()
                           and not p.name.startswith('.'))]:
        for name in ('tmp', 'temp', '.tmp'):
            path = base / name
            if path.is_dir() and not path.is_symlink() and not any(inside(path, r) for r in roots):
                roots.append(path)
    if root.resolve() == ROOT:
        for path in (Path.home() / 'tmp', Path.home() / '.codex/tmp', Path.home() / '.claude/tmp'):
            if path.is_dir() and not path.is_symlink():
                roots.append(path.resolve())
    return roots


def registered_worktrees(root=ROOT, state=STATE):
    registry = state / 'worktrees'
    if not registry.is_dir():
        return []
    config = json.loads((state / 'config.json').read_text())
    projects = {(root / name).resolve() for name in config['projects']}
    result = []
    for file in sorted(registry.glob('*.json')):
        if file.is_symlink() or not re.fullmatch(r'[a-f0-9]{64}', file.stem):
            continue
        try:
            value = json.loads(file.read_text())
            roots = [(Path(entry['source']).resolve(), Path(entry['path']).resolve()) for entry in value['roots']]
            if not 1 <= len(roots) <= 16 or len({p.name for p, _ in roots}) != len(roots):
                continue
            if len({p.parent for _, p in roots}) != 1:
                continue
            checkout_root = roots[0][1].parent
            configured_sources = config.get('source_roots', {})
            sibling_sources = {name for source, _ in roots if source in projects
                               for name in declared_source_roots(checkout_root, source.name, configured_sources)}
            if any(source in projects for source, _ in roots):
                sibling_sources.update(composite_projects(checkout_root))
            for source, checkout in roots:
                allowed_source = source in projects or source.parent == root and source.name in sibling_sources
                if not allowed_source or checkout.name != source.name or checkout == source:
                    raise ValueError('Invalid worktree root')
                def located(directory):
                    lines = subprocess.run(['git', '-C', str(directory), 'rev-parse', '--path-format=absolute',
                                            '--show-toplevel', '--git-common-dir'],
                                           capture_output=True, text=True, check=True, timeout=10).stdout.splitlines()
                    if len(lines) != 2:
                        raise ValueError('Unreadable worktree root')
                    return Path(lines[0]).resolve(), Path(lines[1]).resolve()
                source_top, source_common = located(source if os.path.lexists(source) else Path(root).resolve())
                top, common = located(checkout)
                if common != source_common:
                    raise ValueError('Worktree belongs to another repository')
                prefix = source.relative_to(source_top)
                if len(prefix.parts) > 1 or top / prefix != checkout or not (top / '.git').is_file():
                    raise ValueError('Invalid worktree root')
            result.append((file.stem, roots))
        except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError):
            continue
    return result


def managed_temps(root=ROOT, system_roots=None, state=None):
    def owned(path):
        try:
            return path.lstat().st_uid == os.getuid()
        except FileNotFoundError:
            # Another process can finish and remove its temporary entry during the scan.
            return False

    state = state or state_root(root)
    workspace = temp_roots(root)
    # Relocating the workspace's durable state does not exempt its old temporary
    # containers and moved project temporary folders from the combined budget.
    if state.parent.resolve() != Path(root).resolve():
        workspace = list(dict.fromkeys([*workspace, *temp_roots(state.parent)]))
    entries = []
    for base in workspace:
        entries.extend(p for p in base.iterdir() if owned(p))
    for _, roots in registered_worktrees(root, state):
        for _, checkout in roots:
            top = checkout if os.path.lexists(checkout / '.git') else checkout.parent
            if owned(top) and not any(inside(top, entry) for entry in entries):
                entries.append(top)
                workspace.append(top)
    system = system_roots if system_roots is not None else [
        Path('/private/tmp'), Path(tempfile.gettempdir()).resolve(),
        Path(os.environ.get('TMPDIR', tempfile.gettempdir())).resolve()]
    for base in dict.fromkeys(system):
        if not base.is_dir():
            continue
        for path in base.iterdir():
            if path.name.lower().startswith(TEMP_PREFIXES) and owned(path):
                entries.append(path)
    return list(dict.fromkeys(entries)), workspace, list(dict.fromkeys(system))


def native_checkout_workspace(path):
    if path.name != 'native' or path.parent.parent.name != '.stash':
        return None
    workspace = path.parents[2]
    product = workspace / path.parent.name
    if not product.is_symlink() and any((product / settings).is_file() for settings in ('settings.gradle.kts', 'settings.gradle')):
        return workspace
    return None


def native_checkout_root(path):
    return native_checkout_workspace(path) is not None and not path.is_symlink() and path.is_dir()


def protected_tree(path):
    """Scratch Git checkouts and credentials survive eviction of their generated caches."""
    if protected_name(path):
        return True
    if path.is_symlink() or not path.is_dir():
        return False
    for directory, dirs, files in os.walk(path, followlinks=False):
        if '.git' in dirs or '.git' in files or ('HEAD' in files and {'objects', 'refs'} <= set(dirs)):
            return True
        if any(protected_name(Path(directory) / name) for name in dirs + files):
            return True
        dirs[:] = [name for name in dirs if name not in GENERATED
                   and not (Path(directory) / name).is_symlink()
                   and not native_checkout_root(Path(directory) / name)]
    return False


def protected_name(path):
    return (private_source(path) or path.name == '.state' or path.name in PROTECTED_NAMES or path.name.startswith('.env')
            or path.suffix.lower() in SECRET_SUFFIXES
            or (path.parent == Path.home() / '.codex/tmp' and path.name in {'arg0', 'path'}))


def change_times(path):
    stat = path.lstat()
    yield max(stat.st_mtime, stat.st_ctime)
    if path.is_dir() and not path.is_symlink():
        for directory, dirs, files in os.walk(path, followlinks=False):
            dirs[:] = [name for name in dirs if not (Path(directory) / name).is_symlink()]
            for name in dirs + files:
                try:
                    stat = (Path(directory) / name).lstat()
                except FileNotFoundError:
                    # A compiler can remove a temporary child after os.walk lists it.
                    continue
                # Deleting another hard link changes ctime without changing these inputs.
                yield stat.st_mtime


def newest_change(path):
    return max(change_times(path))


def remove(path):
    if path.is_symlink() or not path.is_dir():
        path.unlink()
    else:
        shutil.rmtree(path)


def tracked_paths(top):
    environment = {name: value for name, value in os.environ.items() if not name.startswith('GIT_')}
    def git(*args):
        return subprocess.run(['git', '-C', str(top), *args], capture_output=True, timeout=60, env=environment)
    try:
        listed = git('ls-files', '-z')
        if listed.returncode != 0:
            return set() if git('rev-parse', '--git-dir').returncode != 0 else None
    except (OSError, subprocess.SubprocessError):
        return None
    held = set()
    for name in os.fsdecode(listed.stdout).split('\0'):
        while name and name not in held:
            held.add(name)
            name = name.rpartition('/')[0]
    return held


def holds_tracked(path, listings):
    path = Path(os.path.abspath(path))
    top = next((directory for directory in (path, *path.parents) if os.path.lexists(directory / '.git')), None)
    if top is None:
        return False
    if top not in listings:
        listings[top] = tracked_paths(top)
    held = listings[top]
    relative = path.relative_to(top).as_posix()
    return held is None or (bool(held) if relative == '.' else relative in held)


def temp_candidates(entries):
    seen = set()
    def visit(path):
        if path in seen or protected_name(path):
            return
        seen.add(path)
        if path.name in GENERATED or native_checkout_root(path):
            yield path
            return
        if path.is_dir() and not path.is_symlink() and protected_tree(path):
            if (os.path.lexists(path / '.git') or
                    ((path / 'HEAD').is_file() and (path / 'objects').is_dir() and (path / 'refs').is_dir())):
                yield from generated_candidates(path)
                return
            for child in path.iterdir():
                if child.name == '.git':
                    continue
                if child.name in GENERATED or native_checkout_root(child):
                    yield child
                else:
                    # A temp container can hold both a Git checkout and unrelated old archives.
                    yield from visit(child)
        else:
            yield path
    for path in entries:
        yield from visit(path)


def generated_candidates(root):
    for directory, dirs, _ in os.walk(root, followlinks=False):
        for name in list(dirs):
            path = Path(directory) / name
            if name == '.git' or protected_name(path) or path.is_symlink():
                dirs.remove(name)
            elif name in GENERATED or native_checkout_root(path):
                dirs.remove(name)
                yield path


def orphaned_artifacts(state=STATE):
    """Archives whose receipt is gone: remote-dev never reuses them and no receipt can complete them."""
    parent = state / 'artifacts'
    if not parent.is_dir():
        return []
    return [path for path in sorted(parent.iterdir()) if path.is_dir() and not path.is_symlink()
            and not os.path.lexists(state / 'logs' / (path.name + '.json'))]


def quiet(path, idle):
    try:
        return not idle or time.time() - newest_change(path) >= idle
    except FileNotFoundError:
        return False


def orphan_report(state, idle, files, working):
    orphans = orphaned_artifacts(state)
    index = use_index(files, working, [state])
    sizes = charged_sizes(orphans)
    report = []
    for path in orphans:
        busy, settled = indexed_in_use(path, index), quiet(path, idle)
        report.append({'path': str(path), 'charged_bytes': sizes.get(path, 0), 'in_use': busy,
                       'quiet': settled, 'candidate': settled and not busy})
    return report


def process_table():
    """Start time and command line of every process, or None when they cannot be read."""
    result = subprocess.run(['/bin/ps', '-axww', '-o', 'pid=,lstart=,command='], capture_output=True,
                            text=True, env=dict(os.environ, LC_ALL='C'))
    if result.returncode or not result.stdout:
        return None
    table = {}
    for line in result.stdout.splitlines():
        fields = line.split(None, 6)
        if len(fields) >= 6 and fields[0].isdigit():
            table[int(fields[0])] = (' '.join(fields[1:6]), fields[6] if len(fields) > 6 else '')
    return table


def run_owner(pid=None):
    pid = os.getpid() if pid is None else pid
    result = subprocess.run(['/bin/ps', '-o', 'lstart=', '-p', str(pid)], capture_output=True, text=True,
                            env=dict(os.environ, LC_ALL='C'))
    return {'pid': pid, 'started': ' '.join(result.stdout.split()) or None}


def process_epoch(started):
    try:
        return time.mktime(time.strptime(started, '%a %b %d %H:%M:%S %Y'))
    except ValueError:
        return 0


def owner_alive(receipt, table):
    """A recorded owner still runs under its recorded start; an older receipt may belong to any router started before it."""
    owner = receipt.get('owner')
    if isinstance(owner, dict) and isinstance(owner.get('pid'), int):
        started = table.get(owner['pid'], (None, ''))[0]
        return started is not None and owner.get('started') in (None, started)
    try:
        written = datetime.datetime.fromisoformat(receipt['started']).timestamp()
    except (KeyError, TypeError, ValueError):
        return True
    return any(ROUTER.search(command) and process_epoch(started) <= written for started, command in table.values())


def abandoned_runs(state, idle, table):
    """Unfinished worker runs whose router exited; only `remote-dev resume` could still read their staged outputs."""
    logs = state / 'logs'
    if table is None or not logs.is_dir():
        return []
    runs = []
    for path in sorted(logs.glob('*.json')):
        receipt = remote_retention.read_json(path)
        if receipt.get('run_id') != path.stem or 'abandoned' in receipt or completed(receipt) or not quiet(path, idle):
            continue
        archive = state / 'artifacts' / path.stem
        if not owner_alive(receipt, table) and (not os.path.lexists(archive) or quiet(archive, idle)):
            runs.append((path, receipt))
    return runs


def abandoned_report(state, runs):
    archives = [state / 'artifacts' / path.stem for path, _ in runs]
    sizes = charged_sizes(archives)
    return [{'run': path.stem, 'artifacts': str(archive) if os.path.lexists(archive) else None,
             'charged_bytes': sizes.get(archive, 0), 'owner': receipt.get('owner')}
            for (path, receipt), archive in zip(runs, archives)]


def abandon(path, receipt):
    path.write_text(json.dumps(dict(receipt, abandoned=datetime.datetime.now().isoformat()), indent=2) + '\n')


def claim_run(state, run_id):
    """Make this process the owner of an unfinished run, unless its router still runs or its staged outputs expired."""
    path = state / 'logs' / (run_id + '.json')
    receipt = json.loads(path.read_text())
    owner = receipt.get('owner')
    if owner and not receipt.get('finished'):
        table = process_table()
        if table is None or owner_alive(receipt, table):
            raise ValueError(f'Run {run_id} still belongs to process {owner.get("pid")}; wait for it instead of resuming')
    archive = state / 'artifacts' / run_id
    staged = any(files for _, files in receipt.get('pending_publications', [])) or receipt.get('pending_xcode')
    if remote_retention.abandoned(receipt) and staged and (not archive.is_dir() or (archive / remote_retention.MARKER).exists()):
        raise ValueError(f'The staged outputs of run {run_id} expired after its router exited; build again')
    if remote_retention.abandoned(receipt):
        del receipt['abandoned']
    receipt['owner'] = run_owner()
    path.write_text(json.dumps(receipt, indent=2) + '\n')
    return receipt


def remote_candidates(state=STATE, idle=0, abandoned=(), held_locks=()):
    """Evict rematerializable slots, old archives/reports, then unpinned source backups."""
    active_slots = ({'local'} if 'local-gradle' in held_locks else set()) | (
        {'worker'} if 'worker-gradle' in held_locks else set()) | {
        f'local-{name.removeprefix("local-slot-")}' for name in held_locks if name.startswith('local-slot-')}
    for slots in remote_retention.configured_slot_roots(state):
        for path in slots.iterdir() if slots.exists() else []:
            if path.name not in active_slots and path.is_dir() and not path.is_symlink() and (path / 'source-manifest.json').is_file():
                yield 0, path
    orphans = set(orphaned_artifacts(state))
    for name in ('artifacts', 'runs'):
        parent = state / name
        if not parent.exists():
            continue
        for path in parent.iterdir():
            if path.is_symlink() or not path.is_dir():
                continue
            if path in orphans:
                if quiet(path, idle):
                    yield 1, path
                continue
            receipt_path = (state / 'logs' / (path.name + '.json')) if name == 'artifacts' else path / 'receipt.json'
            receipt = remote_retention.read_json(receipt_path)
            if completed(receipt) or (name == 'artifacts' and path.name in abandoned):
                yield 1, path
    snapshots = state / 'snapshots'
    pending = set()
    runs = state / 'runs'
    if runs.exists():
        for run in runs.iterdir():
            receipt = remote_retention.read_json(run / 'receipt.json')
            if not completed(receipt):
                pending.add(receipt.get('snapshot'))
    copies = sorted((p for p in snapshots.iterdir() if re.fullmatch('[0-9a-f]{64}', p.name)
                     and p.name not in pending and not p.is_symlink() and (p / 'manifest.json').is_file()),
                    key=lambda p: p.stat().st_mtime) if snapshots.exists() else []
    for index, path in enumerate(copies):
        yield (2 if index < len(copies) - 1 else 4), path
    for path in state.iterdir():
        if protected_name(path) or path.name in {'slots', 'slots.noindex', 'snapshots', 'runs', 'artifacts', 'snapshot-pins'}:
            continue
        if path.is_dir() and not path.is_symlink():
            if path.name == 'logs':
                for log in path.iterdir():
                    receipt = remote_retention.read_json(log if log.suffix == '.json' else log.with_suffix('.json'))
                    if completed(receipt) or log.stem in abandoned:
                        yield 3, log
            elif re.search(r'20\d{6}', path.name) or path.name == 'plans':
                yield 3, path


def completed(receipt):
    return (bool(receipt.get('finished') or remote_retention.abandoned(receipt))
            or receipt.get('status') in {'cancelled', 'failed', 'succeeded'}) and not receipt.get('workerMayContinue')


@contextlib.contextmanager
def graph_activity(state=STATE):
    with (state / 'graph-activity.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_SH)
        yield


@contextlib.contextmanager
def snapshot_pin(state, identity):
    if not identity:
        yield
        return
    if not re.fullmatch('[0-9a-f]{64}', identity):
        raise ValueError('Invalid snapshot identity')
    pins = state / 'snapshot-pins'
    pins.mkdir(exist_ok=True)
    with (pins / (identity + '.lock')).open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_SH)
        yield


@contextlib.contextmanager
def eviction_pin(path):
    """Hold the exclusive counterpart of a requested snapshot's lifetime lease."""
    if path.parent.name != 'snapshots' or not re.fullmatch('[0-9a-f]{64}', path.name):
        yield True
        return
    pins = path.parent.parent / 'snapshot-pins'
    pins.mkdir(exist_ok=True)
    with (pins / (path.name + '.lock')).open('a') as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            yield False
            return
        yield True


@contextlib.contextmanager
def remote_idle(state, held_locks=(), wait=False):
    while True:
        with contextlib.ExitStack() as stack:
            blocked = False
            for name in ('workspace', *remote_retention.LOCAL_LANE_LOCKS, 'worker-gradle', 'worker-slot-1', 'worker-slot-2', 'capture', 'graph-activity'):
                if name in held_locks:
                    continue
                lock = stack.enter_context((state / (name + '.lock')).open('a'))
                try:
                    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except BlockingIOError:
                    if not wait or name == 'graph-activity':
                        yield False
                        return
                    blocked = True
                    break
            if not blocked:
                yield True
                return
        time.sleep(1)


def disk_room(root, floor):
    return shutil.disk_usage(root).free - floor if floor else None


PROTECTION_SECONDS = 24 * 60 * 60
FAILED_RUN_ARCHIVE_SECONDS = 6 * 60 * 60
AGENTS = ('claude', 'codex')


def agent_kind(name):
    name = name.lower()
    return next((agent for agent in AGENTS if name == agent or name.startswith(agent + '-')), None)


def running_agents():
    result = subprocess.run(['/bin/ps', '-x', '-o', 'comm='], capture_output=True, text=True, timeout=15)
    if result.returncode or not result.stdout:
        raise OSError('Cannot establish which agent sessions are running')
    return {kind for command in result.stdout.splitlines() if (kind := Path(command.strip()).name.lower()) in AGENTS}


def session_guard(entries, files, working):
    home_temps = {Path.home() / f'.{agent}' / 'tmp': agent for agent in AGENTS}
    sessions = {path: home_temps.get(path.parent, agent_kind(path.name))
                for path in entries if path.is_dir() and not path.is_symlink()}
    sessions = {path: agent for path, agent in sessions.items() if agent}
    if not sessions:
        return lambda path: False
    running = running_agents()
    active = use_index(files, working, list(sessions))
    live = path_guard(path for path, agent in sessions.items() if agent in running or indexed_in_use(path, active))
    return lambda candidate: live(candidate) or any(
        (inside(candidate, path) or inside(path, candidate)) and not quiet(path, PROTECTION_SECONDS)
        for path in sessions)


def path_guard(paths):
    paths = set(paths)
    ancestors = {parent for path in paths for parent in (path, *path.parents)}
    return lambda path: path in ancestors or any(parent in paths for parent in path.parents)


def recent_worktree_receipts(state, cutoff):
    for path in state.glob('logs/*.json'):
        try:
            if path.is_symlink() or path.stat().st_mtime < cutoff:
                continue
        except FileNotFoundError:
            continue
        receipt = remote_retention.read_json(path)
        workspace = receipt.get('workspace_root')
        if receipt.get('run_id') == path.stem and isinstance(workspace, str) and Path(workspace).is_absolute():
            yield Path(workspace).resolve()


def worktree_activity(state, roots, files, working, idle):
    roots = set(roots)
    opened, _, cwd_parents = use_index(files, working, roots)
    cwds = cwd_parents | working
    receipts, inspected = set(), set()
    reasons = {}
    refresh_at = 0

    def checkout_for(path):
        checkout = None
        for parent in (path, *path.parents):
            if os.path.lexists(parent / '.git') and not parent.is_symlink():
                checkout = parent
            if parent in roots:
                return checkout

    def live_reason(checkout):
        if checkout in cwds:
            return 'live process cwd'
        if checkout in opened:
            return 'open file'
        if checkout in receipts:
            return 'recent router receipt'

    def activity(path):
        nonlocal refresh_at
        checkout = checkout_for(path)
        if checkout is None:
            return None
        reason = reasons.get(checkout) or live_reason(checkout)
        if reason is None and time.monotonic() >= refresh_at:
            files, working = open_paths()
            file_parents, _, cwd_parents = use_index(files, working, roots)
            opened.update(file_parents)
            cwds.update(cwd_parents | working)
            if idle:
                receipts.update(recent_worktree_receipts(state, time.time() - idle))
            refresh_at = time.monotonic() + 5
            reason = live_reason(checkout)
        if reason is None and idle and checkout not in inspected:
            inspected.add(checkout)
            cutoff = time.time() - idle
            try:
                if any(stamp >= cutoff for stamp in change_times(checkout)):
                    reason = 'recent worktree write'
            except OSError:
                reason = 'could not check worktree writes'
        if reason is not None:
            reasons[checkout] = reason
            return checkout, reason

    return activity


def local_verified_outputs(receipt):
    workspace = receipt.get('workspace_root')
    name = receipt.get('project')
    if not isinstance(workspace, str) or not Path(workspace).is_absolute() or not isinstance(name, str):
        return
    project = Path(workspace) / name
    log = receipt.get('log')
    if not isinstance(log, str) or not Path(log).is_file():
        return
    with Path(log).open(errors='replace') as output:
        matches = (re.fullmatch(r'> Task (:[^\s]+)(?: (UP-TO-DATE|FROM-CACHE|SKIPPED|NO-SOURCE|FAILED))?\n?', line)
                   for line in output)
        observed = {match[1] for match in matches if match and match[2] not in {'SKIPPED', 'NO-SOURCE', 'FAILED'}}
    desktop = desktop_distributions(Path(workspace), project, observed)
    public = read_hosts_contract(project).get('publicOutputs', {})
    for task in sorted(observed):
        for value in [*public.get(task, []), *('@repo/' + location for location in desktop.get(task, []))]:
            relative = Path(value.removeprefix('@repo/'))
            base = Path(workspace) if value.startswith('@repo/') else project
            if not relative.is_absolute() and relative.parts and '..' not in relative.parts and 'build' in relative.parts:
                yield base / relative


def verified_artifacts(state, now=None):
    now = time.time() if now is None else now
    cutoff = now - PROTECTION_SECONDS
    for receipt_path in (*state.glob('logs/*.json'), *state.glob('runs/*/receipt.json')):
        try:
            if receipt_path.is_symlink() or receipt_path.stat().st_mtime < cutoff:
                continue
            receipt = remote_retention.read_json(receipt_path)
            finished = datetime.datetime.fromisoformat(receipt['finished']).timestamp()
            if finished < cutoff:
                continue
            yield receipt_path
            log = receipt.get('log')
            if isinstance(log, str) and Path(log).is_absolute() and Path(log).is_file():
                yield Path(log)
            succeeded = receipt.get('exit_code') == 0 and not receipt.get('cancelled')
            directory = receipt.get('artifactDirectory')
            if (isinstance(directory, str) and Path(directory).is_absolute() and receipt.get('artifacts')
                    and (succeeded or finished >= now - FAILED_RUN_ARCHIVE_SECONDS)):
                yield Path(directory)
            if not succeeded:
                continue
            for value in receipt.get('verified_artifacts', []):
                if isinstance(value, str) and Path(value).is_absolute():
                    yield Path(value)
            if receipt.get('worker') == 'local' and 'verified_artifacts' not in receipt:
                yield from local_verified_outputs(receipt)
        except (FileNotFoundError, KeyError, TypeError, ValueError):
            continue


def removal_ledger(state):
    fd = os.open(state / 'storage-removals.jsonl', os.O_WRONLY | os.O_APPEND | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    return os.fdopen(fd, 'a')


def append_removal(ledger, run, section, entry):
    append_storage_event(ledger, run, section, 'removed_epoch', entry)


def append_storage_event(ledger, run, section, timestamp, entry):
    fcntl.flock(ledger, fcntl.LOCK_EX)
    try:
        ledger.write(json.dumps({'started_epoch': run, timestamp: time.time(), 'section': section, **entry}) + '\n')
        ledger.flush()
        os.fsync(ledger.fileno())
    finally:
        fcntl.flock(ledger, fcntl.LOCK_UN)


def enforce(paths, candidates, limit, target, files, working, roots, idle, dry_run=False, room=None,
            protected=lambda path: False, record=lambda entry: None,
            worktree_activity=lambda path: None, record_skip=lambda entry: None,
            sizer=None, precomputed_before=None, precomputed_sizes=None):
    measure_many = charged_sizes if sizer is None else sizer
    measure_total = charged_bytes if sizer is None else (lambda items: sum(sizer(items).values()))
    before = measure_total(paths) if precomputed_before is None else precomputed_before
    report = {'limit_bytes': limit, 'bytes_before': before, 'bytes_after': before, 'removed': []}
    goal = limit if room is None else max(0, min(limit, before + room))
    if goal < limit:
        target = target * goal // limit
        report['disk_bound_bytes'] = goal
    if before <= goal:
        report['within_limit'] = True
        return report
    remaining = before
    active_index = use_index(files, working, roots)
    dated = []
    for priority, path in candidates:
        try:
            dated.append((priority, path.lstat().st_mtime, path))
        except FileNotFoundError:
            continue
    candidates = [(priority, path) for priority, _, path in sorted(dated, key=lambda item: item[:2])]
    if precomputed_sizes is None:
        sizes = measure_many([path for _, path in candidates])
    else:
        missing = [path for _, path in candidates if path not in precomputed_sizes]
        sizes = dict(precomputed_sizes)
        if missing:
            sizes.update(measure_many(missing))
    listings = {}
    skipped_worktrees = set()

    def skip_worktree(path):
        active = worktree_activity(path)
        if active is None:
            return False
        checkout, reason = active
        if checkout not in skipped_worktrees:
            entry = {'path': str(checkout), 'reason': reason}
            report.setdefault('skipped', []).append(entry)
            if not dry_run:
                record_skip(entry)
            skipped_worktrees.add(checkout)
        return True

    for priority, path in candidates:
        if remaining <= target:
            break
        if not os.path.lexists(path) or skip_worktree(path) or indexed_in_use(path, active_index) or protected(path):
            continue
        if path.parent.name == 'logs' and os.path.lexists(path.parent.parent / 'artifacts' / path.stem):
            continue
        if holds_tracked(path, listings):
            report.setdefault('skipped', []).append({'path': str(path), 'reason': 'holds tracked files'})
            continue
        if not quiet(path, idle):
            continue
        with eviction_pin(path) as available:
            if not available or skip_worktree(path):
                continue
            size = sizes.get(path, 0)
            if not dry_run:
                try:
                    remove(path)
                except FileNotFoundError:
                    continue
                except PermissionError as error:
                    report.setdefault('skipped', []).append({'path': str(path), 'reason': str(error)})
                    continue
            entry = {'path': str(path), 'charged_bytes': size}
            if not dry_run:
                record(entry)
            report['removed'].append(entry)
            remaining -= size
    report['bytes_after'] = remaining if (dry_run or not report['removed']) else measure_total(paths)
    report['within_limit'] = report['bytes_after'] <= limit
    if not report['within_limit']:
        report['reason'] = 'Active/recent files, source checkouts or protected data require space; no unsafe deletion'
    return report


def prune_gradle_daemon_logs(open_files, max_age_seconds=48 * 3600, dry_run=False, gradle_home=None):
    """Prune closed Gradle daemon logs older than max_age_seconds without requiring build locks."""
    daemon_root = (gradle_home or (Path.home() / '.gradle')) / 'daemon'
    if not daemon_root.is_dir():
        return {'removed_count': 0, 'removed_bytes': 0}
    cutoff = time.time() - max_age_seconds
    removed_count = 0
    removed_bytes = 0
    for version_dir in daemon_root.iterdir():
        if not version_dir.is_dir():
            continue
        for entry in version_dir.glob('daemon-*.out.log'):
            try:
                if entry.is_symlink() or not entry.is_file():
                    continue
                resolved = str(entry.resolve())
                if resolved in open_files:
                    continue
                st = entry.stat()
                if st.st_mtime >= cutoff:
                    continue
                if not dry_run:
                    entry.unlink(missing_ok=True)
                removed_count += 1
                removed_bytes += st.st_size
            except OSError:
                continue
    return {'removed_count': removed_count, 'removed_bytes': removed_bytes}


def prune_publications_db(state, now=None, max_age_days=14, min_vacuum_bytes=50 * 1024 * 1024, dry_run=False):
    """Prune stale publication rows and reclaim SQLite space without blocking active builds."""
    import sqlite3
    db_path = Path(state) / 'publications.sqlite3'
    if not db_path.is_file() or db_path.is_symlink():
        return {'removed_rows': 0, 'vacuumed': False, 'reclaimed_bytes': 0}
    now = time.time() if now is None else now
    marker = Path(state) / '.publications-retention'
    if not dry_run and marker.is_file() and now - marker.stat().st_mtime < 86400:
        return {'removed_rows': 0, 'vacuumed': False, 'reclaimed_bytes': 0, 'throttled': True}
    size_before = db_path.stat().st_size
    cutoff = now - max_age_days * 86400
    removed_rows = 0
    vacuumed = False
    try:
        con = sqlite3.connect(str(db_path), timeout=1.0)
        try:
            total_rows = con.execute('SELECT count(*) FROM publications').fetchone()[0]
            stale_rows = con.execute(
                'SELECT count(*) FROM publications WHERE coalesce(published, source_epoch) < ?', (cutoff,)
            ).fetchone()[0]
            removed_rows = stale_rows
            if not dry_run:
                marker.write_text('')
                if stale_rows > 0:
                    con.execute('DELETE FROM publications WHERE coalesce(published, source_epoch) < ?', (cutoff,))
                    con.commit()
                if size_before >= min_vacuum_bytes and total_rows > 0 and (stale_rows >= total_rows * 0.1 or stale_rows >= 50_000):
                    con.execute('VACUUM')
                    vacuumed = True
        finally:
            con.close()
    except sqlite3.Error as error:
        return {'removed_rows': 0, 'vacuumed': False, 'reclaimed_bytes': 0, 'error': str(error)}
    size_after = db_path.stat().st_size if db_path.is_file() else 0
    return {
        'removed_rows': removed_rows,
        'vacuumed': vacuumed,
        'reclaimed_bytes': max(0, size_before - size_after),
    }


def cleanup(root=ROOT, state=STATE, config=None, dry_run=False, wait=False, held_locks=()):
    try:
        remote_retention.require_admission(state)
    except RuntimeError:
        return {'skipped': 'reviewed maintenance window'}
    config = config or json.loads((TOOLS / 'storage-limits.json').read_text())
    remote_limit = int(config['remote_limit_bytes'])
    tmp_limit = int(config['tmp_limit_bytes'])
    fraction = float(config.get('cleanup_target_fraction', 0.8))
    idle = int(config.get('minimum_idle_seconds', 900))
    floor = int(config.get('minimum_free_bytes', 0))
    if min(remote_limit, tmp_limit) <= 0 or not 0 < fraction <= 1 or idle < 0 or floor < 0:
        raise ValueError('Invalid storage budget')
    state.mkdir(parents=True, exist_ok=True)
    with (state / 'storage.lock').open('a') as mutex:
        try:
            fcntl.flock(mutex, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            if not wait:
                return {'skipped': 'storage cleanup already running'}
            fcntl.flock(mutex, fcntl.LOCK_EX)
        files, working = open_paths()
        entries, workspace, system = managed_temps(root, state=state)
        report = {'started_epoch': time.time(), 'dry_run': dry_run,
                  'free_bytes_before': shutil.disk_usage(root).free, 'minimum_free_bytes': floor,
                  'tmp_workspace_roots': list(map(str, workspace)),
                  'tmp_system_roots': list(map(str, system))}
        artifact_guard = path_guard(verified_artifacts(state, report['started_epoch']))
        agent_guard = session_guard(entries, files, working)
        worktree_guard = worktree_activity(state, workspace + system, files, working, idle)
        def enforce_section(section, *args, **kwargs):
            if dry_run:
                return enforce(*args, **kwargs)
            with removal_ledger(state) as ledger:
                return enforce(*args, **kwargs,
                               record=lambda entry: append_removal(ledger, report['started_epoch'], section, entry),
                               record_skip=lambda entry: append_storage_event(ledger, report['started_epoch'], section,
                                                                             'skipped_epoch', entry))

        report['tmp'] = enforce_section('tmp', entries, ((0, p) for p in temp_candidates(entries)),
                                tmp_limit, int(tmp_limit * fraction), files, working,
                                workspace + system, idle, dry_run, disk_room(root, floor),
                                protected=lambda path: artifact_guard(path) or agent_guard(path),
                                worktree_activity=worktree_guard)
        # Measure remote storage & prepare eviction candidates OUTSIDE build locks so
        # slow du/lsof walks never stall concurrent builds or artifact publications.
        remote_room = disk_room(root, floor)
        remote_before = physical_bytes([state])
        remote_goal = remote_limit if remote_room is None else max(0, min(remote_limit, remote_before + remote_room))
        orphans = orphan_report(state, idle, files, working)
        runs = abandoned_runs(state, idle, process_table())
        abandoned = abandoned_report(state, runs)
        if remote_before <= remote_goal and not runs:
            report['remote'] = {'limit_bytes': remote_limit, 'bytes_before': remote_before,
                                'bytes_after': remote_before, 'removed': [], 'within_limit': True,
                                'orphans': orphans, 'abandoned': abandoned}
            if remote_goal < remote_limit:
                report['remote']['disk_bound_bytes'] = remote_goal
        else:
            pre_candidates = list(remote_candidates(state, idle, {path.stem for path, _ in runs}, held_locks))
            pre_sizes = physical_sizes([path for _, path in pre_candidates]) if remote_before > remote_goal else {}
            with remote_idle(state, held_locks, wait) as available:
                if available:
                    if not dry_run:
                        for path, receipt in runs:
                            abandon(path, receipt)
                    report['remote'] = enforce_section(
                        'remote', [state], pre_candidates,
                        remote_limit, int(remote_limit * fraction), files, working, [state],
                        0, dry_run, remote_room, protected=artifact_guard,
                        sizer=physical_sizes, precomputed_before=remote_before, precomputed_sizes=pre_sizes)
                    report['remote']['orphans'] = orphans
                    report['remote']['abandoned'] = abandoned
                else:
                    report['remote'] = {'skipped': 'active build or graph', 'limit_bytes': remote_limit,
                                        'bytes_after': remote_before, 'within_limit': remote_before <= remote_limit}
        report['gradle_daemon_logs'] = prune_gradle_daemon_logs(files, dry_run=dry_run)
        report['publications_db'] = prune_publications_db(state, dry_run=dry_run)
        report['free_bytes_after'] = shutil.disk_usage(root).free
        report['finished_epoch'] = time.time()
        if not dry_run:
            path = state / 'storage-budget.json'
            path.write_text(json.dumps(report, indent=2) + '\n')
        return report


def _fresh_cached_budget(root, state, config):
    interval = int(config.get('interval_seconds', 300))
    if interval <= 0:
        return None
    budget_path = state / 'storage-budget.json'
    if budget_path.is_symlink() or not budget_path.is_file():
        return None
    try:
        report = json.loads(budget_path.read_text())
    except (OSError, ValueError):
        return None
    if not isinstance(report, dict) or report.get('dry_run') is not False:
        return None
    finished = report.get('finished_epoch')
    now = time.time()
    if not isinstance(finished, (int, float)) or finished > now or now - finished >= interval:
        return None
    if report.get('remote', {}).get('within_limit') is not True:
        return None
    if report.get('tmp', {}).get('within_limit') is not True:
        return None
    floor = int(config.get('minimum_free_bytes', 0))
    free_after = report.get('free_bytes_after')
    if not isinstance(free_after, (int, float)):
        return None
    free_now = shutil.disk_usage(root).free
    if free_now < floor:
        if now - finished >= min(interval, 60) or free_now < free_after - 256 * 1024 ** 2:
            return None
    elif free_now < free_after - 2 * 1024 ** 3:
        return None
    return report


def _background_refresh_budget(root, state, config):
    """When the last budget passed and ample free space remains, refresh asynchronously instead of stalling builds."""
    budget_path = state / 'storage-budget.json'
    if budget_path.is_symlink() or not budget_path.is_file():
        return None
    try:
        report = json.loads(budget_path.read_text())
    except (OSError, ValueError):
        return None
    if not isinstance(report, dict) or report.get('dry_run') is not False:
        return None
    if report.get('remote', {}).get('within_limit') is not True or report.get('tmp', {}).get('within_limit') is not True:
        return None
    free_after = report.get('free_bytes_after')
    if not isinstance(free_after, (int, float)):
        return None
    floor = int(config.get('minimum_free_bytes', 0))
    free_now = shutil.disk_usage(root).free
    if free_now < floor + 10 * 1024 ** 3 or free_now < free_after - 2 * 1024 ** 3:
        return None
    dev_storage = TOOLS / 'dev-storage'
    if dev_storage.is_file():
        try:
            subprocess.Popen([sys.executable, str(dev_storage), 'cleanup', '--quiet'],
                             stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                             start_new_session=True)
        except OSError:
            return None
        return dict(report, background_refresh=True)
    return None


def automatic(helper, held_locks=(), strict=True):
    try:
        target_root = helper.ROOT if helper.ROOT == ROOT else ROOT
        config = json.loads((TOOLS / 'storage-limits.json').read_text())
        cached = _fresh_cached_budget(target_root, helper.STATE, config)
        if cached is not None:
            return cached
        deferred = _background_refresh_budget(target_root, helper.STATE, config)
        if deferred is not None:
            return deferred
        result = cleanup(root=target_root,
                         state=helper.STATE, held_locks=held_locks)
        if strict and result.get('skipped') == 'storage cleanup already running':
            floor = int(config.get('minimum_free_bytes', 0))
            free_now = shutil.disk_usage(target_root).free
            within_disk = free_now >= floor
            result['remote'] = {'within_limit': within_disk, 'deferred': True}
            result['tmp'] = {'within_limit': within_disk, 'deferred': True}
        elif strict and result.get('skipped'):
            entries, _, _ = managed_temps(ROOT, state=helper.STATE)
            result['remote'] = {'within_limit': physical_bytes([helper.STATE]) <= config['remote_limit_bytes']}
            result['tmp'] = {'within_limit': charged_bytes(entries) <= config['tmp_limit_bytes']}
        for name in ('remote', 'tmp'):
            section = result.get(name, {})
            if strict and section.get('within_limit') is False:
                raise ValueError(f'{name} storage exceeds its budget; close active work and run {TOOLS / "dev-storage"} cleanup')
        return result
    except (OSError, subprocess.SubprocessError) as error:
        if strict:
            raise ValueError(f'Cannot check storage budgets before starting this build: {error}') from error
        print(f'Storage cleanup deferred: {error}', flush=True)
        return {'error': str(error)}
