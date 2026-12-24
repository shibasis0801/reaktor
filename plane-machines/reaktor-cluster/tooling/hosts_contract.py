import json
from pathlib import Path
import re


OWNERSHIP_POLICY = '.dependeasy-ownership.json'


def ownership_policy(workspace):
    policy = Path(workspace) / OWNERSHIP_POLICY
    if policy.is_symlink() or not policy.is_file():
        return None
    if policy.stat().st_size > 1_048_576:
        raise ValueError('Repository ownership policy is too large')
    return policy


def external_projects(workspace, build, include_packages=False):
    workspace = Path(workspace).resolve()
    policy = ownership_policy(workspace)
    registration = json.loads(policy.read_text()) if policy is not None else {}
    private = registration.get('privateBuilds', [])
    if build not in private:
        return {}
    protected = set(registration.get('projectRoots', []))
    protected.update(private)
    tokens = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\\r\n])*"|//[^\r\n]*|/\*|\*/')

    def declarations(owner):
        settings = workspace / owner / 'settings.gradle.kts'
        if not settings.is_file() or settings.resolve() != settings:
            return {}
        code = settings.read_text()
        masked = list(code)
        depth = 0
        start = 0
        def erase(first, last):
            masked[first:last] = [char if char == '\n' else ' ' for char in code[first:last]]
        for match in tokens.finditer(code):
            token = match.group()
            if token == '/*':
                if not depth:
                    start = match.start()
                depth += 1
            elif token == '*/' and depth:
                depth -= 1
                if not depth:
                    erase(start, match.end())
            elif not depth and token.startswith(('//', '"""')):
                erase(match.start(), match.end())
        if depth:
            erase(start, len(code))
        entries = [(project, location, True) for project, location in re.findall(
            r'^\s*includeWithPath\(\s*"([\w-]+)"\s*,\s*"(\.\./[^"\r\n]+)"\s*\)\s*$',
            ''.join(masked), re.MULTILINE)]
        if include_packages or owner != build:
            manifest = workspace / owner / 'pnpm-workspace.yaml'
            if manifest.is_file() and manifest.resolve() == manifest:
                packages = re.search(r'^packages:[ \t]*(?:#[^\n]*)?\n((?:[ \t][^\n]*\n|\n)*)',
                                     manifest.read_text() + '\n', re.MULTILINE)
                if packages:
                    for scalar in re.findall(r'^ +-[ \t]+(?:"(\.\./[^"\\]+)"|\'(\.\./[^\']+)\'|(\.\./[^\s#]+))[ \t]*(?:#[^\n]*)?$',
                                             packages[1], re.MULTILINE):
                        location = next(part for part in scalar if part)
                        entries.append((location, location, False))
            for locations in registration.get('locations', {}).get(owner, {}).values():
                for location in locations:
                    declared = Path(location)
                    if declared.is_absolute() or not declared.parts or '..' in declared.parts or declared.parts[0] == owner:
                        continue
                    entries.append((location, '../' + location, None))
        result = {}
        for project, location, gradle in entries:
            parts = Path(location).parts[1:]
            if (not parts or parts[0].startswith('.') or '..' in parts or parts[0] in protected
                    or any(char in location for char in '*?[]{}\\$')):
                continue
            directory = workspace.joinpath(*parts)
            ancestors = [directory, *(parent for parent in directory.parents if parent != workspace and parent.is_relative_to(workspace))]
            exists = directory.is_dir() if gradle is None else (directory / ('build.gradle.kts' if gradle else 'package.json')).is_file()
            if (directory.resolve() == directory and exists
                    and not any((parent / marker).exists() for parent in ancestors
                                for marker in ('.git', 'settings.gradle.kts', 'settings.gradle'))):
                result[project] = directory
        return result

    competing = {path for owner in private if owner != build for path in declarations(owner).values()}
    return {project: path for project, path in declarations(build).items()
            if not any(path.is_relative_to(other) or other.is_relative_to(path) for other in competing)}


