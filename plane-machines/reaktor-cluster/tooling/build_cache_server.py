#!/usr/bin/env python3
"""Serve the Gradle HTTP build cache from one machine, on loopback unless a token says otherwise.

A build cache is remote code execution by post: whatever it hands back is unpacked into a task's
outputs and then compiled, signed or shipped. So this binds the loopback interface by default, and a
reachable address is served only when a token is configured and presented on every request.
"""
import argparse
import base64
import hmac
import ipaddress
import os
import re
import socket
import sys
import tempfile
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

CACHE_PREFIX = '/cache/'
ENTRY_KEY = re.compile(r'[A-Za-z0-9_.-]{8,128}')
DEFAULT_PORT = 18086
DEFAULT_MAX_ENTRY_BYTES = 64 * 1024 * 1024
TOKEN_VARIABLE = 'REAKTOR_BUILD_CACHE_TOKEN'
MAX_TOKEN_BYTES = 4096
MIN_TOKEN_CHARS = 16


class CacheToken:
    """The one secret this server has. Absent means loopback-only, never unauthenticated reach."""

    def __init__(self, secret=None):
        self.secret = secret or None
        if self.secret is not None and len(self.secret) < MIN_TOKEN_CHARS:
            raise SystemExit(f'A build cache token needs at least {MIN_TOKEN_CHARS} characters')

    @property
    def required(self):
        return self.secret is not None

    def presented(self, header):
        """Constant-time match against `Bearer <token>` or the password half of HTTP Basic."""
        if not self.required:
            return True
        if not header:
            return False
        scheme, _, value = header.partition(' ')
        offered = value.strip()
        if scheme.lower() == 'basic':
            offered = decoded_basic_password(offered)
        elif scheme.lower() != 'bearer':
            return False
        return hmac.compare_digest(offered.encode(), self.secret.encode())


def decoded_basic_password(value):
    try:
        decoded = base64.b64decode(value, validate=True).decode('utf-8', 'replace')
    except (ValueError, TypeError):
        return ''
    return decoded.partition(':')[2]


def read_token(token_file=None, environment=None):
    environment = os.environ if environment is None else environment
    if token_file is not None:
        path = Path(token_file)
        if not path.is_file() or path.is_symlink():
            raise SystemExit(f'The build cache token file must be a regular file: {token_file}')
        if path.stat().st_size > MAX_TOKEN_BYTES:
            raise SystemExit(f'The build cache token file is larger than {MAX_TOKEN_BYTES} bytes: {token_file}')
        return CacheToken(path.read_text().strip())
    return CacheToken((environment.get(TOKEN_VARIABLE) or '').strip())


def loopback_only(host):
    """True when every address this host resolves to is a loopback address."""
    try:
        resolved = socket.getaddrinfo(host, None, type=socket.SOCK_STREAM)
    except socket.gaierror as error:
        raise SystemExit(f'The build cache bind address {host} does not resolve: {error}') from error
    addresses = {entry[4][0] for entry in resolved}
    if not addresses:
        return False
    return all(ipaddress.ip_address(address.partition('%')[0]).is_loopback for address in addresses)


def admitted_bind(host, token):
    """Refuse a reachable bind without a token, naming what to do about it."""
    if loopback_only(host) or token.required:
        return
    raise SystemExit(
        f'Refusing to serve the build cache on {host} without a token: anything that reaches this port could '
        f'replace build outputs. Bind 127.0.0.1, or set {TOKEN_VARIABLE} (or pass --token-file) and bind again.')


class CacheEntries:
    """Cache entries as files under one directory, written whole or not at all."""

    def __init__(self, directory, max_entry_bytes=DEFAULT_MAX_ENTRY_BYTES):
        self.directory = Path(directory)
        self.directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.max_entry_bytes = max_entry_bytes

    def path(self, key):
        return self.directory / key

    def read(self, key):
        entry = self.path(key)
        if not entry.is_file() or entry.is_symlink():
            return None
        return entry.read_bytes()

    def write(self, key, payload):
        descriptor, temporary = tempfile.mkstemp(dir=self.directory, prefix='.writing-')
        try:
            with os.fdopen(descriptor, 'wb') as output:
                output.write(payload)
                output.flush()
                os.fsync(output.fileno())
            os.chmod(temporary, 0o600)
            os.replace(temporary, self.path(key))
        except BaseException:
            Path(temporary).unlink(missing_ok=True)
            raise


