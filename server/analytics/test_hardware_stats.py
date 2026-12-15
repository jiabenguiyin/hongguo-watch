# SPDX-License-Identifier: GPL-3.0-only
import concurrent.futures
from contextlib import closing
import http.client
import json
from pathlib import Path
import sqlite3
import tempfile
import threading
import time
import unittest
from http.server import ThreadingHTTPServer

import hardware_stats
from app import AnalyticsStore, RateLimiter, make_handler, parse_heartbeat_payload

SAMPLE = dict(width_px=454, height_px=454, density_dpi=320, refresh="50_60",
              ram_total="1g_2g", ram_available="512m_1g", device_type="watch", cpu_model="Exynos W920")
KEY = "v1:" + "a" * 64


class HardwareStatsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = str(Path(temp.name) / "test.sqlite3")
        self.store = AnalyticsStore(self.path)
        self.addCleanup(self.store.close)
        self.ts = int(time.time())

    def record(self, install, data=None, when=0, key=None, version="0.7.3"):
        body = dict(install_id=install, version=version, version_code=71, shape="round",
                    sdk=34, model="Smart Watch", abi="arm64-v8a")
        if key is not None:
            body["analytics_device_id"] = key
        if data is not None:
            body["hardware"] = data
        self.store.record_heartbeat(**parse_heartbeat_payload(json.dumps(body).encode()), now_ts=self.ts + when)

    def stats(self, days=7):
        return self.store.stats(days=days, now_ts=self.ts)

    def test_old_clients_remain_missing_and_upgrade_links_existing_history(self):
        self.record("legacy-71", version="0.7.1")
        self.record("legacy-72", version="0.7.2", when=-7200)
        self.assertEqual(self.stats()["hardware"]["reporting_devices"], 0)
        self.record("legacy-72", SAMPLE, key=KEY)
        self.record("reinstalled", SAMPLE, key=KEY)
        stats = self.stats()
        self.assertEqual(stats["total_installs"], 2)
        self.assertEqual(stats["dau_today"], 2)
        self.assertEqual(stats["online_now"], 2)
        hw = stats["hardware"]
        self.assertEqual((hw["active_devices"], hw["reporting_devices"]), (2, 1))
        self.assertEqual(set(hw["groups"]), set(hardware_stats.TITLES))
        for group in hw["groups"].values():
            self.assertEqual((group["reported"], group["missing"], group["other"]), (1, 1, 0))
        self.assertEqual(hw["groups"]["resolution"]["items"], [{"value": "454×454", "devices": 1}])
        self.assertNotIn("legacy-", json.dumps(hw))
        self.assertNotIn(KEY, json.dumps(hw))
        self.assertNotIn("reinstalled", json.dumps(hw))

    def test_each_metric_uses_latest_valid_report_from_any_linked_install(self):
        self.record("before", SAMPLE, when=-60, key=KEY)
        self.record("after2", {"density_dpi": 260, "refresh": "ge120"}, when=-10, key=KEY)
        self.record("before", {"density_dpi": 400, "ram_available": "lt128m"}, key=KEY)
        self.record("before", dict(SAMPLE, density_dpi=180), when=-100, key=KEY)
        self.record("after2", {"density_dpi": -1, "refresh": 60}, key=KEY)
        groups = self.stats()["hardware"]["groups"]
        for k, expected in (("density_dpi", "400"), ("refresh", "ge120"), ("ram_available", "lt128m"),
                            ("cpu_model", "EXYNOS W920"), ("device_type", "watch")):
            self.assertEqual(groups[k]["items"], [dict(value=expected, devices=1)])

    def test_conflicted_install_does_not_overwrite_another_watch(self):
        self.record("repeat", SAMPLE, key=KEY)
        self.record("repeat", dict(SAMPLE, width_px=410, height_px=502, device_type="normal"), key="v1:"+"b"*64)
        stats = self.stats()
        self.assertEqual(stats["identity_conflicts"], 1)
        self.assertEqual(stats["hardware"]["active_devices"], 2)
        self.assertEqual({v["value"] for v in stats["hardware"]["groups"]["resolution"]["items"]},
                         {"410×502", "454×454"})

    def test_sample_window_is_the_same_shanghai_calendar_period_as_the_chart(self):
        self.record("old-001", SAMPLE, when=-8*86400)
        self.record("old-001", None)
        self.record("old-002", SAMPLE, when=-9*86400)
        short = self.stats(7)["hardware"]
        self.assertEqual((short["active_devices"], short["reporting_devices"]), (1, 0))
        self.assertEqual(self.stats(30)["hardware"]["reporting_devices"], 2)

    def test_unsupported_values_are_not_stored_or_counted_as_low_hardware(self):
        unsafe = dict(width_px=True, height_px=400, density_dpi=True, refresh=59.94, ram_total=1000000,
                      ram_available={}, cpu_model="<script>", device_type=["watch"], serial="extra")
        for value in ("unknown", "RANCHU", "qcom", "ABCDEF0123456789", "A"*49, "device12345678901", "hi\nthere", "<b>x</b>", 123):
            self.assertEqual(hardware_stats.normalize(dict(unsafe, cpu_model=value)), {})
        for i, data in enumerate([unsafe, "bad", [], {"width_px": 454}, {"density_dpi": 9999}]):
            self.record("invalid"+str(i), data)
        self.record("one-good", dict(unsafe, density_dpi=226))
        hw = self.stats()["hardware"]
        self.assertEqual(hw["reporting_devices"], 1)
        self.assertEqual(hw["groups"]["density_dpi"]["missing"], 5)
        with closing(sqlite3.connect(self.path)) as db:
            self.assertEqual(db.execute("SELECT metric, value FROM device_hardware").fetchall(),
                             [("density_dpi", "226")])

    def test_one_record_per_install_per_metric_with_concurrent_heartbeats(self):
        with concurrent.futures.ThreadPoolExecutor(max_workers=5) as jobs:
            list(jobs.map(lambda n: self.record("one-id", dict(SAMPLE, density_dpi=400 - n), -n, KEY), range(25)))
        with closing(sqlite3.connect(self.path)) as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM device_hardware").fetchone()[0], 7)
        groups = self.stats()["hardware"]["groups"]
        self.assertEqual(groups["density_dpi"]["items"], [dict(value="400", devices=1)])

    def test_aggregation_has_complete_denominators_and_long_tail(self):
        for i in range(20):
            self.record("chip-model-"+str(i), dict(SAMPLE, cpu_model=f"MT{i + 6000}"))
        hw = self.stats()["hardware"]
        group = hw["groups"]["cpu_model"]
        self.assertEqual(len(group["items"]), 12)
        self.assertEqual(group["other"], 8)
        for group in hw["groups"].values():
            self.assertEqual(sum(item["devices"] for item in group["items"])+group["other"]+group["missing"], 20)
        page = hardware_stats.render(hw)
        self.assertIn("其他", page)
        self.assertIn("100.0%", page)
        self.assertNotIn("chip-model-", page)

    def test_hardware_write_or_read_failure_does_not_break_heartbeat_or_history(self):
        with closing(sqlite3.connect(self.path)) as db:
            db.execute("DROP TABLE device_hardware")
        self.record("one-id", SAMPLE, key=KEY)
        self.assertEqual(self.stats()["dau_today"], 1)
        self.assertIsNone(self.stats()["hardware"])
        other = AnalyticsStore(self.path)
        try:
            self.assertEqual(other.stats()["total_installs"], 1)
        finally:
            other.close()

    def test_http_success_for_all_three_versions_and_admin_only_aggregates(self):
        handler = make_handler(self.store, limiter=RateLimiter(), admin_user="qa", admin_password="local-only-test")
        server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        thread = threading.Thread(target=server.serve_forever, args=(0.03,), daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        for i, version in enumerate(["0.7.1", "0.7.2", "0.7.3"]):
            payload = {"install_id": f"test-install-{i}", "version": version}
            if i == 2:
                payload.update(analytics_device_id=KEY, hardware=SAMPLE)
            conn = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=4)
            conn.request("POST", "/terminal/heartbeat", json.dumps(payload))
            self.assertEqual(conn.getresponse().status, 200)
            conn.close()
        conn = http.client.HTTPConnection("127.0.0.1", server.server_port, timeout=4)
        conn.request("GET", "/api/stats")
        self.assertEqual(conn.getresponse().status, 401)
        conn.close()
        self.assertEqual(self.stats()["hardware"]["active_devices"], 3)
        self.assertEqual(self.stats()["hardware"]["reporting_devices"], 1)


if __name__ == "__main__":
    unittest.main()