def sibling_projects(workspace, build):
    workspace = Path(workspace).resolve()
    return {project: path.relative_to(workspace).parts[0]
            for project, path in external_projects(workspace, build).items()}


def private_source(path):
    parts = Path(path).parts
    return (any(part.startswith('dev-auth-fixtures') and part.endswith('.json') for part in parts)
            or ('ecosystem', '.state') in zip(parts, parts[1:])
            or ('access', 'local', 'device-auth') in zip(parts, parts[1:], parts[2:]))


def declared_source_roots(workspace, build, configured=None):
    workspace = Path(workspace).resolve()
    declared = {path.relative_to(workspace).parts[0] for path in external_projects(workspace, build, include_packages=True).values()}
    if configured is None or build not in configured:
        return declared
    roots = configured[build]
    if not isinstance(roots, list) or not all(isinstance(name, str) for name in roots):
        raise ValueError('Invalid configured source roots')
    return declared.intersection(roots)


def composite_projects(workspace):
    root = Path(workspace).resolve()
    settings = root / 'settings.gradle.kts'
    policy = ownership_policy(root)
    if policy is None or not settings.is_file() or settings.is_symlink() or not (root / '.git').exists():
        return []
    names = json.loads(policy.read_text()).get('compositeBuilds', [])
    if not isinstance(names, list) or any(not isinstance(name, str) for name in names):
        raise ValueError('Invalid composite build roots')
    return [name for name in names if re.fullmatch(r'[a-zA-Z0-9_-]+', name) and (root / name).resolve() == root / name
            and (root / name / 'settings.gradle.kts').is_file()
            and not (root / name / 'settings.gradle.kts').is_symlink()
            and not (root / name / '.git').exists()]


def source_roots(workspace, builds, configured=None):
    builds = list(builds)
    members = composite_projects(workspace)
    roots = dict.fromkeys([*builds, *(members if set(members).intersection(builds) else [])])
    for build in tuple(roots):
        selected = declared_source_roots(workspace, build, configured)
        for owner in sorted(selected):
            roots[owner] = None
    return list(roots)


def reaktor_artifact_layout(project):
    if project.name != 'reaktor':
        return None
    scripts = ('build.gradle.kts', 'build.gradle')
    placed = {script.parent.name for name in scripts for script in project.glob(f'plane-*/*/{name}')
              if script.is_file()}
    if not placed:
        return None
    flat = {script.parent.name for name in scripts for script in project.glob(f'*/{name}') if script.is_file()}
    return {'placed': sorted(placed), 'flat': sorted(flat),
            'embedded_toolchain': (project / 'dependeasy/settings.gradle.kts').is_file()}


def artifact_checkout_layout(project):
    policy = ownership_policy(project.parent)
    retired = json.loads(policy.read_text()).get('retiredArtifactRoots', {}).get(project.name, []) if policy else []
    if not isinstance(retired, list) or any(
        not isinstance(root, str) or Path(root) == Path('.') or Path(root).is_absolute() or '..' in Path(root).parts
        for root in retired
    ):
        raise ValueError('Invalid retired artifact roots')
    layout = reaktor_artifact_layout(project)
    return {**(layout or {}), 'retired': retired} if retired else layout


def artifact_matches_checkout(relative, layout):
    if layout is None:
        return True
    path = Path(relative)
    if any(path.is_relative_to(root) for root in layout.get('retired', ())):
        return False
    parts = path.parts
    if not parts or 'placed' not in layout:
        return True
    root = parts[0]
    if root == 'dependeasy':
        return layout['embedded_toolchain']
    return root not in layout['placed'] and (not root.startswith('reaktor-') or root in layout['flat'])


