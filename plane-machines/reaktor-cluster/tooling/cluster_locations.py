"""Locate shared cluster assets separately from a workspace's durable state."""
import argparse
import subprocess
from pathlib import Path


def workspace_root(source=__file__):
    assets = Path(source).resolve().parent
    if assets.name == 'tooling' and assets.parent.name == 'reaktor-cluster':
        return assets.parents[3 if assets.parents[1].name == 'plane-machines' else 2]
    return assets.parent


def control_workspace(workspace):
    workspace = Path(workspace).resolve()
    if not (workspace / '.git').is_file():
        return workspace
    git = subprocess.run(['git', '-C', str(workspace), 'rev-parse', '--path-format=absolute',
                          '--git-common-dir'], capture_output=True, text=True, timeout=10)
    common = Path(git.stdout.strip())
    if git.returncode == 0 and common.is_absolute() and common.name == '.git':
        return common.parent.resolve()
    return workspace


def state_root(workspace=None, *, control_fallback=True):
    workspace = Path(workspace if workspace is not None else workspace_root()).resolve()
    control = control_workspace(workspace) if control_fallback else workspace
    candidates = list(dict.fromkeys([workspace / '.remote-dev', workspace.parent / 'other/.remote-dev',
                                    control / '.remote-dev', control.parent / 'other/.remote-dev']))
    for path in candidates:
        if (path / 'config.json').is_file():
            return path
    return next((path for path in candidates if path.is_dir()), candidates[0])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('command', choices=['state-root', 'configured'])
    parser.add_argument('--workspace', type=Path, default=workspace_root())
    args = parser.parse_args()
    state = state_root(args.workspace)
    if args.command == 'configured':
        return 0 if (state / 'config.json').is_file() else 1
    print(state)
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
