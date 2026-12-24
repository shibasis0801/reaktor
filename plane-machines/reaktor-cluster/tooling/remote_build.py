"""Frozen Gradle invocation; transport and artifact adapters stay in remote-dev."""
import contextlib
import ctypes
import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shlex
import shutil
import stat
import subprocess
import tempfile
import threading
import time
import uuid
import sys
import re
import remote_retention
from hosts_contract import OWNERSHIP_POLICY, ownership_policy, private_source, source_roots
from concurrent.futures import ThreadPoolExecutor


@contextlib.contextmanager
def try_leases(paths):
    held = []
    acquired = True
    try:
        for path in paths:
            handle = Path(path).open('a')
            held.append(handle)
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                for previous in reversed(held):
                    previous.close()
                held.clear()
                acquired = False
                break
        yield held if acquired else None
    finally:
        for handle in reversed(held):
            handle.close()


def rename_preflight(source, destination):
    source, destination = Path(source), Path(destination)
    for path in (source, destination):
        if not path.is_absolute() or '..' in path.parts:
            raise ValueError('Rename paths must be absolute and normalized')
        if any(parent.is_symlink() for parent in (path, *path.parents)):
            raise ValueError('Rename roots and ancestors must be real directories')
    if not source.is_dir() or os.path.lexists(destination) or not destination.parent.is_dir():
        raise ValueError('Rename requires a real source and absent destination')
    if source.stat().st_dev != destination.parent.stat().st_dev:
        raise ValueError('Rename requires the same volume')
    return {'device': source.stat().st_dev, 'inode': source.stat().st_ino}


def digest(value):
    return hashlib.sha256(json.dumps(value, sort_keys=True, separators=(',', ':')).encode()).hexdigest()


def file_identity(path, cache=None):
    if path.is_symlink():
        return ['link', os.readlink(path)]
    st = path.lstat()
    mode = st.st_mode & 0o777
    if cache is not None:
        key = str(path)
        token = (st.st_dev, st.st_ino, st.st_mtime_ns, st.st_ctime_ns, st.st_size, mode)
        cached = cache.get(key, token)
        if cached is not None:
            return ['file', cached, mode]
    checksum = hashlib.sha256()
    with path.open('rb') as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b''):
            checksum.update(chunk)
    digest_hex = checksum.hexdigest()
    if cache is not None:
        cache.put(key, token, digest_hex)
    return ['file', digest_hex, mode]


class _StatDigestCache:
    """Stat-keyed SHA-256 cache avoiding redundant full-file reads across snapshot captures."""
    def __init__(self, state):
        self.db_path = (Path(state) / 'file-digest-cache.sqlite3') if state is not None else None
        self.entries = {}
        self.dirty = {}

    def __enter__(self):
        if self.db_path is None:
            return self
        import sqlite3
        try:
            self.db_path.parent.mkdir(parents=True, exist_ok=True)
            con = sqlite3.connect(str(self.db_path), timeout=2.0)
            try:
                con.execute('CREATE TABLE IF NOT EXISTS digests '
                            '(path TEXT PRIMARY KEY, dev INT, ino INT, mtime_ns INT, ctime_ns INT, size INT, mode INT, sha256 TEXT)')
                for row in con.execute('SELECT path, dev, ino, mtime_ns, ctime_ns, size, mode, sha256 FROM digests'):
                    self.entries[row[0]] = ((row[1], row[2], row[3], row[4], row[5], row[6]), row[7])
            finally:
                con.close()
        except (OSError, sqlite3.Error):
            self.db_path = None
        return self

    def get(self, key, token):
        hit = self.entries.get(key)
        return hit[1] if hit is not None and hit[0] == token else None

    def put(self, key, token, sha256):
        self.entries[key] = (token, sha256)
        self.dirty[key] = (*token, sha256)

    def __exit__(self, *exc):
        if self.db_path is None or not self.dirty:
            return
        import sqlite3
        try:
            con = sqlite3.connect(str(self.db_path), timeout=2.0)
            try:
                con.execute('PRAGMA journal_mode=WAL')
                con.executemany(
                    'INSERT OR REPLACE INTO digests (path, dev, ino, mtime_ns, ctime_ns, size, mode, sha256) VALUES (?, ?, ?, ?, ?, ?, ?, ?)',
                    ((path, *vals) for path, vals in self.dirty.items()),
                )
                if len(self.entries) > 250_000:
                    con.execute('DELETE FROM digests WHERE rowid NOT IN (SELECT rowid FROM digests ORDER BY rowid DESC LIMIT 150000)')
                con.commit()
            finally:
                con.close()
        except (OSError, sqlite3.Error):
            pass


def copy_source(source, target):
    if source.is_symlink():
        if os.path.lexists(target): target.unlink()
        target.symlink_to(os.readlink(source))
        return
    if sys.platform == 'darwin':
        if target.exists(): target.unlink()
        if ctypes.CDLL(None).clonefile(os.fsencode(source), os.fsencode(target), 0) == 0:
            return
    shutil.copy2(source, target)


