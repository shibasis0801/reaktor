"""Ordered SSH transport resolver for Reaktor cluster tooling.

Allows Thunderbolt-primary workers to automatically degrade to LAN / Wi-Fi (or Tunnel)
when the direct cable is unplugged, and promote back to Thunderbolt when reconnected.
"""
import os
from pathlib import Path
import re
import socket
import subprocess
import time

SAFE_HOST_RE = re.compile(r'^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$')
IPV4_RE = re.compile(r'^\d{1,3}(?:\.\d{1,3}){3}$')
HEALTHY_TTL_SECONDS = 20.0
DEGRADED_REPROBE_SECONDS = 15.0
FAST_TCP_TIMEOUT_SECONDS = 0.45
LAN_TCP_TIMEOUT_SECONDS = 1.2

_CACHE = {}


def clear_cache():
    _CACHE.clear()


def parse_ssh_config(path=None):
    config_path = Path(path) if path is not None else Path.home() / '.ssh' / 'config'
    if not config_path.is_file():
        return {}
    result = {}
    current_hosts = []
    hostname = None
    port = 22
    has_proxy = False

    def flush():
        for alias in current_hosts:
            if '*' not in alias and '?' not in alias and not alias.startswith('!'):
                result[alias] = {'hostname': hostname, 'port': port, 'proxy': has_proxy}

    try:
        for raw in config_path.read_text().splitlines():
            line = raw.split('#', 1)[0].strip()
            if not line:
                continue
            parts = line.split(None, 1)
            if len(parts) < 2:
                continue
            key, value = parts[0].lower(), parts[1].strip()
            if key == 'host':
                flush()
                current_hosts = [tok for tok in value.split() if tok]
                hostname = None
                port = 22
                has_proxy = False
            elif key == 'hostname' and current_hosts:
                hostname = value
            elif key == 'port' and current_hosts:
                try:
                    parsed = int(value)
                    if 1 <= parsed <= 65535:
                        port = parsed
                except ValueError:
                    pass
            elif key in ('proxycommand', 'proxyjump') and current_hosts and value.lower() != 'none':
                has_proxy = True
        flush()
    except OSError:
        return {}
    return result


def infer_kind(alias, meta=None, is_primary=False):
    lower = alias.lower()
    host = (meta or {}).get('hostname') or ''
    host_l = host.lower()
    if (meta or {}).get('proxy') or lower.endswith('-remote') or 'tunnel' in lower:
        return 'Tunnel'
    if lower.endswith('-lan') or lower.endswith('-wifi') or host_l.endswith('.local') or host_l.startswith(('192.168.', '172.')):
        return 'LAN / Wi-Fi'
    if lower.endswith('-tb') or 'thunderbolt' in lower or (is_primary and host_l.startswith('10.')):
        return 'Thunderbolt'
    return 'SSH'


def _default_timeout(kind):
    return {'Thunderbolt': 2, 'LAN / Wi-Fi': 3, 'Ethernet': 3, 'Tunnel': 6}.get(kind, 3)


