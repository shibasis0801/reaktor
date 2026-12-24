import unittest
import cluster_transport


class ClusterTransportTest(unittest.TestCase):
    def setUp(self):
        cluster_transport.clear_cache()

    def tearDown(self):
        cluster_transport.clear_cache()

    def test_single_host_returns_primary_without_probing(self):
        probed = []
        alias, kind, degraded = cluster_transport.resolve_ssh_host(
            {'host': 'worker-primary'},
            'worker-primary',
            probe_fn=lambda host, timeout: probed.append(host) or True,
            tcp_check=False,
        )
        self.assertEqual(('worker-primary', 'SSH', False), (alias, kind, degraded))
        self.assertEqual([], probed)

    def test_degrades_from_thunderbolt_to_lan_wifi_and_promotes_back(self):
        config = {
            'host': 'worker-tb',
            'host_transports': [
                {'ssh': 'worker-tb', 'kind': 'Thunderbolt', 'priority': 1, 'timeout_seconds': 2},
                {'ssh': 'worker-lan', 'kind': 'LAN / Wi-Fi', 'priority': 2, 'timeout_seconds': 3},
            ],
        }
        now = [100.0]
        tb_up = [False]
        calls = []

        def probe(host, timeout):
            calls.append(host)
            return tb_up[0] if host == 'worker-tb' else True

        # 1. Primary TB down -> degrades to LAN/Wi-Fi
        alias, kind, degraded = cluster_transport.resolve_ssh_host(
            config, 'worker-tb', probe_fn=probe, tcp_check=False, now_fn=lambda: now[0]
        )
        self.assertEqual(('worker-lan', 'LAN / Wi-Fi', True), (alias, kind, degraded))
        self.assertEqual(['worker-tb', 'worker-lan'], calls)

        # 2. Within reprobe interval -> returns cached LAN/Wi-Fi without re-probing
        calls.clear()
        now[0] += 5.0
        alias, kind, degraded = cluster_transport.resolve_ssh_host(
            config, 'worker-tb', probe_fn=probe, tcp_check=False, now_fn=lambda: now[0]
        )
        self.assertEqual(('worker-lan', 'LAN / Wi-Fi', True), (alias, kind, degraded))
        self.assertEqual([], calls)

        # 3. After reprobe interval and TB cable reconnected -> promotes back to Thunderbolt
        tb_up[0] = True
        now[0] += 15.0
        alias, kind, degraded = cluster_transport.resolve_ssh_host(
            config, 'worker-tb', probe_fn=probe, tcp_check=False, now_fn=lambda: now[0]
        )
        self.assertEqual(('worker-tb', 'Thunderbolt', False), (alias, kind, degraded))
        self.assertEqual(['worker-tb'], calls)

    def test_dry_run_skips_network_probes(self):
        config = {
            'host': 'worker-tb',
            'fallback_hosts': ['worker-lan'],
        }
        probed = []
        alias, _, degraded = cluster_transport.resolve_ssh_host(
            config, 'worker-tb', dry_run=True, probe_fn=lambda h, t: probed.append(h) or True, tcp_check=False
        )
        self.assertEqual(('worker-tb', False), (alias, degraded))
        self.assertEqual([], probed)


if __name__ == '__main__':
    unittest.main()