ROOT_SOURCE_METADATA = (
    'settings.gradle.kts', 'build.gradle.kts', 'gradle.properties', 'gradlew', 'gradlew.bat',
    'gradle/wrapper/gradle-wrapper.jar', 'gradle/wrapper/gradle-wrapper.properties',
    'gradle/gradle-daemon-jvm.properties', '.reaktor/shared-config', OWNERSHIP_POLICY,
)


def root_source_files(root, excluded):
    files = [name for name in ROOT_SOURCE_METADATA
             if name != OWNERSHIP_POLICY and (root / name).is_file() and (root / name).resolve() == root / name]
    policy = ownership_policy(root)
    if policy is not None:
        files.append(policy.name)
    config = root / 'config'
    if config.is_symlink() or (config.exists() and not config.is_dir()):
        raise ValueError(f'Use a checkout-local config directory: {config}')
    # The build catalog is a source input even when generated build directories are excluded.
    catalog = config / 'build' / 'catalog.json'
    if 'build' in excluded and 'catalog.json' not in excluded and not private_source(catalog):
        if not catalog.parent.is_symlink() and not catalog.is_symlink() and catalog.is_file():
            files.append(str(catalog.relative_to(root)))
    for directory, dirs, names in os.walk(config):
        current = Path(directory)
        dirs[:] = [name for name in dirs if name not in excluded and not private_source(current / name)]
        for name in dirs + names:
            path = current / name
            if name in excluded or private_source(path) or private_source(path.resolve()) or not (path.is_file() or path.is_symlink()):
                continue
            if path.is_symlink() and (os.path.isabs(os.readlink(path)) or not path.resolve().is_relative_to(config)):
                raise ValueError(f'Source symlink escapes the shared config directory: {path.relative_to(root)}')
            files.append(str(path.relative_to(root)))
    return sorted(files)