def endpoints_for(config, primary_host, ssh_config_path=None):
    if not isinstance(primary_host, str) or not SAFE_HOST_RE.match(primary_host):
        raise ValueError(f'Invalid primary worker host: {primary_host!r}')
    ssh_meta = parse_ssh_config(ssh_config_path)
    declared = []
    raw_transports = (config or {}).get('host_transports')
    if isinstance(raw_transports, list):
        for idx, entry in enumerate(raw_transports):
            if not isinstance(entry, dict):
                continue
            alias = str(entry.get('ssh') or '').strip()
            if not SAFE_HOST_RE.match(alias):
                continue
            meta = ssh_meta.get(alias)
            kind = str(entry.get('kind') or '').strip() or infer_kind(alias, meta, is_primary=(idx == 0))
            priority = entry.get('priority') if isinstance(entry.get('priority'), int) else (idx + 1)
            timeout = entry.get('timeout_seconds') if isinstance(entry.get('timeout_seconds'), int) else _default_timeout(kind)
            timeout = max(1, min(30, timeout))
            declared.append({'ssh': alias, 'kind': kind, 'priority': priority, 'timeout': timeout, 'meta': meta})

    raw_fallbacks = (config or {}).get('fallback_hosts')
    if not declared and isinstance(raw_fallbacks, list):
        pmeta = ssh_meta.get(primary_host)
        declared.append({'ssh': primary_host, 'kind': infer_kind(primary_host, pmeta, True), 'priority': 1, 'timeout': 2, 'meta': pmeta})
        for idx, alias in enumerate(raw_fallbacks):
            alias = str(alias or '').strip()
            if not SAFE_HOST_RE.match(alias) or alias == primary_host:
                continue
            meta = ssh_meta.get(alias)
            kind = infer_kind(alias, meta, False)
            declared.append({'ssh': alias, 'kind': kind, 'priority': idx + 2, 'timeout': _default_timeout(kind), 'meta': meta})

    if not declared:
        pmeta = ssh_meta.get(primary_host)
        declared.append({'ssh': primary_host, 'kind': infer_kind(primary_host, pmeta, True), 'priority': 1, 'timeout': 3, 'meta': pmeta})
    elif all(item['ssh'] != primary_host for item in declared):
        pmeta = ssh_meta.get(primary_host)
        declared.insert(0, {'ssh': primary_host, 'kind': infer_kind(primary_host, pmeta, True), 'priority': 0, 'timeout': 2, 'meta': pmeta})

    declared.sort(key=lambda item: item['priority'])
    seen = set()
    unique = []
    for item in declared:
        if item['ssh'] not in seen:
            seen.add(item['ssh'])
            unique.append(item)
    return unique


def _tcp_fast_unreachable(endpoint):
    meta = endpoint.get('meta') or {}
    if meta.get('proxy'):
        return False
    host = meta.get('hostname') or ''
    if not host or (not IPV4_RE.match(host) and not host.lower().endswith('.local')):
        return False
    port = meta.get('port', 22)
    timeout = FAST_TCP_TIMEOUT_SECONDS if endpoint.get('kind') == 'Thunderbolt' else LAN_TCP_TIMEOUT_SECONDS
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return False
    except (socket.timeout, TimeoutError, ConnectionRefusedError):
        return True
    except OSError:
        return False


def _ssh_probe(alias, timeout):
    try:
        res = subprocess.run(
            ['ssh', '-o', 'BatchMode=yes', f'-o', f'ConnectTimeout={timeout}',
             '-o', 'ServerAliveInterval=3', '-o', 'ServerAliveCountMax=1', '--', alias, 'true'],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=timeout + 3,
        )
        return res.returncode == 0
    except (subprocess.SubprocessError, OSError):
        return False


def resolve_ssh_host(config, primary_host, *, dry_run=False, ssh_config_path=None, probe_fn=None, tcp_check=True, now_fn=time.monotonic):
    """Return (active_ssh_alias, kind, degraded) for the configured worker."""
    endpoints = endpoints_for(config, primary_host, ssh_config_path=ssh_config_path)
    primary = endpoints[0]
    if dry_run or len(endpoints) == 1:
        return primary['ssh'], primary['kind'], False

    override = os.environ.get('REMOTE_DEV_SSH_HOST', '').strip()
    if override and SAFE_HOST_RE.match(override):
        matched = next((ep for ep in endpoints if ep['ssh'] == override), None)
        if matched:
            return matched['ssh'], matched['kind'], matched['ssh'] != primary['ssh']

    key = tuple((ep['ssh'], ep['priority']) for ep in endpoints)
    now = now_fn()
    cached = _CACHE.get(key)
    if cached is not None:
        if not cached['degraded'] and (now - cached['observed']) < HEALTHY_TTL_SECONDS:
            return cached['ssh'], cached['kind'], False
        if cached['degraded'] and (now - cached['last_primary_check']) < DEGRADED_REPROBE_SECONDS:
            return cached['ssh'], cached['kind'], True

    prober = probe_fn or _ssh_probe
    for ep in endpoints:
        if tcp_check and probe_fn is None and _tcp_fast_unreachable(ep):
            continue
        if prober(ep['ssh'], ep['timeout']):
            degraded = ep['ssh'] != primary['ssh']
            _CACHE[key] = {
                'ssh': ep['ssh'],
                'kind': ep['kind'],
                'degraded': degraded,
                'observed': now,
                'last_primary_check': now,
            }
            return ep['ssh'], ep['kind'], degraded

    if cached is not None:
        return cached['ssh'], cached['kind'], cached['degraded']
    return primary['ssh'], primary['kind'], False