class CacheRequest(BaseHTTPRequestHandler):
    server_version = 'reaktor-build-cache/1'
    protocol_version = 'HTTP/1.1'

    @property
    def entries(self):
        return self.server.entries

    def do_GET(self):
        key = self.requested_key()
        if key is None:
            return
        payload = self.entries.read(key)
        if payload is None:
            self.fail(HTTPStatus.NOT_FOUND, 'No such cache entry')
            return
        self.send_response(HTTPStatus.OK)
        self.send_header('Content-Type', 'application/octet-stream')
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_PUT(self):
        key = self.requested_key()
        if key is None:
            return
        declared = self.headers.get('Content-Length')
        if declared is None or not declared.isdigit():
            self.fail(HTTPStatus.LENGTH_REQUIRED, 'A cache entry needs a Content-Length')
            return
        length = int(declared)
        if length > self.entries.max_entry_bytes:
            self.fail(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, 'The cache entry is larger than this cache admits')
            return
        payload = self.rfile.read(length)
        if len(payload) != length:
            self.fail(HTTPStatus.BAD_REQUEST, 'The cache entry was shorter than its Content-Length')
            return
        self.entries.write(key, payload)
        self.respond(HTTPStatus.OK, b'stored')

    def do_HEAD(self):
        key = self.requested_key()
        if key is None:
            return
        payload = self.entries.read(key)
        status = HTTPStatus.NOT_FOUND if payload is None else HTTPStatus.OK
        self.send_response(status)
        self.send_header('Content-Length', '0' if payload is None else str(len(payload)))
        self.end_headers()

    def requested_key(self):
        """The validated entry name, or None once the refusal has been written."""
        if not self.server.token.presented(self.headers.get('Authorization')):
            self.send_response(HTTPStatus.UNAUTHORIZED)
            self.send_header('WWW-Authenticate', 'Bearer realm="reaktor-build-cache"')
            self.send_header('Content-Length', '0')
            self.end_headers()
            return None
        if not self.path.startswith(CACHE_PREFIX):
            self.fail(HTTPStatus.NOT_FOUND, f'This cache serves {CACHE_PREFIX} only')
            return None
        key = self.path[len(CACHE_PREFIX):]
        if not ENTRY_KEY.fullmatch(key):
            self.fail(HTTPStatus.BAD_REQUEST, 'A cache entry name is 8 to 128 characters of [A-Za-z0-9_.-]')
            return None
        return key

    def fail(self, status, reason):
        self.respond(status, reason.encode())

    def respond(self, status, body):
        self.send_response(status)
        self.send_header('Content-Type', 'text/plain; charset=utf-8')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, format, *args):
        if self.server.verbose:
            sys.stderr.write('%s - %s\n' % (self.address_string(), format % args))


class CacheServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, address, entries, token, verbose=False):
        self.entries = entries
        self.token = token
        self.verbose = verbose
        super().__init__(address, CacheRequest)


def serve(host='127.0.0.1', port=DEFAULT_PORT, directory=None, token=None,
          max_entry_bytes=DEFAULT_MAX_ENTRY_BYTES, verbose=False):
    token = token or CacheToken()
    admitted_bind(host, token)
    entries = CacheEntries(directory or Path.cwd() / 'build-cache-entries', max_entry_bytes)
    return CacheServer((host, port), entries, token, verbose)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--host', default='127.0.0.1', help='Bind address; a reachable one requires a token')
    parser.add_argument('--port', type=int, default=DEFAULT_PORT)
    parser.add_argument('--directory', type=Path, required=True, help='Where entries are kept')
    parser.add_argument('--token-file', type=Path, help=f'A file holding the token; else ${TOKEN_VARIABLE}')
    parser.add_argument('--max-entry-bytes', type=int, default=DEFAULT_MAX_ENTRY_BYTES)
    parser.add_argument('--verbose', action='store_true')
    args = parser.parse_args(argv)
    token = read_token(args.token_file)
    server = serve(args.host, args.port, args.directory, token, args.max_entry_bytes, args.verbose)
    authority = 'a token on every request' if token.required else 'loopback only, no token configured'
    print(f'Build cache on http://{args.host}:{server.server_address[1]}{CACHE_PREFIX} ({authority})', flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