def stage_private_config(root, destination, files):
    for relative in files:
        if private_source(relative):
            continue
        source = root / relative
        target = destination / relative
        target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        if source.parent.resolve() != source.parent:
            raise ValueError(f'Expected a checkout-local config directory: {relative}')
        if source.is_symlink():
            link = os.readlink(source)
            if os.path.isabs(link) or not source.resolve().is_relative_to(root / 'config'):
                raise ValueError(f'Source symlink escapes the shared config directory: {relative}')
            target.symlink_to(link)
        else:
            read = os.open(source, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
            with os.fdopen(read, 'rb') as incoming:
                attributes = os.fstat(incoming.fileno())
                if not stat.S_ISREG(attributes.st_mode):
                    raise ValueError(f'Expected a regular config file: {relative}')
                write = os.open(target, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                with os.fdopen(write, 'wb') as outgoing:
                    shutil.copyfileobj(incoming, outgoing)
            os.utime(target, ns=(attributes.st_atime_ns, attributes.st_mtime_ns))
    for directory, _, _ in os.walk(destination):
        os.chmod(directory, 0o700)


def source_manifest(helper, cache=None):
    state = getattr(helper, 'STATE', None)
    with (contextlib.nullcontext(cache) if cache is not None else _StatDigestCache(state)) as active_cache:
        files, repositories, projects = {}, {}, {}
        for name in source_roots(helper.ROOT, helper.PROJECTS, getattr(helper, 'CONFIG', {}).get('source_roots')):
            base = helper.ROOT / name
            for relative in helper.source_files(name):
                path = base / relative
                if private_source(path) or private_source(path.resolve()):
                    continue
                if path.is_symlink() and not path.resolve().is_relative_to(helper.ROOT):
                    raise ValueError(f'Source symlink escapes the workspace: {name}/{relative}')
                files[f'{name}/{relative}'] = file_identity(path, active_cache)
            owned = helper.source_repositories(name)
            projects[name] = str(owned[0]) if owned else None
            for repository in owned:
                if str(repository) not in repositories:
                    repositories[str(repository)] = subprocess.check_output(
                        ['git', '-C', str(helper.ROOT / repository), 'rev-parse', 'HEAD'], text=True).strip()
        if '.' in repositories:
            for relative in root_source_files(helper.ROOT, helper.EXCLUDED):
                files[relative] = file_identity(helper.ROOT / relative, active_cache)
        return {'files': files, 'repositories': repositories, 'projects': projects}


def repository_order(repositories):
    return sorted(repositories, key=lambda repository: len(Path(repository).parts))


@contextlib.contextmanager
def lease(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        yield lock


def emit_admission(project, tasks, phase, reason=None):
    run = os.environ.get('DEPENDEASY_OPERATION_RUN_ID')
    if run:
        print('@reaktor-build ' + json.dumps({
            'schema': 1, 'runId': run, 'phase': phase,
            'project': project, 'tasks': tasks, 'reason': reason,
        }), flush=True)


def ticket_details(ticket):
    try:
        with ticket.open() as source:
            text = source.read(32769)
        if len(text) > 32768:
            return {}
        value = json.loads(text)
        return value if isinstance(value, dict) else {}
    except (OSError, ValueError):
        return {}


PUBLICATION_TICKET = '!'
BACKGROUND_TICKET = '~'


@contextlib.contextmanager
def place_in_line(state, details=None, *, publication=False, background=False):
    """A ticket for the local Gradle lease, held by its locked file while this process waits."""
    line = state / 'local-gradle.line'
    line.mkdir(parents=True, exist_ok=True)
    name = f'{time.time_ns():020d}-{os.getpid()}-{uuid.uuid4().hex[:8]}'
    if publication:
        name = PUBLICATION_TICKET + name
    elif background:
        name = BACKGROUND_TICKET + name
    pending = line / ('.' + name)
    with pending.open('w') as handle:
        fcntl.flock(handle, fcntl.LOCK_EX)
        if details is not None or background:
            admission = 'background' if name.startswith(BACKGROUND_TICKET) else 'foreground'
            json.dump(dict(details or {}, admission=admission), handle)
            handle.flush()
        ticket = pending.rename(line / name)
        try:
            yield ticket
        finally:
            ticket.unlink(missing_ok=True)


def stand_aside(ticket, aside):
    if ticket.exists():
        details = ticket_details(ticket)
        if details:
            details['aside'] = aside
            ticket.write_text(json.dumps(details))
        else:
            ticket.write_text('aside' if aside else '')


def first_in_line(ticket):
    """No ticket ahead of this one is held by an eligible waiter; tickets of exited waiters are removed."""
    for other in sorted(entry for entry in ticket.parent.iterdir() if not entry.name.startswith('.')):
        if other.name >= ticket.name:
            return True
        try:
            with other.open('r') as handle:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
                other.unlink(missing_ok=True)
        except FileNotFoundError:
            continue
        except BlockingIOError:
            try:
                if other.read_text() == 'aside' or ticket_details(other).get('aside') is True:
                    continue
            except FileNotFoundError:
                continue
            return False
    return True


def try_lock(handle, mode=fcntl.LOCK_EX):
    try:
        fcntl.flock(handle, mode | fcntl.LOCK_NB)
        return True
    except BlockingIOError:
        return False


def gradle_project_directory(directory, arguments):
    selected = directory
    for index, arg in enumerate(arguments):
        option, separator, value = arg.partition('=')
        if option in {'-p', '--project-dir'}:
            if separator:
                selected = directory / value
            elif index + 1 < len(arguments):
                selected = directory / arguments[index + 1]
    return selected.resolve()


def gradle_details(project, executable, arguments, directory, tasks=None):
    program = Path(executable).name
    gradle = program in {'gradlew', 'gradle'}
    display_flags = {'--version', '-v', '--status', '--help', '-h', '--stop', '--dry-run', '-m'}
    if tasks is None and gradle:
        values = {'-p', '--project-dir', '--tests', '-x', '--exclude-task', '--console',
                  '--max-workers', '-I', '--init-script', '-g', '--gradle-user-home',
                  '--include-build', '-c', '--settings-file', '-b', '--build-file',
                  '-P', '--project-prop', '-D', '--system-prop', '--priority',
                  '--warning-mode', '--project-cache-dir', '--configuration-cache-problems',
                  '--args', '--dependency', '--configuration', '--update-locks', '--write-verification-metadata'}
        switches = display_flags | {'--no-daemon', '--daemon', '--no-watch-fs', '--watch-fs', '--continue',
                                    '--stacktrace', '-s', '-S', '--info', '-i', '--quiet', '-q', '--debug', '-d',
                                    '--offline', '--rerun', '--rerun-tasks', '--refresh-dependencies', '--scan',
                                    '--no-scan', '--configuration-cache', '--no-configuration-cache',
                                    '--no-build-cache', '--build-cache', '--no-parallel', '--parallel'}
        args = iter(arguments)
        tasks = []
        for arg in args:
            if arg in values or (arg.startswith('-') and arg not in switches and '=' not in arg
                                 and not arg.startswith(('-P', '-D'))):
                next(args, None)
            elif not arg.startswith('-'):
                tasks.append(arg)
    names = [task for task in (tasks or []) if re.fullmatch(r':?[A-Za-z0-9_-]+(?::[A-Za-z0-9_-]+)*', task)
             and len(task) <= 256][:64]
    flags = list(dict.fromkeys(arg for arg in arguments if gradle and arg in display_flags))
    run = os.environ.get('DEPENDEASY_OPERATION_RUN_ID', '')
    run = run if re.fullmatch(r'[A-Za-z0-9_-]{1,128}', run) else None
    return {'project': project, 'tasks': names, 'runId': run,
            'who': 'kernel' if run else 'shell', 'folder': str(Path(directory).resolve()),
            'command': ' '.join([program if gradle else 'gradle-lease', *names, *flags])}


def holder_path(lock):
    return Path(str(lock) + '.holder.json')


@contextlib.contextmanager
def record_gradle_hold(lock, ticket, details=None):
    if details is None and ticket is not None:
        details = ticket_details(ticket)
    if ticket is not None:
        ticket.unlink(missing_ok=True)
    path = holder_path(lock.name)
    pending = path.with_name(f'.{path.name}-{os.getpid()}-{uuid.uuid4().hex[:8]}')
    published = False
    admission = 'background' if ticket is not None and ticket.name.startswith(BACKGROUND_TICKET) else 'foreground'
    try:
        with os.fdopen(os.open(pending, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), 'w') as output:
            json.dump({**(details or {}), 'admission': admission, 'pid': os.getpid(), 'since': time.time_ns() // 1_000_000}, output)
        pending.replace(path)
        published = True
    except OSError:
        with contextlib.suppress(OSError):
            pending.unlink(missing_ok=True)
    mutex = threading.Lock()
    released = False

    def release():
        nonlocal released
        with mutex:
            if released:
                return False
            released = True
            if published:
                with contextlib.suppress(OSError):
                    path.unlink(missing_ok=True)
            fcntl.flock(lock, fcntl.LOCK_UN)
            return True

    try:
        yield release
    finally:
        release()


@contextlib.contextmanager
def local_lease(state, wait=0.5, ticket=None, details=None):
    """Take the local Gradle lease in arrival order within each admission class."""
    waiting = contextlib.nullcontext(ticket) if ticket is not None else place_in_line(state, details)
    with waiting as ticket, (state / 'local-gradle.lock').open('a') as lock:
        background = ticket.name.startswith(BACKGROUND_TICKET)
        while True:
            if first_in_line(ticket) and try_lock(lock):
                if not background or first_in_line(ticket):
                    break
                fcntl.flock(lock, fcntl.LOCK_UN)
            time.sleep(wait)
        with record_gradle_hold(lock, ticket, details) as release:
            yield release


def overlaps_checkout(details, checkout):
    folder = details.get('folder')
    if not isinstance(folder, str) or not Path(folder).is_absolute():
        return True
    try:
        path = Path(folder).resolve(strict=True)
        return not path.is_dir() or path.is_relative_to(checkout) or checkout.is_relative_to(path)
    except (OSError, RuntimeError, ValueError):
        return True


def contender_overlaps(ticket, checkout):
    try:
        with ticket.open() as handle:
            if try_lock(handle):
                return False
            details = ticket_details(ticket)
            return details.get('aside') is not True and overlaps_checkout(details, checkout)
    except FileNotFoundError:
        return False


def holder_is_live(holder):
    from build_control import process_identity

    since = holder.get('since')
    if type(since) is not int or since <= 0:
        return False
    try:
        owner = process_identity(holder.get('pid'))
        if owner is None:
            return False
        started = time.mktime(time.strptime(owner['started'], '%a %b %d %H:%M:%S %Y'))
        return started <= since / 1000
    except (OSError, ValueError, subprocess.SubprocessError):
        return False


@contextlib.contextmanager
def publication_lease(state, checkout, run_id=None, on_wait=None, *, exclusive=False, wait=0.5):
    checkout = checkout.resolve()
    details = {'folder': str(checkout), 'runId': run_id, 'who': 'publication'}
    scoped = state / 'publication-locks' / (digest(str(checkout)) + '.lock')
    scoped.parent.mkdir(parents=True, exist_ok=True)
    cross_checkout = scoped.with_name('cross-checkout.lock')
    primary = state / 'local-gradle.lock'
    last_wait = None

    def pause(lease_name, holder):
        nonlocal last_wait
        waiting = (lease_name, holder)
        if on_wait is not None and waiting != last_wait:
            on_wait(lease_name, holder)
        last_wait = waiting
        time.sleep(wait)

    with place_in_line(state, details, publication=True) as reservation, contextlib.ExitStack() as locks:
        contenders = [entry for entry in reservation.parent.iterdir()
                      if not entry.name.startswith(('.', PUBLICATION_TICKET))]
        admission = locks.enter_context(cross_checkout.open('a'))
        mode = fcntl.LOCK_EX if exclusive else fcntl.LOCK_SH
        while not try_lock(admission, mode):
            pause('cross-checkout publication lease', ticket_details(holder_path(cross_checkout)))
        if exclusive:
            locks.enter_context(record_gradle_hold(admission, None, details))
        output_lock = locks.enter_context(scoped.open('a'))
        while not try_lock(output_lock):
            pause('checkout publication lease', ticket_details(holder_path(scoped)))
        locks.enter_context(record_gradle_hold(output_lock, None, details))
        local_lock = locks.enter_context(primary.open('a'))
        while not try_lock(local_lock):
            holder = ticket_details(holder_path(primary))
            if (not exclusive and not overlaps_checkout(holder, checkout) and holder_is_live(holder)
                    and not any(contender_overlaps(ticket, checkout) for ticket in contenders)
                    and holder == ticket_details(holder_path(primary))):
                yield
                return
            pause('local Gradle lease', holder)
        locks.enter_context(record_gradle_hold(local_lock, None, dict(details, folder=None) if exclusive else details))
        yield


def disk_admission(helper, host, minimum_bytes=0):
    minimum = int(helper.CONFIG.get('minimum_free_disk_mib', 1024)) * 1024 * 1024
    if minimum <= 0:
        raise ValueError('minimum_free_disk_mib must be positive')
    minimum = max(minimum, minimum_bytes)
    local_free = shutil.disk_usage(helper.STATE).free
    observed = {'minimumFreeBytes': minimum, 'localFreeBytes': local_free}
    if local_free < minimum:
        raise ValueError(f'Insufficient local disk headroom: {local_free // 1048576} MiB free; '
                         f'{minimum // 1048576} MiB required for execution and evidence')
    if host == 'worker':
        result = helper.remote_python('''import shutil,sys
print(shutil.disk_usage(sys.argv[1]).free)
''', helper.REMOTE, capture_output=True, text=True)
        worker_free = int(result.stdout.strip())
        observed['workerFreeBytes'] = worker_free
        if worker_free < minimum:
            raise ValueError(f'Insufficient worker disk headroom: {worker_free // 1048576} MiB free; '
                             f'{minimum // 1048576} MiB required')
    return observed


def prune_snapshots(state, keep=()):
    snapshots = state / 'snapshots'
    if not snapshots.is_dir():
        return
    pending = set(keep)
    runs = state / 'runs'
    if runs.is_dir():
        for run in runs.iterdir():
            try:
                receipt = json.loads((run / 'receipt.json').read_text())
            except (OSError, ValueError):
                continue
            if not receipt.get('finished') and receipt.get('status') not in {'cancelled', 'failed', 'succeeded'}:
                pending.add(receipt.get('snapshot'))
    candidates = sorted((p for p in snapshots.iterdir() if re.fullmatch('[0-9a-f]{64}', p.name)
                         and p.name not in pending and not p.is_symlink() and (p / 'manifest.json').is_file()),
                        key=lambda p: p.stat().st_mtime)
    pins = state / 'snapshot-pins'
    for old in candidates[:-1]:
        pin = pins / (old.name + '.lock')
        if pin.exists():
            with pin.open('a') as lock:
                if not try_lock(lock):
                    continue
        shutil.rmtree(old, ignore_errors=True)


def freeze(helper):
    with lease(helper.STATE / 'capture.lock'), _StatDigestCache(helper.STATE) as digest_cache:
        remote_retention.require_admission(helper.STATE)
        for _ in range(3):
            manifest = source_manifest(helper, cache=digest_cache)
            identity = digest(manifest)
            print(f'Capturing {len(manifest["files"])} source files: {identity[:12]}', flush=True)
            destination = helper.STATE / 'snapshots' / identity
            if destination.exists():
                verify_sources(destination / 'workspace', manifest, cache=digest_cache)
                prune_snapshots(helper.STATE, keep={identity})
                return identity
            destination.parent.mkdir(parents=True, exist_ok=True)
            pending = Path(tempfile.mkdtemp(prefix='capture-', dir=destination.parent))
            try:
                workspace = pending / 'workspace'
                for repository in repository_order(manifest['repositories']):
                    target = workspace / repository
                    target.parent.mkdir(parents=True, exist_ok=True)
                    subprocess.run(['git', 'clone', '--quiet', '--local', '--no-checkout',
                                    str(helper.ROOT / repository), str(target)], check=True)
                    if repository == '.':
                        subprocess.run(['git', '-C', str(target), 'sparse-checkout', 'set', '--cone', '--',
                                        *[name for name, owner in manifest['projects'].items() if owner == '.']],
                                       check=True, stdout=subprocess.DEVNULL)
                    subprocess.run(['git', '-C', str(target), 'reset', '--quiet', '--mixed', '--no-refresh',
                                    manifest['repositories'][repository]], check=True)
                for relative in manifest['files']:
                    source, target = helper.ROOT / relative, workspace / relative
                    target.parent.mkdir(parents=True, exist_ok=True)
                    if source.is_symlink():
                        link = os.readlink(source)
                        if os.path.isabs(link):
                            raise ValueError(f'Use a relative source symlink: {relative}')
                        target.symlink_to(link)
                    else:
                        copy_source(source, target)
                verify_sources(workspace, manifest, cache=digest_cache)
                if source_manifest(helper, cache=digest_cache) != manifest:
                    continue
                (pending / 'manifest.json').write_text(json.dumps(manifest, sort_keys=True) + '\n')
                pending.rename(destination)
                prune_snapshots(helper.STATE, keep={identity})
                return identity
            except (OSError, ValueError):
                if source_manifest(helper, cache=digest_cache) == manifest:
                    raise
            finally:
                if pending.exists():
                    shutil.rmtree(pending)
        raise ValueError('Sources changed during three snapshot attempts; no build started')


def verify_sources(workspace, manifest, cache=None):
    for relative, expected in manifest['files'].items():
        path = workspace / relative
        if private_source(relative) or private_source(path.resolve()):
            raise ValueError('This frozen source manifest includes a local-only path; capture it again')
        if not os.path.lexists(path) or file_identity(path, cache) != expected:
            raise ValueError(f'Snapshot source mismatch: {relative}')


def _stat_token(path):
    try:
        st = os.lstat(path)
    except OSError:
        return None
    kind = 'l' if os.path.islink(path) else ('f' if os.path.isfile(path) else 'o')
    return [kind, st.st_size, st.st_mtime_ns]


def materialize(helper, identity, host):
    snapshot = helper.STATE / 'snapshots' / identity
    manifest = json.loads((snapshot / 'manifest.json').read_text())
    if digest(manifest) != identity:
        raise ValueError('Snapshot manifest identity mismatch')
    with _StatDigestCache(helper.STATE) as digest_cache:
        verify_sources(snapshot / 'workspace', manifest, cache=digest_cache)
    slot = remote_retention.configured_slot_roots(helper.STATE, getattr(helper, 'CONFIG', {}))[0] / host
    slot.mkdir(parents=True, exist_ok=True)
    slot.chmod(0o700)
    previous = slot / 'source-manifest.json'
    prior = json.loads(previous.read_text()) if previous.exists() else {}
    old = prior.get('files', {})
    old_stats = prior.get('file_stats', {})
    old_repos = prior.get('repositories', {})
    for relative in old.keys() - manifest['files'].keys():
        path = slot / relative
        if private_source(relative) or private_source(path.resolve()):
            continue
        if path.is_file() or path.is_symlink():
            path.unlink()
    for repository in old_repos.keys() - manifest['repositories'].keys():
        store = slot / repository / '.git'
        if store.is_dir() and not store.is_symlink():
            shutil.rmtree(store)
        elif os.path.lexists(store):
            store.unlink()
    for repository in repository_order(manifest['repositories']):
        target = slot / repository / '.git'
        target.parent.mkdir(parents=True, exist_ok=True)
        if target.is_symlink() or (target.exists() and not target.is_dir()):
            target.unlink()
        same_head = (
            target.is_dir()
            and (target / 'HEAD').is_file()
            and old_repos.get(repository) == manifest['repositories'][repository]
        )
        if same_head:
            continue
        if not target.exists() and sys.platform == 'darwin':
            helper.run(['/bin/cp', '-cRp', str(snapshot / 'workspace' / repository / '.git'), str(target)])
        else:
            helper.run(['rsync', '-a', '--delete', str(snapshot / 'workspace' / repository / '.git') + '/', str(target) + '/'])
    new_stats = {}
    changed_files = {}
    for relative, expected in manifest['files'].items():
        source, target = snapshot / 'workspace' / relative, slot / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        token = _stat_token(target)
        if token is not None and old.get(relative) == expected and old_stats.get(relative) == token:
            new_stats[relative] = token
            continue
        if os.path.lexists(target) and file_identity(target) == expected:
            new_stats[relative] = _stat_token(target)
            continue
        if target.is_symlink():
            target.unlink()
        if source.is_symlink():
            if target.exists(): target.unlink()
            target.symlink_to(os.readlink(source))
        else:
            copy_source(source, target)
        changed_files[relative] = expected
        new_stats[relative] = _stat_token(target)
    if changed_files:
        verify_sources(slot, {'files': changed_files})
    recorded = dict(manifest, file_stats=new_stats)
    previous.write_text(json.dumps(recorded, sort_keys=True) + '\n')
    return slot


def checksums(directory):
    return {str(path.relative_to(directory)): file_identity(path) for path in sorted(directory.rglob('*'))
            if path.is_file() or path.is_symlink()}


def verify_worker(helper, identity):
    manifest = helper.STATE / 'snapshots' / identity / 'manifest.json'
    remote = helper.REMOTE + '/.remote-dev/frozen-source.json'
    helper.run(['scp', '-q', str(manifest), helper.HOST + ':' + remote])
    helper.remote_python('''import hashlib,json,os,sys,subprocess
from pathlib import Path
root=Path(sys.argv[1]); manifest=json.loads(Path(sys.argv[2]).read_text())
for relative,expected in manifest['files'].items():
 p=root/relative
 if not os.path.lexists(p):raise ValueError('Missing frozen source: '+relative)
 if p.is_symlink():actual=['link',os.readlink(p)]
 else:
  checksum=hashlib.sha256()
  with p.open('rb') as source:
   for chunk in iter(lambda:source.read(1048576),b''):checksum.update(chunk)
  actual=['file',checksum.hexdigest(),p.stat().st_mode&0o777]
 if actual!=expected:raise ValueError('Worker source mismatch: '+relative)
for repository,head in manifest['repositories'].items():
 found=subprocess.run(['git','--git-dir='+str(root/repository/'.git'),'rev-parse','--verify','HEAD'],capture_output=True,text=True)
 if found.returncode:raise ValueError('Worker repository has no readable Git store at '+str(Path(repository)/'.git')+': '+found.stderr.strip())
 if found.stdout.strip()!=head:raise ValueError('Worker repository mismatch: '+repository)
''', helper.REMOTE, remote)


def collect_local(helper, slot, destination, successful, family, projects=None):
    output_roots = {'reports', 'test-results', 'hangar-flows', 'hangar-shards', 'dependeasy'}
    if successful and family not in {'metadata', 'verification'}:
        output_roots.update({'outputs', 'libs', 'classes', 'resources', 'processedResources', 'compose', 'distributions', 'bin', 'xcode-frameworks', 'XCFrameworks'})
    for name in source_roots(slot, helper.PROJECTS if projects is None else projects, getattr(helper, 'CONFIG', {}).get('source_roots')):
        base = slot / name
        for directory, dirs, files in os.walk(base):
            dirs[:] = [entry for entry in dirs if entry not in helper.EXCLUDED - {'build', 'reports'}]
            path = Path(directory)
            parts = path.relative_to(base).parts
            evidence = any(part == 'build' and 'src' not in parts[:index] and index + 1 < len(parts) and parts[index + 1] in output_roots for index, part in enumerate(parts))
            if evidence:
                for dirname in list(dirs):
                    source = path / dirname
                    if source.is_symlink():
                        target = destination / name / source.relative_to(base)
                        target.parent.mkdir(parents=True, exist_ok=True)
                        copy_source(source, target)
                        dirs.remove(dirname)
                for filename in files:
                    source = path / filename
                    target = destination / name / source.relative_to(base)
                    target.parent.mkdir(parents=True, exist_ok=True)
                    copy_source(source, target)


def isolated_build(helper, identity, host, project, args, run_id=None):
    remote_retention.require_admission(helper.STATE)
    if host not in {'local', 'worker'}: raise ValueError('Unknown host')
    if not all(character in '0123456789abcdef' for character in identity) or len(identity) != 64:
        raise ValueError('Invalid snapshot identity')
    run_id = run_id or datetime.datetime.now().strftime('%Y%m%d-%H%M%S') + '-' + uuid.uuid4().hex[:8]
    if not re.fullmatch(r'[A-Za-z0-9-]+', run_id): raise ValueError('Invalid run identity')
    evidence = helper.STATE / 'runs' / run_id
    evidence.mkdir(parents=True)
    evidence.chmod(0o700)
    receipt = {'schemaVersion': 1, 'run_id': run_id, 'snapshot': identity, 'host': host,
               'project': project, 'arguments': args, 'argumentsDigest': digest(args), 'status': 'queued'}
    started = time.monotonic()
    def save():
        (evidence / 'receipt.json').write_text(json.dumps(receipt, indent=2) + '\n')
    save()
    try:
        with lease(helper.STATE / ('local-gradle.lock' if host == 'local' else 'worker-gradle.lock')):
            remote_retention.require_admission(helper.STATE)
            receipt['queueSeconds'] = time.monotonic() - started
            receipt['diskAdmission'] = disk_admission(helper, host)
            receipt['status'] = 'materializing'
            save()
            original_root, original_remote = helper.ROOT, helper.REMOTE
            try:
                started = time.monotonic()
                slot = materialize(helper, identity, host)
                receipt['materializeSeconds'] = time.monotonic() - started
                java_command = [str(Path(helper.CONFIG['java_home']) / 'bin/java'), '-version']
                java = (helper.ssh(shlex.join(java_command), capture_output=True, text=True) if host == 'worker'
                        else subprocess.run(java_command, capture_output=True, text=True, check=True))
                receipt['java'] = (java.stderr + java.stdout).strip()
                receipt['gradleWrapper'] = file_identity(slot / project / 'gradle/wrapper/gradle-wrapper.properties')
                receipt['adapterDigest'] = digest({filename: file_identity(Path(__file__).parent / filename)
                                                  for filename in ('remote-dev', 'remote_build.py', 'build_control.py', 'hosts_contract.py', 'physical-devices.gradle', 'build-cache.gradle')})
                receipt['cachePolicy'] = os.environ.get('REMOTE_DEV_CACHE', 'off')
                helper.ROOT = slot
                if host == 'worker':
                    helper.REMOTE = original_remote + '/.remote-dev/slots/worker'
                    helper.remote_python('''import sys
from pathlib import Path
source=Path(sys.argv[1]); target=Path(sys.argv[2]); target.mkdir(parents=True,exist_ok=True)
script=(source/'run-gradle').read_text().replace('job="$worker_state/jobs/', 'job="${REMOTE_DEV_JOB_ROOT:-$worker_state}/jobs/')
(target/'run-gradle').write_text(script)
(target/'physical-devices.gradle').write_bytes((source/'physical-devices.gradle').read_bytes())
''', original_remote + '/.remote-dev', helper.REMOTE + '/.remote-dev')
                receipt['status'] = 'running'
                receipt['executionStarted'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
                save()
                started = time.monotonic()
                log = evidence / 'gradle.log'
                try:
                    if host == 'local':
                        code = helper.local_gradle(project, Path('.'), args, log)
                        receipt['transportReceipt'] = str(helper.STATE / 'logs' / (helper.LAST_RUN_ID + '.json'))
                        if json.loads(Path(receipt['transportReceipt']).read_text()).get('cancelled'):
                            raise KeyboardInterrupt('Owned local execution cancellation confirmed')
                        artifact_root = evidence / 'artifacts'
                        hosts = helper.read_hosts_contract(slot / project)
                        family = helper.artifact_family(args, hosts.get('taskFamilies', {}), hosts.get('taskOptions', {}))
                        receipt['artifactFamily'] = family
                        collect_local(helper, slot, artifact_root, code == 0, family)
                    else:
                        # Existing worker supervision and scoped transfer publish into this idle staging slot.
                        with log.open('w') as output, contextlib.redirect_stdout(output):
                            code = helper.build(project, Path('.'), args, frozen=True,
                                                verify=lambda: verify_worker(helper, identity))
                        receipt['transportReceipt'] = str(helper.STATE / 'logs' / (helper.LAST_RUN_ID + '.json'))
                        if json.loads(Path(receipt['transportReceipt']).read_text()).get('cancelled'):
                            receipt['workerMayContinue'] = False
                            raise KeyboardInterrupt('Owned worker execution cancellation confirmed')
                        verify_worker(helper, identity)
                        receipt['workerInputsUnchanged'] = True
                        artifact_root = helper.STATE / 'artifacts' / helper.LAST_RUN_ID
                        receipt['transportReceipt'] = str(helper.STATE / 'logs' / (helper.LAST_RUN_ID + '.json'))
                    receipt['executionAndCollectionSeconds'] = time.monotonic() - started
                    if host == 'worker':
                        transport = json.loads(Path(receipt['transportReceipt']).read_text())
                        receipt['phases'] = {key: transport[key] for key in ('sync_seconds', 'execution_seconds', 'collection_seconds') if key in transport}
                    receipt['exit_code'] = code
                    receipt['status'] = 'succeeded' if code == 0 else 'failed'
                    receipt['artifactDirectory'] = str(artifact_root)
                    receipt['artifacts'] = checksums(artifact_root)
                    content = log.read_text(errors='replace')
                    receipt['taskOutcomes'] = {key: len(re.findall(r'^> Task .* ' + key + r'$', content, re.MULTILINE))
                                               for key in ('FROM-CACHE', 'UP-TO-DATE', 'FAILED', 'SKIPPED', 'NO-SOURCE')}
                    receipt['taskOutcomesScope'] = 'Console matches; nested builds may report a task more than once'
                    changes = re.findall(r"Class path of task '([^']+)' has changed from (\w+) to (\w+)", content)
                    receipt['implementationInvalidations'] = len({task for task, _, _ in changes}) if '--info' in args or '--debug' in args else None
                    if changes:
                        (evidence / 'implementation-changes.json').write_text(json.dumps(changes, indent=2) + '\n')
                    for filename in ('model.json', 'remote/hosts.json'):
                        report = slot / project / 'build/dependeasy' / filename
                        if report.exists(): receipt[filename] = file_identity(report)
                    try:
                        verify_sources(slot, json.loads((helper.STATE / 'snapshots' / identity / 'manifest.json').read_text()))
                        receipt['inputsUnchanged'] = True
                    except ValueError as error:
                        receipt['inputsUnchanged'] = False
                        receipt['inputError'] = str(error)
                        receipt['status'] = 'failed'
                        receipt['exit_code'] = code or 74
                finally:
                    helper.ROOT, helper.REMOTE = original_root, original_remote
            except Exception as error:
                receipt.update(status='incomplete', error=str(error), exit_code=74)
            finally:
                helper.ROOT, helper.REMOTE = original_root, original_remote
                receipt['finished'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
                save()
    except BaseException as error:
        receipt.update(status='cancelled' if isinstance(error, KeyboardInterrupt) else 'incomplete',
                       error=str(error) or type(error).__name__, exit_code=130 if isinstance(error, KeyboardInterrupt) else 74)
        if host == 'worker' and helper.LAST_RUN_ID:
            receipt['transportReceipt'] = str(helper.STATE / 'logs' / (helper.LAST_RUN_ID + '.json'))
            receipt.setdefault('workerMayContinue', True)
        save()
        raise
    print(f'{host} {project}: {receipt["status"]}; {evidence / "receipt.json"}', flush=True)
    return receipt
