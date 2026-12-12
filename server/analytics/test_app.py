# SPDX-License-Identifier: GPL-3.0-only
import base64
import datetime as dt
import html
import json
import os
import tempfile
import re
import threading
import unittest
import urllib.error
import urllib.request
from urllib.parse import parse_qs, urlsplit
from http.server import ThreadingHTTPServer

from app import (
    AnalyticsStore,
    AuthManager,
    RateLimiter,
    TZ_SHANGHAI,
    make_handler,
    parse_heartbeat_payload,
    sanitize_next_url,
)
from diagnostics_ui import page


class AnalyticsTest(unittest.TestCase):
    def test_diagnostics_links_preserve_filters_and_escape_report_data(self) -> None:
        dangerous = 'x"><img src=x onerror=alert(1)>'
        params = {"days": ["30"], "event": [dangerous], "q": ["重试 & 失败"],
                  "install_id": ["test-123"], "severity": ["error"], "limit": ["20"]}
        report = {
            "range": {"from": "2026-12-01", "to": "2026-12-30"},
            "summary": {"events": 1, "errors": 1, "warnings": 0, "devices": 1,
                        "scanned": 10, "malformed": 0, "truncated": True},
            "devices": [], "top_events": [(dangerous, 1)], "top_errors": [(dangerous, 1)],
            "logs": [{"name": dangerous, "severity": "error", "received_at": "", "install_id": "test-123"}],
        }
        rendered = page(params, report)
        api = re.search(r'href="(/api/report\?[^"]+)"', rendered).group(1)
        self.assertEqual(parse_qs(urlsplit(html.unescape(api)).query), params)
        self.assertNotIn("<img", rendered)
        self.assertNotIn("<script", rendered)
        self.assertIn("结果不完整", rendered)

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

    def test_online_samples_use_local_time_and_distinguish_silence_from_missing_data(self) -> None:
        # Sunday evening -> Monday morning in UTC+8, still Sunday in UTC.
        midnight = dt.datetime(2026, 12, 14, tzinfo=TZ_SHANGHAI).timestamp()
        for second in (midnight - 365, midnight - 320):
            self.store.record_heartbeat("watch-01", "0.7.1", 68, "rect", 28, "arm64-v8a", now_ts=second)
        self.store.sample_online(midnight - 300)
        self.store.sample_online(midnight)
        self.store.record_heartbeat("watch-02", "0.7.1", 68, "rect", 28, "arm64-v8a", now_ts=midnight + 10)
        self.store.sample_online(midnight + 20)  # Restart within the sampled slot.
        self.store.sample_online(midnight + 300)
        self.store.sample_online(midnight + 7200)
        a = self.store.stats(days=2, online_minutes=60, now_ts=midnight + 7200)["activity"]
        self.assertEqual(a["sample_count"], 4)
        self.assertEqual(a["weekdays"][6][23], 1)
        self.assertEqual(a["weekdays"][0][:3], [0.5, None, 0])
        self.assertEqual(a["today"][:3], [0.5, None, 0])
        self.assertEqual(a["by_hour_samples"][:3], [2, 0, 1])
        self.assertIsNone(a["quiet_hour"])
        self.assertIsNone(a["peak_hour"])
        today = self.store.stats(days=1, now_ts=midnight + 7200)["activity"]
        self.assertEqual(today["sample_count"], 3)
        self.assertIsNone(today["hourly"][23])
        self.store.sample_online(midnight + 90 * 86400)
        self.assertEqual(self.store.stats(days=2, now_ts=midnight)["activity"]["sample_count"], 0)

    def test_update_window_uses_only_complete_days(self) -> None:
        start = int(dt.datetime(2026, 12, 10, tzinfo=TZ_SHANGHAI).timestamp())
        # Day 0 lacks just one sample, day 4 is ongoing. Both days would distort the result.
        rows = []
        for day in range(5):
            for slot in range(288):
                if day == 0 and slot == 287:
                    continue
                hour = slot // 12
                online = {4: day, 20: 100 + day}.get(hour, 50)
                if day in (0, 4) and hour == 4:
                    online = 1000
                rows.append((start + day * 86400 + slot * 300, online))
        with self.store._conn:
            self.store._conn.executemany("INSERT INTO online_samples (slot, online) VALUES (?, ?)", rows)
        now = start + 4 * 86400 + 5 * 3600
        insufficient = self.store.stats(days=3, now_ts=now)["activity"]
        self.assertEqual(insufficient["complete_days"], 2)
        self.assertIsNone(insufficient["quiet_hour"])
        a = self.store.stats(days=5, now_ts=now)["activity"]
        self.assertEqual(a["complete_days"], 3)
        self.assertEqual(a["hourly"][4], 401.2)
        self.assertEqual(a["quiet_hour"], 4)
        self.assertEqual(a["quiet_average"], 2.0)
        self.assertEqual(a["peak_hour"], 20)
        self.assertEqual(a["peak_average"], 102.0)
        self.assertIsNone(a["today"][6])

    def test_no_arbitrary_recommendation_when_all_hours_identical(self) -> None:
        start = int(dt.datetime(2026, 12, 10, tzinfo=TZ_SHANGHAI).timestamp())
        with self.store._conn:
            self.store._conn.executemany(
                "INSERT INTO online_samples (slot, online) VALUES (?, 0)",
                ((start + i * 300,) for i in range(3 * 288)),
            )
        a = self.store.stats(days=7, now_ts=start + 3 * 86400)["activity"]
        self.assertEqual(a["complete_days"], 3)
        self.assertIsNone(a["quiet_hour"])
        self.assertIsNone(a["peak_hour"])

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
                    "model": "Xiaomi Watch S3",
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
                self.assertEqual(data["models"][0]["model"], "Xiaomi Watch S3")
                self.assertEqual(data["models"][0]["online"], 1)

            html_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/",
                headers={"Authorization": f"Basic {auth}"},
            )
            with urllib.request.urlopen(html_req) as resp:
                html_text = resp.read().decode("utf-8")
                self.assertIn("红果终端", html_text)
                self.assertIn("0.7.1", html_text)
                self.assertIn("Xiaomi Watch S3", html_text)
                self.assertIn("Android 16 (API 36)", html_text)
                self.assertIn("在线 1", html_text)
        finally:
            server.shutdown()
            server.server_close()

    def test_migrates_legacy_db_without_model_column(self) -> None:
        import sqlite3

        legacy_path = os.path.join(self.tmpdir.name, "legacy.sqlite3")
        conn = sqlite3.connect(legacy_path)
        conn.executescript(
            """
            CREATE TABLE devices (
                install_id TEXT PRIMARY KEY,
                first_seen INTEGER NOT NULL,
                last_seen INTEGER NOT NULL,
                first_day TEXT NOT NULL,
                app_version TEXT NOT NULL,
                version_code INTEGER NOT NULL,
                shape TEXT NOT NULL,
                sdk INTEGER NOT NULL,
                abi TEXT NOT NULL
            );
            INSERT INTO devices VALUES ('legacy-dev-1', 1000, 1000, '2026-12-12', '0.7.1', 68, 'rect', 28, 'arm64-v8a');
            """
        )
        conn.commit()
        conn.close()

        migrated = AnalyticsStore(legacy_path)
        try:
            migrated.record_heartbeat("new-dev-2", "0.7.2", 69, "rect", 28, "arm64-v8a", model="CD_Watch_A")
            self.assertEqual(migrated.stats()["activity"]["sample_count"], 0)
            migrated.sample_online()
            s = migrated.stats()
            self.assertEqual(s["activity"]["sample_count"], 1)
            by_model = {m["model"]: m for m in s["models"]}
            self.assertIn("CD_Watch_A", by_model)
            self.assertEqual(by_model["CD_Watch_A"]["devices"], 1)
            self.assertIn("未上报（0.7.1 初版）", by_model)
            self.assertEqual(s["models"][-1]["model"], "未上报（0.7.1 初版）")
        finally:
            migrated.close()

    def test_rejects_malformed_payload(self) -> None:
        with self.assertRaises(ValueError):
            parse_heartbeat_payload(b'{"install_id":"bad","version":"0.7.1"}')

    def test_persistent_cookie_login_and_auth_verify(self) -> None:
        class NoRedirect(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, req, fp, code, msg, headers, newurl):
                return None

        opener = urllib.request.build_opener(NoRedirect)
        auth_mgr = AuthManager(admin_user="ai-reader", admin_password="strong-password")
        server = ThreadingHTTPServer(
            ("127.0.0.1", 0),
            make_handler(self.store, "ai-reader", "strong-password", RateLimiter(), auth_manager=auth_mgr),
        )
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            # Open-redirect guard
            self.assertEqual(sanitize_next_url("https://evil.example/"), "/analytics/")
            self.assertEqual(sanitize_next_url("//evil.example/"), "/analytics/")
            self.assertEqual(sanitize_next_url("/auth/login"), "/analytics/")
            self.assertEqual(sanitize_next_url("/analytics/?days=7"), "/analytics/?days=7")

            # Unauthenticated /auth/verify -> 401
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                opener.open(f"http://127.0.0.1:{port}/auth/verify")
            self.assertEqual(ctx.exception.code, 401)

            # POST /auth/login with remember=1 -> 302 + persistent HttpOnly Secure cookie
            form = b"username=ai-reader&password=strong-password&remember=1&next=%2Fanalytics%2F"
            login_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/auth/login",
                data=form,
                headers={
                    "Content-Type": "application/x-www-form-urlencoded",
                    "X-Forwarded-Proto": "https",
                },
                method="POST",
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                opener.open(login_req)
            self.assertEqual(ctx.exception.code, 302)
            self.assertEqual(ctx.exception.headers["Location"], "/analytics/")
            set_cookie = ctx.exception.headers["Set-Cookie"]
            self.assertIn("hg_admin_session=", set_cookie)
            self.assertIn("HttpOnly", set_cookie)
            self.assertIn("Secure", set_cookie)
            self.assertIn("Max-Age=2592000", set_cookie)
            cookie_pair = set_cookie.split(";", 1)[0]

            # Subsequent /auth/verify with Cookie -> 200
            verify_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/auth/verify",
                headers={"Cookie": cookie_pair},
            )
            with opener.open(verify_req) as resp:
                self.assertEqual(resp.status, 200)
                self.assertEqual(resp.headers["X-Auth-User"], "ai-reader")

            # Re-visiting /auth/login while logged in -> 302 auto-redirect
            auto_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/auth/login?next=%2F",
                headers={"Cookie": cookie_pair},
            )
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                opener.open(auto_req)
            self.assertEqual(ctx.exception.code, 302)
            self.assertEqual(ctx.exception.headers["Location"], "/")

            # Basic Auth still works on /auth/verify
            basic = base64.b64encode(b"ai-reader:strong-password").decode("ascii")
            basic_req = urllib.request.Request(
                f"http://127.0.0.1:{port}/auth/verify",
                headers={"Authorization": f"Basic {basic}"},
            )
            with opener.open(basic_req) as resp:
                self.assertEqual(resp.status, 200)

            # Logout clears cookie
            with self.assertRaises(urllib.error.HTTPError) as ctx:
                opener.open(f"http://127.0.0.1:{port}/auth/logout")
            self.assertEqual(ctx.exception.code, 302)
            self.assertIn("Max-Age=0", ctx.exception.headers["Set-Cookie"])
        finally:
            server.shutdown()
            server.server_close()

    def test_dashboard_renders_heatmap_recommendation_and_filter_links(self) -> None:
        from dashboard_ui import render_dashboard_html

        start = int(dt.datetime(2026, 12, 10, tzinfo=TZ_SHANGHAI).timestamp())
        rows = []
        for day in range(4):
            for slot in range(288):
                hour = slot // 12
                online = {3: 1, 21: 18}.get(hour, 6)
                rows.append((start + day * 86400 + slot * 300, online))
        with self.store._conn:
            self.store._conn.executemany("INSERT INTO online_samples (slot, online) VALUES (?, ?)", rows)
        stats = self.store.stats(days=7, online_minutes=15, now_ts=start + 4 * 86400 + 3600)
        rendered = render_dashboard_html(stats, show_auth_nav=True)
        self.assertIn('id="activity-heatmap"', rendered)
        self.assertIn("推荐低峰更新时段（已达标）", rendered)
        self.assertIn("03:00–04:00", rendered)
        self.assertIn("21:00–22:00", rendered)
        self.assertIn("/analytics/api/stats?days=7&amp;online_minutes=15", rendered)
        self.assertIn('href="/"', rendered)
        self.assertIn('href="/auth/logout"', rendered)


if __name__ == "__main__":
    unittest.main()
