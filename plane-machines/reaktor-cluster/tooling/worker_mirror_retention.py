import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import time


MIRROR_NAME = re.compile(r'[a-f0-9]{64}')
MINIMUM_IDLE_SECONDS = 2 * 60 * 60


def mirror_pool(worker_root):
    worker_root = Path(worker_root)
    pool = worker_root / '.remote-dev' / 'agent-worktrees'
    if not worker_root.is_absolute() or pool.resolve() != pool:
        raise ValueError('Worker mirror pool must use a canonical path')
    return pool


def held_mirrors(pool):
    pattern = re.compile(re.escape(str(pool)) + r'/([a-f0-9]{64})(?=/|\s|["\x27]|$)')
    opened = subprocess.run(['/usr/sbin/lsof', '-nP', '-Fn'], capture_output=True, text=True, timeout=30)
    if opened.returncode != 0 or not opened.stdout or opened.stderr:
        raise OSError('Cannot check open files and working directories on the worker')
    running = subprocess.run(['/bin/ps', '-axww', '-o', 'command='], capture_output=True,
                             text=True, check=True, timeout=10)
    return set(pattern.findall(opened.stdout)) | set(pattern.findall(running.stdout))


def job_locked(path):
    locks = [path / '.remote-dev' / 'gradle.lock']
    slots = path / 'slots'
    if not slots.is_symlink() and slots.is_dir():
        locks.extend(slot / '.remote-dev' / 'gradle.lock' for slot in slots.iterdir()
                     if slot.name.startswith('job-') and not slot.is_symlink())
    return any(os.path.lexists(lock) for lock in locks)


def measure_mirror(path, device, held):
    record = {'name': path.name, 'path': str(path)}
    try:
        info = path.lstat()
        if not stat.S_ISDIR(info.st_mode) or info.st_dev != device or info.st_uid != os.getuid():
            return {**record, 'reason': 'not an owned directory on the mirror volume'}
        if path.name in held:
            return {**record, 'reason': 'running process'}
        if job_locked(path):
            return {**record, 'reason': 'worker job lock'}

        cutoff = time.time() - MINIMUM_IDLE_SECONDS
        newest = max(info.st_mtime, info.st_ctime)
        allocated = info.st_blocks * 512
        pending = [path]
        hardlinks = set()
        while pending:
            if newest > cutoff:
                return {**record, 'reason': 'written within two hours', 'last_write_epoch': newest}
            with os.scandir(pending.pop()) as entries:
                for entry in entries:
                    child = entry.stat(follow_symlinks=False)
                    if child.st_dev != device:
                        return {**record, 'reason': 'contains another filesystem'}
                    newest = max(newest, child.st_mtime, child.st_ctime)
                    if stat.S_ISDIR(child.st_mode):
                        pending.append(entry.path)
                    elif child.st_nlink > 1:
                        if child.st_ino in hardlinks:
                            continue
                        hardlinks.add(child.st_ino)
                    allocated += child.st_blocks * 512
        if newest > cutoff:
            return {**record, 'reason': 'written within two hours', 'last_write_epoch': newest}
        return {**record, 'allocated_bytes': allocated, 'last_write_epoch': newest,
                'directory_identity': [info.st_dev, info.st_ino, info.st_ctime_ns]}
    except OSError as error:
        return {**record, 'reason': 'mirror inspection failed', 'error': error.strerror or type(error).__name__}


def inspect_mirrors(worker_root, live, retired):
    pool = mirror_pool(worker_root)
    report = {'eligible': [], 'kept': [], 'removed': []}
    try:
        paths = sorted(path for path in pool.iterdir() if MIRROR_NAME.fullmatch(path.name))
    except FileNotFoundError:
        return report
    if any(path.name in retired and path.name not in live for path in paths):
        held = held_mirrors(pool)
    else:
        held = set()
    device = Path(worker_root).stat().st_dev
    for path in paths:
        record = {'name': path.name, 'path': str(path)}
        if path.name in live:
            report['kept'].append({**record, 'reason': 'live registration'})
        elif path.name not in retired:
            report['kept'].append({**record, 'reason': 'no retired registration'})
        else:
            record = measure_mirror(path, device, held)
            record['retired_registration'] = path.name + '.json'
            report['kept' if 'reason' in record else 'eligible'].append(record)
    return report


def remove_mirror(worker_root, expected):
    pool = mirror_pool(worker_root)
    name = expected['name']
    if not MIRROR_NAME.fullmatch(name):
        raise ValueError('Invalid worker mirror name')
    path = pool / name
    record = measure_mirror(path, Path(worker_root).stat().st_dev, held_mirrors(pool))
    record['retired_registration'] = name + '.json'
    if 'reason' in record:
        return record
    if any(record[field] != expected[field] for field in ('directory_identity', 'last_write_epoch', 'allocated_bytes')):
        return {**record, 'reason': 'changed since inspection'}
    if name in held_mirrors(pool):
        return {**record, 'reason': 'running process'}
    if job_locked(path):
        return {**record, 'reason': 'worker job lock'}
    if not shutil.rmtree.avoids_symlink_attacks:
        raise OSError('Worker cannot safely remove a tree containing symbolic links')
    try:
        shutil.rmtree(path)
    except OSError as error:
        return {**record, 'reason': 'mirror removal failed', 'error': error.strerror or type(error).__name__}
    return record


if __name__ == '__main__':
    action, worker_root, arguments = sys.argv[1:]
    function = {'inspect': inspect_mirrors, 'remove': remove_mirror}[action]
    print(json.dumps(function(worker_root, **json.loads(arguments))))
