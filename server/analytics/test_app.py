# SPDX-License-Identifier: GPL-3.0-only
import base64
import datetime as dt
import json
import os
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

from app import AnalyticsStore, RateLimiter, TZ_SHANGHAI, make_handler, parse_heartbeat_payload


class AnalyticsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmpdir = tempfile.TemporaryDirectory()
        self.db_path = os.path.join(self.tmpdir.name, "analytics.sqlite3")
        self.store = AnalyticsStore(self.db_path)

    def tearDown(self) -> None:
        self.store.close()
        self.tmpdir.cleanup()

    def test_online_dau_wau_mau_deduplication(self) -> None:
        now = dt.datetime(2026, 12, 12, 15, 30, 0, tzinfo=TZ_SHANGHAI).timestamp()
        # Device A: active 2 mins ago (online + today + yesterday)
        self.store.record_heartbeat("inst-aaa111", "0.7.1", 68, "round", 36, "arm64-v8a", now_ts=now - 86400)
        self.store.record_heartbeat("inst-aaa111", "0.7.1", 68, "round", 36, "arm64-v8a", now_ts=now - 120)
        # Device B: active 20 mins ago (today DAU, NOT online in 5-min window)
        self.store.record_heartbeat("inst-bbb222", "0.7.1", 68, "rect", 28, "arm64-v8a", now_ts=now - 1200)
        # Device C: active 10 days ago (same month MAU, not WAU)
        self.store.record_heartbeat("inst-ccc333", "0.7.0", 67, "rect", 27, "armeabi-v7a", now_ts=now - 10 * 86400)

        s = self.store.stats(days=14, online_minutes=5, now_ts=now)
        self.assertEqual(s["online_now"], 1)
        self.assertEqual(s["dau_today"], 2)
        self.assertEqual(s["dau_yesterday"], 1)
        self.assertEqual(s["wau_7d"], 2)
        self.assertEqual(s["mau_month"], 3)
        self.assertEqual(s["mau_30d"], 3)
        self.assertEqual(s["total_installs"], 3)
        self.assertEqual(s["new_today"], 1)  # Device B only; A first seen yesterday
        self.assertEqual(len(s["daily_series"]), 14)

    def test_http_heartbeat_and_basic_auth_dashboard(self) -> None:
        server = ThreadingHTTPServer(
            ("127.0.0.1", 0),
            make_handler(self.store, "admin", "secret123", RateLimiter()),
        )
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            # Post heartbeat without auth
            body = json.dumps(
                {
                    "install_id": "watch-test-001",
                    "version": "0.7.1",
                    "version_code": 68,
                    "shape": "round",
                    "sdk": 36,
                    "abi": "arm64-v8a",
                }
            ).encode("utf-8")
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/terminal/heartbeat",
                data=body,
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req) as resp:
                self.assertEqual(resp.status, 200)
                self.assertTrue(json.loads(resp.read())["ok"])

            # Dashboard requires Basic Auth
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                urllib.request.urlopen(f"http://127.0.0.1:{port}/api/stats")
            self.assertEqual(ctx.exception.code, 401)

            # With Basic Auth succeeds
            auth = base64.b64encode(b"admin:secret123").decode("ascii")
            stats_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/api/stats",
                headers={"Authorization": f"Basic {auth}"},
            )
            with urllib.request.urlopen(stats_req) as resp:
                data = json.loads(resp.read())
                self.assertEqual(data["online_now"], 1)
                self.assertEqual(data["dau_today"], 1)
                self.assertEqual(data["shapes"][0]["shape"], "round")

            html_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/",
                headers={"Authorization": f"Basic {auth}"},
            )
            with urllib.request.urlopen(html_req) as resp:
                html_text = resp.read().decode("utf-8")
                self.assertIn("红果终端", html_text)
                self.assertIn("0.7.1", html_text)
        finally:
            server.shutdown()
            server.server_close()

    def test_rejects_malformed_payload(self) -> None:
        with self.assertRaises(ValueError):
            parse_heartbeat_payload(b'{"install_id":"bad","version":"0.7.1"}')


if __name__ == "__main__":
    unittest.main()
