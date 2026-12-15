# SPDX-License-Identifier: GPL-3.0-only
import datetime as dt
import hashlib
import json
import sqlite3
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from http.server import ThreadingHTTPServer
from pathlib import Path

from app import AnalyticsStore, RateLimiter, make_handler, parse_heartbeat_payload


DEVICE_A = "v1:" + hashlib.sha256(b"fixture-a").hexdigest()
DEVICE_B = "v1:" + hashlib.sha256(b"fixture-b").hexdigest()
# 2027-01-01 00:00:00 UTC+8, still December in UTC.
MIDNIGHT = int(dt.datetime(2026, 12, 31, 16, tzinfo=dt.timezone.utc).timestamp())


def heartbeat(store, install, second, device=None, **overrides):
    payload = dict(install_id=install, version="0.7.3", version_code=70,
                   shape="round", sdk=30, abi="arm64-v8a", model="Watch A")
    if device is not None:
        payload["analytics_device_id"] = device
    payload.update(overrides)
    parsed = parse_heartbeat_payload(json.dumps(payload).encode())
    store.record_heartbeat(**parsed, now_ts=MIDNIGHT + second)


class DeviceIdentityTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.path = str(Path(folder.name) / "analytics.sqlite3")

    def test_upgrade_reconciles_both_old_installations_and_preserves_raw_rows(self):
        with closing(AnalyticsStore(self.path)) as store:
            heartbeat(store, "legacy-one", -86401, version="0.7.1", version_code=68)
            heartbeat(store, "legacy-one", -2, version="0.7.1", version_code=68)
            heartbeat(store, "legacy-two", -1, version="0.7.2", version_code=69)
            before = store.stats(days=2, now_ts=MIDNIGHT)
            self.assertEqual((before["dau_yesterday"], before["mau_month"]), (2, 0))
            heartbeat(store, "legacy-one", 0, DEVICE_A)
            heartbeat(store, "legacy-two", 1, DEVICE_A)
            heartbeat(store, "reinstalled", 2, DEVICE_A)
            heartbeat(store, "reinstalled", 3, DEVICE_A)
            heartbeat(store, "separate-id", 4, DEVICE_B)
            store.sample_online(MIDNIGHT + 5)

        with closing(AnalyticsStore(self.path)) as store:
            stats = store.stats(days=3, now_ts=MIDNIGHT + 5)
            for key in ("total_installs", "online_now", "dau_today", "wau_7d", "mau_month", "mau_30d"):
                self.assertEqual(stats[key], 2, key)
            self.assertEqual(stats["new_today"], 1)
            self.assertEqual(stats["dau_yesterday"], 1)
            self.assertEqual(stats["daily_series"], [
                {"day": "2026-12-30", "dau": 1, "new_devices": 1},
                {"day": "2026-12-31", "dau": 1, "new_devices": 0},
                {"day": "2027-01-01", "dau": 2, "new_devices": 1},
            ])
            self.assertEqual(stats["activity"]["today"][0], 2)
            for identifier in (DEVICE_A, DEVICE_B, "legacy-one", "legacy-two", "reinstalled", "separate-id"):
                self.assertNotIn(identifier, json.dumps(stats))
        with closing(sqlite3.connect(self.path)) as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM devices").fetchone()[0], 4)
            self.assertEqual(db.execute("SELECT COUNT(*) FROM daily_active").fetchone()[0], 7)

    def test_calendar_month_and_rolling_windows_use_local_dates(self):
        with closing(AnalyticsStore(self.path)) as store:
            heartbeat(store, "today-1", 0, DEVICE_A)
            heartbeat(store, "today-2", 1, DEVICE_A)
            heartbeat(store, "week-1", -6 * 86400, DEVICE_B)
            heartbeat(store, "week-2", -7 * 86400, DEVICE_B)
            heartbeat(store, "last-30", -29 * 86400)
            heartbeat(store, "outside-30", -30 * 86400)
            stats = store.stats(days=1, now_ts=MIDNIGHT + 1)
            self.assertEqual(stats["mau_month"], 1)
            self.assertEqual(stats["wau_7d"], 2)
            self.assertEqual(stats["mau_30d"], 3)
            self.assertEqual(stats["total_installs"], 4)

    def test_latest_installation_drives_distributions_and_missing_id_keeps_link(self):
        with closing(AnalyticsStore(self.path)) as store:
            heartbeat(store, "install-old", -20, DEVICE_A, model="Old", sdk=27)
            heartbeat(store, "install-new", -5, DEVICE_A)
            heartbeat(store, "install-new", 0, version="0.7.2", version_code=69,
                      shape="rect", sdk=34, model="Latest")
            stats = store.stats(now_ts=MIDNIGHT)
            self.assertEqual(stats["versions"], [{"version": "0.7.2", "devices": 1}])
            self.assertEqual(stats["shapes"], [{"shape": "rect", "devices": 1}])
            self.assertEqual(stats["sdks"], [{"sdk": 34, "devices": 1}])
            self.assertEqual(stats["models"], [
                {"model": "Latest", "devices": 1, "online": 1, "unknown": False}
            ])
            self.assertEqual(stats["identity_conflicts"], 0)

    def test_invalid_ids_never_group_unrelated_installations(self):
        invalid = [None, "", "0123456789abcdef", "v1:" + "f" * 63, "v1:" + "X" * 64,
                   "v2:" + "a" * 64, 123, [], {}]
        with closing(AnalyticsStore(self.path)) as store:
            for index, value in enumerate(invalid):
                for suffix in ("a", "b"):
                    heartbeat(store, f"invalid-{index}-{suffix}", 0, analytics_device_id=value)
            stats = store.stats(now_ts=MIDNIGHT)
            self.assertEqual(stats["dau_today"], 2 * len(invalid))
            self.assertEqual(stats["identity_conflicts"], 0)

    def test_restored_install_keeps_both_histories_and_never_overwrites_original_device(self):
        with closing(AnalyticsStore(self.path)) as store:
            heartbeat(store, "install-1", -86400, DEVICE_A)
            heartbeat(store, "install-1", 1, DEVICE_A, version="0.7.2", version_code=69)
            heartbeat(store, "install-1", 3, DEVICE_B, model="Watch B", shape="rect")
            heartbeat(store, "install-1", 4, DEVICE_B, model="Watch B", shape="rect")
            stats = store.stats(now_ts=MIDNIGHT + 4)
            for key in ("total_installs", "dau_today", "online_now", "wau_7d", "mau_month", "mau_30d"):
                self.assertEqual(stats[key], 2, key)
            self.assertEqual(stats["dau_yesterday"], 1)
            self.assertEqual(stats["new_today"], 1)
            self.assertEqual(stats["linked_installs"], 1)
            self.assertEqual(stats["identity_conflicts"], 1)
            self.assertEqual({m["model"] for m in stats["models"]}, {"Watch A", "Watch B"})
            self.assertEqual({v["version"] for v in stats["versions"]}, {"0.7.2", "0.7.3"})
            self.assertEqual({v["shape"] for v in stats["shapes"]}, {"round", "rect"})
            self.assertEqual(store._conn.execute(
                """SELECT model, last_seen, analytics_device_id FROM devices JOIN analytics_links
                   USING(install_id) WHERE install_id='install-1'"""
            ).fetchone(), ("Watch A", MIDNIGHT + 1, DEVICE_A))
            self.assertNotIn("split:", json.dumps(stats))
            self.assertNotIn(DEVICE_B, json.dumps(stats))
        with closing(AnalyticsStore(self.path)) as store:
            heartbeat(store, "install-1", 305, DEVICE_B, model="Watch B")
            stats = store.stats(now_ts=MIDNIGHT + 305)
            self.assertEqual(stats["online_now"], 1)
            heartbeat(store, "install-3", 306, DEVICE_B, model="Watch B")
            heartbeat(store, "install-1", 307, DEVICE_A)
            stats = store.stats(now_ts=MIDNIGHT + 307)
            self.assertEqual(stats["dau_today"], 2)
            self.assertEqual(stats["linked_installs"], 2)
            self.assertEqual(stats["identity_conflicts"], 1)
            self.assertEqual(store._conn.execute("SELECT COUNT(*) FROM devices").fetchone()[0], 3)

    def test_conflict_is_atomic_and_reserved_storage_key_is_not_client_input(self):
        with self.assertRaises(ValueError):
            parse_heartbeat_payload(b'{"install_id":"split:abcdef","version":"0.7.3"}')
        with closing(AnalyticsStore(self.path)) as store:
            heartbeat(store, "original", 1, DEVICE_A)
            store._conn.execute("""CREATE TEMP TRIGGER fail_day BEFORE INSERT ON daily_active
                                    BEGIN SELECT RAISE(ABORT, 'test'); END""")
            with self.assertRaises(sqlite3.IntegrityError):
                heartbeat(store, "original", 2, DEVICE_B, model="Watch B")
            stats = store.stats(now_ts=MIDNIGHT + 2)
            self.assertEqual(stats["identity_conflicts"], 0)
            self.assertEqual(stats["total_installs"], 1)
            self.assertEqual(stats["models"][0]["model"], "Watch A")

    def test_concurrent_legacy_migration_and_conflicting_first_heartbeats(self):
        with closing(sqlite3.connect(self.path)) as db:
            db.executescript("""
                PRAGMA journal_mode=WAL;
                CREATE TABLE devices (
                    install_id TEXT PRIMARY KEY, first_seen INTEGER, last_seen INTEGER,
                    first_day TEXT, app_version TEXT, version_code INTEGER, shape TEXT,
                    sdk INTEGER, abi TEXT
                );
                INSERT INTO devices VALUES
                    ('legacy-watch', 1, 1, '1970-01-01', '0.7.1', 68, 'rect', 28, 'arm64-v8a');
            """)
        barrier = threading.Barrier(4, timeout=10)

        def migrate_and_record(index):
            barrier.wait()
            with closing(AnalyticsStore(self.path)) as store:
                heartbeat(store, "legacy-watch", index, (DEVICE_A, DEVICE_B)[index % 2])

        with ThreadPoolExecutor(max_workers=4) as pool:
            list(pool.map(migrate_and_record, range(4)))
        with closing(AnalyticsStore(self.path)) as store:
            heartbeat(store, "install-a", 4, DEVICE_A)
            heartbeat(store, "install-b", 5, DEVICE_B)
            stats = store.stats(now_ts=MIDNIGHT + 5)
            self.assertEqual(stats["identity_conflicts"], 1)
            self.assertEqual(stats["dau_today"], 2)
            self.assertEqual(stats["new_today"], 1)
            self.assertEqual(stats["total_installs"], 2)

    def test_http_upgrade_and_failed_write_rolls_back_install_and_link(self):
        with closing(AnalyticsStore(self.path)) as store:
            handler = make_handler(store, "test", "unused", RateLimiter())
            with ThreadingHTTPServer(("127.0.0.1", 0), handler) as http:
                thread = threading.Thread(target=http.serve_forever, daemon=True)
                thread.start()
                url = f"http://127.0.0.1:{http.server_port}/terminal/heartbeat"

                def post(install, version, **extra):
                    payload = dict(install_id=install, version=version, **extra)
                    with urllib.request.urlopen(url, data=json.dumps(payload).encode(), timeout=3) as response:
                        self.assertEqual(json.load(response), {"code": 200, "ok": True})

                try:
                    post("install-one", "0.7.1")
                    post("install-two", "0.7.2")
                    self.assertEqual(store.stats()["total_installs"], 2)
                    for install in ("install-one", "install-two", "install-three"):
                        post(install, "0.7.3", analytics_device_id=DEVICE_A)
                    self.assertEqual(store.stats()["total_installs"], 1)
                    store._conn.execute("""CREATE TEMP TRIGGER fail_write BEFORE INSERT ON daily_active
                                          BEGIN SELECT RAISE(ABORT, 'test'); END""")
                    with self.assertRaises(urllib.error.HTTPError) as ctx:
                        post("install-failed", "0.7.3", analytics_device_id=DEVICE_B)
                    self.assertEqual(ctx.exception.code, 503)
                    ctx.exception.close()
                    self.assertEqual(store.stats()["linked_installs"], 3)
                    self.assertEqual(store.stats()["total_installs"], 1)
                    store._conn.execute("DROP TRIGGER fail_write")
                    post("install-failed", "0.7.3", analytics_device_id=DEVICE_B)
                    self.assertEqual(store.stats()["total_installs"], 2)
                finally:
                    http.shutdown()
                    thread.join(3)


if __name__ == "__main__":
    unittest.main()
