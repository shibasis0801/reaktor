import threading
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from tempfile import TemporaryDirectory

import build_cache_server as cache

TOKEN = 'a-token-long-enough-to-use'


class BuildCacheAuthorityTest(unittest.TestCase):
    def test_a_reachable_bind_without_a_token_is_refused_with_what_to_do(self):
        with self.assertRaises(SystemExit) as refusal:
            cache.admitted_bind('0.0.0.0', cache.CacheToken())
        self.assertIn('0.0.0.0', str(refusal.exception))
        self.assertIn(cache.TOKEN_VARIABLE, str(refusal.exception))
        self.assertIn('127.0.0.1', str(refusal.exception))

    def test_loopback_serves_without_a_token_and_a_reachable_bind_serves_with_one(self):
        self.assertIsNone(cache.admitted_bind('127.0.0.1', cache.CacheToken()))
        self.assertIsNone(cache.admitted_bind('localhost', cache.CacheToken()))
        self.assertIsNone(cache.admitted_bind('0.0.0.0', cache.CacheToken(TOKEN)))

    def test_only_the_configured_token_is_presented_as_bearer_or_basic(self):
        token = cache.CacheToken(TOKEN)
        basic = cache.base64.b64encode(f'cache:{TOKEN}'.encode()).decode()
        self.assertTrue(token.presented(f'Bearer {TOKEN}'))
        self.assertTrue(token.presented(f'Basic {basic}'))
        self.assertFalse(token.presented(f'Bearer {TOKEN}x'))
        self.assertFalse(token.presented(f'Token {TOKEN}'))
        self.assertFalse(token.presented(TOKEN))
        self.assertFalse(token.presented(None))
        self.assertFalse(token.presented('Basic not-base64'))

    def test_the_offered_token_is_compared_in_constant_time(self):
        compared = []
        original = cache.hmac.compare_digest

        def recorded(left, right):
            compared.append((left, right))
            return original(left, right)

        cache.hmac.compare_digest = recorded
        self.addCleanup(setattr, cache.hmac, 'compare_digest', original)
        self.assertTrue(cache.CacheToken(TOKEN).presented(f'Bearer {TOKEN}'))
        self.assertEqual([(TOKEN.encode(), TOKEN.encode())], compared)

    def test_a_short_token_is_refused_and_an_absent_one_leaves_the_cache_unauthenticated(self):
        with self.assertRaises(SystemExit):
            cache.CacheToken('too-short')
        self.assertFalse(cache.CacheToken('').required)
        self.assertFalse(cache.CacheToken(None).required)
        self.assertTrue(cache.CacheToken(TOKEN).required)

    def test_the_token_is_read_from_a_file_or_the_environment(self):
        with TemporaryDirectory() as temporary:
            file = Path(temporary) / 'token'
            file.write_text(TOKEN + '\n')
            self.assertEqual(TOKEN, cache.read_token(file).secret)
            self.assertEqual(TOKEN, cache.read_token(None, {cache.TOKEN_VARIABLE: TOKEN}).secret)
            self.assertFalse(cache.read_token(None, {}).required)
            with self.assertRaises(SystemExit):
                cache.read_token(Path(temporary) / 'absent')


class BuildCacheServiceTest(unittest.TestCase):
    def serve(self, token=None):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        server = cache.serve('127.0.0.1', 0, Path(temporary.name) / 'entries', token, max_entry_bytes=64)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(thread.join, 5)
        self.addCleanup(server.shutdown)
        self.addCleanup(server.server_close)
        return server, f'http://127.0.0.1:{server.server_address[1]}{cache.CACHE_PREFIX}'

    def call(self, url, method='GET', body=None, authorization=None):
        request = urllib.request.Request(url, data=body, method=method)
        if authorization:
            request.add_header('Authorization', authorization)
        direct = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            with direct.open(request, timeout=10) as response:
                return response.status, response.read()
        except urllib.error.HTTPError as failure:
            return failure.code, failure.read()

    def test_every_request_needs_the_token_once_one_is_configured(self):
        _, base = self.serve(cache.CacheToken(TOKEN))
        key = 'a' * 32
        self.assertEqual(401, self.call(base + key)[0])
        self.assertEqual(401, self.call(base + key, 'PUT', b'payload')[0])
        self.assertEqual(401, self.call(base + key, authorization=f'Bearer {TOKEN}x')[0])
        self.assertEqual(200, self.call(base + key, 'PUT', b'payload', f'Bearer {TOKEN}')[0])
        self.assertEqual((200, b'payload'), self.call(base + key, authorization=f'Bearer {TOKEN}'))

    def test_a_loopback_cache_without_a_token_stores_and_returns_entries(self):
        _, base = self.serve()
        key = 'b' * 32
        self.assertEqual(404, self.call(base + key)[0])
        self.assertEqual(200, self.call(base + key, 'PUT', b'classes.jar')[0])
        self.assertEqual((200, b'classes.jar'), self.call(base + key))

    def test_entry_names_outside_the_cache_path_and_oversize_entries_are_refused(self):
        _, base = self.serve()
        self.assertEqual(400, self.call(base + '../escape')[0])
        self.assertEqual(400, self.call(base + 'short')[0])
        self.assertEqual(404, self.call(base.replace(cache.CACHE_PREFIX, '/elsewhere/') + 'c' * 32)[0])
        self.assertEqual(413, self.call(base + 'c' * 32, 'PUT', b'x' * 65)[0])
        self.assertEqual(404, self.call(base + 'c' * 32)[0])

    def test_an_entry_is_replaced_whole_and_leaves_no_partial_file_behind(self):
        server, base = self.serve()
        key = 'd' * 32
        self.assertEqual(200, self.call(base + key, 'PUT', b'first')[0])
        self.assertEqual(200, self.call(base + key, 'PUT', b'second')[0])
        self.assertEqual((200, b'second'), self.call(base + key))
        self.assertEqual([key], sorted(path.name for path in server.entries.directory.iterdir()))


if __name__ == '__main__':
    unittest.main()