def read_hosts_contract(project):
    root = Path(project).resolve()
    contract = root / 'build/dependeasy/remote/hosts.json'
    if not contract.is_file():
        return {}
    if contract.is_symlink() or not contract.resolve().is_relative_to(root) or contract.stat().st_size > 8 * 1024 * 1024:
        raise ValueError('Invalid remote hosts contract')
    policy = json.loads(contract.read_text())
    if not isinstance(policy, dict) or policy.get('schema') != 2:
        raise ValueError('Unsupported remote hosts contract')
    return policy


def bundle_directories(project, policy):
    root = Path(project).resolve()
    locations = policy.get('bundleDirectories', [])
    if not isinstance(locations, list):
        raise ValueError('Invalid bundle declarations')
    paths = []
    for location in locations:
        path = Path(location) if isinstance(location, str) else None
        if path is None or path == Path('.') or path.is_absolute() or '..' in path.parts or not (root / path).resolve().is_relative_to(root):
            raise ValueError('Bundle is not an owned workspace output')
        if any((root / parent).is_symlink() for parent in (path, *path.parents)):
            raise ValueError('Bundle output must not traverse a link')
        paths.append(path)
    return paths


def local_web_output_roots(workspace, build):
    policy = ownership_policy(workspace)
    if policy is None:
        return []
    registration = json.loads(policy.read_text())
    if build not in registration.get('privateBuilds', []):
        return []
    roots = []
    for role, locations in registration.get('locations', {}).get(build, {}).items():
        if not role.startswith('web-output/'):
            continue
        for location in locations:
            relative = Path(location)
            if len(relative.parts) < 2 or relative.parts[0] != '.stash' or '..' in relative.parts:
                continue
            path = workspace / relative
            if path.resolve() == path:
                roots.append(path)
    return roots


def projected_hosts_contract(project, primary, policy):
    root = Path(project).resolve()
    owner = Path(primary).resolve()
    if not policy:
        return policy
    workspace = owner.parent
    declared = None
    local_web = None

    def projected(paths, skip_local_web=False):
        nonlocal declared, local_web
        if not isinstance(paths, list):
            raise ValueError('Invalid output paths')
        result = []
        for location in paths:
            if not isinstance(location, str):
                raise ValueError('Invalid output path')
            if not location.startswith('@repo/'):
                if root == owner:
                    result.append(location)
                continue
            relative = Path(location.removeprefix('@repo/'))
            target = workspace / relative
            if relative == Path('.') or relative.is_absolute() or '..' in relative.parts or target.resolve() != target:
                raise ValueError('External output is not an owned workspace path')
            if skip_local_web and relative.parts[0] == '.stash':
                if local_web is None:
                    local_web = local_web_output_roots(workspace, owner.name)
                if any(target.is_relative_to(path) for path in local_web):
                    continue
            if declared is None:
                declared = external_projects(workspace, owner.name, include_packages=True)
            if not any(target.is_relative_to(path) for path in declared.values()):
                raise ValueError('External output is not an owned workspace path')
            if target.is_relative_to(root):
                result.append(target.relative_to(root).as_posix())
        return result

    result = dict(policy)
    for key in ('bundleDirectories', 'distributionDirectories', 'kotlinExports'):
        result[key] = projected(policy.get(key, []), skip_local_web=key == 'bundleDirectories')
    public = policy.get('publicOutputs', {})
    if not isinstance(public, dict):
        raise ValueError('Invalid public output declarations')
    result['publicOutputs'] = {task: projected(paths, skip_local_web=True) for task, paths in public.items()}
    return result


def desktop_distributions(project, primary, observed):
    root = Path(project).resolve()
    primary = Path(primary).resolve()
    result = {}
    for task, folder in external_projects(primary.parent, primary.name).items():
        if folder.is_relative_to(root) and f':{task}:createDistributable' in observed:
            output = folder / 'build/compose/binaries/main/app'
            if output.resolve() == output:
                result[f':{task}:createDistributable'] = [output.relative_to(root).as_posix()]
    return result
