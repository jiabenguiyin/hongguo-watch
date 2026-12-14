#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""
红果终端 0.7.1+ 匿名活跃统计与在线人数 / DAU / MAU 实时面板。

接收随机 install_id、可选的应用专用统计摘要、版本号、机型、屏幕形态、Android SDK 与 ABI，
不采集也不存储任何红果账号、手机号、Cookie、剧名或观看历史。
"""

from __future__ import annotations

import argparse
import base64
import datetime as dt
import hashlib
import hmac
import json
import os
import re
import secrets
import sqlite3
import subprocess
import threading
import time
from collections import deque
from http import HTTPStatus
from http.cookies import SimpleCookie
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import parse_qs, urlparse

if __package__:
    from . import hardware_stats
    from .dashboard_ui import login_page, render_dashboard_html
else:
    import hardware_stats
    from dashboard_ui import login_page, render_dashboard_html

TZ_SHANGHAI = dt.timezone(dt.timedelta(hours=8))
INSTALL_ID_RE = re.compile(r"^[A-Za-z0-9._-]{6,80}$")
DEVICE_ID_RE = re.compile(r"v1:[0-9a-f]{64}")
VERSION_RE = re.compile(r"^[A-Za-z0-9._+-]{1,32}$")
ABI_RE = re.compile(r"^[A-Za-z0-9._-]{0,24}$")
MODEL_MAX_LEN = 64
VALID_SHAPES = {"round", "rect", "unknown"}
MAX_BODY_BYTES = 2048
MAX_FORM_BYTES = 4096
DEFAULT_ONLINE_MINUTES = 5
RATE_LIMIT_WINDOW_SEC = 60.0
RATE_LIMIT_MAX_PER_IP = 60
LOGIN_RATE_LIMIT_WINDOW_SEC = 300.0
LOGIN_RATE_LIMIT_MAX_PER_IP = 12
SESSION_COOKIE_NAME = "hg_admin_session"
SESSION_REMEMBER_TTL_SEC = 30 * 24 * 3600
SESSION_SHORT_TTL_SEC = 24 * 3600
BASIC_CACHE_TTL_SEC = 300.0


def shanghai_day(ts: float) -> str:
    return dt.datetime.fromtimestamp(ts, tz=TZ_SHANGHAI).strftime("%Y-%m-%d")


def shanghai_month_prefix(ts: float) -> str:
    return dt.datetime.fromtimestamp(ts, tz=TZ_SHANGHAI).strftime("%Y-%m")


class RateLimiter:
    def __init__(self, max_hits: int = RATE_LIMIT_MAX_PER_IP, window_sec: float = RATE_LIMIT_WINDOW_SEC) -> None:
        self._max_hits = max_hits
        self._window_sec = window_sec
        self._hits: dict[str, deque[float]] = {}
        self._lock = threading.Lock()

    def allow(self, key: str, now: float | None = None) -> bool:
        ts = time.monotonic() if now is None else now
        cutoff = ts - self._window_sec
        with self._lock:
            bucket = self._hits.setdefault(key, deque())
            while bucket and bucket[0] < cutoff:
                bucket.popleft()
            if len(bucket) >= self._max_hits:
                return False
            bucket.append(ts)
            if len(self._hits) > 4096:
                stale = [k for k, q in self._hits.items() if not q or q[-1] < cutoff]
                for k in stale:
                    del self._hits[k]
            return True


def valid_device_id(value: Any) -> str | None:
    # An invalid optional field must not drop a legacy heartbeat or store arbitrary input.
    return value if isinstance(value, str) and DEVICE_ID_RE.fullmatch(value) else None


class AnalyticsStore:
    SAMPLE_SECONDS = 5 * 60

    def __init__(self, db_path: str) -> None:
        os.makedirs(os.path.dirname(os.path.abspath(db_path)), exist_ok=True)
        self._db_path = db_path
        self._lock = threading.Lock()
        self._conn = sqlite3.connect(db_path, timeout=5, check_same_thread=False)
        try:
            # SQLite can return BUSY immediately if two fresh connections enable WAL together.
            for attempt in range(6):
                try:
                    self._conn.execute("PRAGMA journal_mode=WAL")
                    break
                except sqlite3.OperationalError as exc:
                    if "locked" not in str(exc) or attempt == 5:
                        raise
                    time.sleep(0.02 * (attempt + 1))
            self._conn.execute("PRAGMA synchronous=NORMAL")
            self._init_schema()
            try:
                with self._conn:
                    hardware_stats.init_schema(self._conn)
                self._hardware_ready = True
            except sqlite3.Error:
                self._hardware_ready = False
        except Exception:
            self._conn.close()
            raise

    def _init_schema(self) -> None:
        with self._lock, self._conn:
            self._conn.executescript(
                """
                BEGIN IMMEDIATE;
                CREATE TABLE IF NOT EXISTS devices (
                    install_id TEXT PRIMARY KEY,
                    first_seen INTEGER NOT NULL,
                    last_seen INTEGER NOT NULL,
                    first_day TEXT NOT NULL,
                    app_version TEXT NOT NULL,
                    version_code INTEGER NOT NULL,
                    shape TEXT NOT NULL,
                    sdk INTEGER NOT NULL,
                    abi TEXT NOT NULL,
                    model TEXT NOT NULL DEFAULT ''
                );
                CREATE INDEX IF NOT EXISTS idx_devices_last_seen ON devices(last_seen);
                CREATE INDEX IF NOT EXISTS idx_devices_first_day ON devices(first_day);

                CREATE TABLE IF NOT EXISTS daily_active (
                    day TEXT NOT NULL,
                    install_id TEXT NOT NULL,
                    app_version TEXT NOT NULL,
                    shape TEXT NOT NULL,
                    last_seen INTEGER NOT NULL,
                    PRIMARY KEY (day, install_id)
                );
                CREATE INDEX IF NOT EXISTS idx_daily_active_day ON daily_active(day);

                CREATE TABLE IF NOT EXISTS online_samples (
                    slot INTEGER PRIMARY KEY,
                    online INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS analytics_links (
                    install_id TEXT PRIMARY KEY REFERENCES devices(install_id),
                    analytics_device_id TEXT NOT NULL,
                    conflicted INTEGER NOT NULL DEFAULT 0
                );
                CREATE INDEX IF NOT EXISTS idx_links_device ON analytics_links(analytics_device_id);
                """
            )
            cols = {row[1] for row in self._conn.execute("PRAGMA table_info(devices)").fetchall()}
            if "model" not in cols:
                self._conn.execute("ALTER TABLE devices ADD COLUMN model TEXT NOT NULL DEFAULT ''")
            # Views live on this connection only. Old servers can keep using the original tables.
            self._conn.execute(
                """CREATE TEMP VIEW IF NOT EXISTS resolved_installs AS
                   SELECT d.*, COALESCE(l.analytics_device_id, 'install:' || d.install_id) AS device_key
                   FROM devices d LEFT JOIN analytics_links l USING(install_id)"""
            )
            self._conn.execute(
                """CREATE TEMP VIEW IF NOT EXISTS resolved_devices AS
                   SELECT * FROM (
                       SELECT *, MIN(first_day) OVER (PARTITION BY device_key) AS first_active_day,
                              ROW_NUMBER() OVER (PARTITION BY device_key
                                  ORDER BY last_seen DESC, version_code DESC, install_id DESC) AS rn
                       FROM resolved_installs
                   ) WHERE rn = 1"""
            )

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def sample_online(self, now_ts: float | None = None) -> None:
        """Only store the aggregate. Restarts must not replace samples or backfill outages."""
        with self._lock, self._conn:
            ts = int(time.time() if now_ts is None else now_ts)
            slot = ts - ts % self.SAMPLE_SECONDS
            self._conn.execute(
                """INSERT OR IGNORE INTO online_samples (slot, online)
                   SELECT ?, COUNT(DISTINCT device_key) FROM resolved_installs
                   WHERE last_seen BETWEEN ? AND ?""",
                (slot, ts - self.SAMPLE_SECONDS, ts),
            )
            self._conn.execute("DELETE FROM online_samples WHERE slot <= ?", (slot - 90 * 86400,))

    def run_sampler(self, stop: threading.Event) -> None:
        # A rolling update in an already sampled slot can keep the next regular sample.
        # On a cold start still wait a whole window. Never invent missing samples.
        now = time.time()
        slot = int(now) // self.SAMPLE_SECONDS * self.SAMPLE_SECONDS
        with self._lock:
            recent = self._conn.execute("SELECT 1 FROM online_samples WHERE slot = ?", (slot,)).fetchone()
        deadline = slot + self.SAMPLE_SECONDS * (1 if recent else 2)
        while not stop.wait(max(0.0, deadline - time.time())):
            try:
                self.sample_online()
            except sqlite3.Error as exc:
                print(f"在线采样失败，跳过本次: {exc}", flush=True)
            now = time.time()
            deadline = now - now % self.SAMPLE_SECONDS + self.SAMPLE_SECONDS

    @classmethod
    def _activity(cls, rows: list[tuple[int, int, int]], days: int, start: dt.datetime) -> dict[str, Any]:
        # Each row holds (hour offset from local midnight, sum of concurrent counts, sample count).
        totals = [0] * 24
        samples = [0] * 24
        weekday_totals = [[0] * 24 for _ in range(7)]
        weekday_samples = [[0] * 24 for _ in range(7)]
        today = [None] * 24
        full_hours: dict[int, list[int]] = {}
        for offset, total, count in rows:
            day, hour = divmod(offset, 24)
            weekday = (start.weekday() + day) % 7
            totals[hour] += total
            samples[hour] += count
            weekday_totals[weekday][hour] += total
            weekday_samples[weekday][hour] += count
            if day == days - 1:
                today[hour] = round(total / count, 2)
            elif count == 3600 // cls.SAMPLE_SECONDS:
                full_hours.setdefault(day, []).append(total)

        # Compare identical, fully observed days at every hour, never today's partial traffic.
        complete = [hours for hours in full_hours.values() if len(hours) == 24]
        quiet = peak = quiet_average = peak_average = None
        if len(complete) >= 3:
            counts = [sum(hour) for hour in zip(*complete)]
            if min(counts) != max(counts):
                quiet = counts.index(min(counts))
                peak = counts.index(max(counts))
                divisor = len(complete) * (3600 // cls.SAMPLE_SECONDS)
                quiet_average = round(counts[quiet] / divisor, 2)
                peak_average = round(counts[peak] / divisor, 2)

        def means(values: list[int], sizes: list[int]) -> list[float | None]:
            return [round(v / n, 2) if n else None for v, n in zip(values, sizes)]

        return {
            "interval_minutes": cls.SAMPLE_SECONDS // 60,
            "days": days,
            "complete_days": len(complete),
            "sample_count": sum(samples),
            "by_hour_samples": samples,
            "hourly": means(totals, samples),
            "weekdays": [means(v, n) for v, n in zip(weekday_totals, weekday_samples)],
            "today": today,
            "quiet_hour": quiet,
            "quiet_average": quiet_average,
            "peak_hour": peak,
            "peak_average": peak_average,
        }

    def record_heartbeat(
        self,
        install_id: str,
        version: str,
        version_code: int,
        shape: str,
        sdk: int,
        abi: str,
        model: str = "",
        now_ts: float | None = None,
        analytics_device_id: str | None = None,
        hardware: dict[str, Any] | None = None,
    ) -> None:
        ts = int(time.time() if now_ts is None else now_ts)
        day = shanghai_day(ts)
        clean_model = sanitize_model(model)
        device_id = valid_device_id(analytics_device_id)
        with self._lock, self._conn:
            # Serialize first binding across processes before updating device metadata.
            self._conn.execute("BEGIN IMMEDIATE")
            if device_id:
                binding = self._conn.execute(
                    "SELECT analytics_device_id FROM analytics_links WHERE install_id = ?", (install_id,)
                ).fetchone()
                if binding is not None and binding[0] != device_id:
                    # A restored installation can appear on another device. Keep its history
                    # under the original binding. ':' is forbidden in client install IDs.
                    self._conn.execute(
                        "UPDATE analytics_links SET conflicted = 1 WHERE install_id = ? AND conflicted = 0",
                        (install_id,),
                    )
                    pair = f"{install_id}\0{device_id}".encode("utf-8")
                    install_id = "split:" + hashlib.sha256(pair).hexdigest()
            self._conn.execute(
                """
                INSERT INTO devices (install_id, first_seen, last_seen, first_day, app_version, version_code, shape, sdk, abi, model)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(install_id) DO UPDATE SET
                    first_seen = MIN(devices.first_seen, excluded.first_seen),
                    first_day = MIN(devices.first_day, excluded.first_day),
                    last_seen = MAX(devices.last_seen, excluded.last_seen),
                    app_version = CASE WHEN excluded.last_seen >= last_seen THEN excluded.app_version ELSE app_version END,
                    version_code = CASE WHEN excluded.last_seen >= last_seen THEN excluded.version_code ELSE version_code END,
                    shape = CASE WHEN excluded.last_seen >= last_seen THEN excluded.shape ELSE shape END,
                    sdk = CASE WHEN excluded.last_seen >= last_seen THEN excluded.sdk ELSE sdk END,
                    abi = CASE WHEN excluded.last_seen >= last_seen THEN excluded.abi ELSE abi END,
                    model = CASE WHEN excluded.last_seen >= last_seen AND excluded.model != ''
                                 THEN excluded.model ELSE devices.model END
                """,
                (install_id, ts, ts, day, version, version_code, shape, sdk, abi, clean_model),
            )
            if device_id:
                self._conn.execute(
                    """INSERT INTO analytics_links(install_id, analytics_device_id) VALUES (?, ?)
                       ON CONFLICT(install_id) DO NOTHING""",
                    (install_id, device_id),
                )
            self._conn.execute(
                """
                INSERT INTO daily_active (day, install_id, app_version, shape, last_seen)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(day, install_id) DO UPDATE SET
                    app_version = excluded.app_version,
                    shape = excluded.shape,
                    last_seen = excluded.last_seen
                    WHERE excluded.last_seen >= daily_active.last_seen
                """,
                (day, install_id, version, shape, ts),
            )

        # 原有心跳先提交。可选信息独立写入，不延长原去重事务或使其回滚。
        if self._hardware_ready and hardware:
            values = hardware_stats.normalize(hardware)
            if values:
                try:
                    with self._lock, self._conn:
                        hardware_stats.record(self._conn, install_id, ts, values)
                except sqlite3.Error:
                    pass

    def stats(
        self,
        days: int = 30,
        online_minutes: int = DEFAULT_ONLINE_MINUTES,
        now_ts: float | None = None,
    ) -> dict[str, Any]:
        days = max(1, min(90, int(days)))
        online_minutes = max(1, min(60, int(online_minutes)))
        ts = int(time.time() if now_ts is None else now_ts)
        now_dt = dt.datetime.fromtimestamp(ts, tz=TZ_SHANGHAI)
        today = now_dt.strftime("%Y-%m-%d")
        yesterday = (now_dt - dt.timedelta(days=1)).strftime("%Y-%m-%d")
        month_start = now_dt.strftime("%Y-%m-01")
        day_7_ago = (now_dt - dt.timedelta(days=6)).strftime("%Y-%m-%d")
        day_30_ago = (now_dt - dt.timedelta(days=29)).strftime("%Y-%m-%d")
        first_day = now_dt.replace(hour=0, minute=0, second=0) - dt.timedelta(days=days - 1)
        series_start = first_day.strftime("%Y-%m-%d")
        start_ts = int(first_day.timestamp())
        online_cutoff = ts - online_minutes * 60

        with self._lock, self._conn:
            cur = self._conn.cursor()
            cur.execute("BEGIN")
            hardware = None
            if self._hardware_ready:
                try:
                    hardware = hardware_stats.breakdown(cur, start_ts, ts, days)
                except sqlite3.Error:
                    pass
            online_now = cur.execute(
                "SELECT COUNT(DISTINCT device_key) FROM resolved_installs WHERE last_seen BETWEEN ? AND ?",
                (online_cutoff, ts),
            ).fetchone()[0]
            hourly = cur.execute(
                """SELECT (slot - ?) / 3600 AS hour_offset, SUM(online), COUNT(*)
                   FROM online_samples WHERE slot BETWEEN ? AND ?
                   GROUP BY hour_offset ORDER BY hour_offset""",
                (start_ts, start_ts, ts),
            ).fetchall()
            total_installs = cur.execute("SELECT COUNT(DISTINCT device_key) FROM resolved_installs").fetchone()[0]
            linked, conflicts = cur.execute(
                """SELECT COUNT(*), COUNT(CASE WHEN conflicted = 1 THEN 1 END)
                   FROM analytics_links WHERE install_id NOT LIKE 'split:%'"""
            ).fetchone()
            wau_7d, mau_month, mau_30d = cur.execute(
                """SELECT COUNT(DISTINCT CASE WHEN day >= ? THEN device_key END),
                          COUNT(DISTINCT CASE WHEN day >= ? THEN device_key END),
                          COUNT(DISTINCT CASE WHEN day >= ? THEN device_key END)
                   FROM daily_active JOIN resolved_installs USING(install_id)
                   WHERE day BETWEEN ? AND ?""",
                (day_7_ago, month_start, day_30_ago, min(month_start, day_30_ago), today),
            ).fetchone()

            raw_daily = dict(
                cur.execute(
                    """
                    SELECT day, COUNT(DISTINCT device_key)
                    FROM daily_active JOIN resolved_installs USING(install_id)
                    WHERE day >= ? AND day <= ?
                    GROUP BY day
                    """,
                    (min(series_start, yesterday), today),
                ).fetchall()
            )
            raw_new = dict(
                cur.execute(
                    """
                    SELECT first_active_day, COUNT(*)
                    FROM resolved_devices
                    WHERE first_active_day BETWEEN ? AND ?
                    GROUP BY first_active_day
                    """,
                    (series_start, today),
                ).fetchall()
            )
            versions = [
                {"version": row[0], "devices": row[1]}
                for row in cur.execute(
                    "SELECT app_version, COUNT(*) AS c FROM resolved_devices GROUP BY app_version ORDER BY c DESC, app_version DESC LIMIT 12"
                ).fetchall()
            ]
            shapes = [
                {"shape": row[0], "devices": row[1]}
                for row in cur.execute(
                    "SELECT shape, COUNT(*) AS c FROM resolved_devices GROUP BY shape ORDER BY c DESC, shape"
                ).fetchall()
            ]
            sdks = [
                {"sdk": row[0], "devices": row[1]}
                for row in cur.execute(
                    "SELECT sdk, COUNT(*) AS c FROM resolved_devices GROUP BY sdk ORDER BY c DESC, sdk DESC LIMIT 10"
                ).fetchall()
            ]
            models = [
                {"model": row[0], "devices": row[1], "online": row[2], "unknown": bool(row[3])}
                for row in cur.execute(
                    """
                    SELECT
                        CASE WHEN TRIM(model) = '' THEN '未上报（0.7.1 初版）' ELSE model END AS m,
                        COUNT(*) AS total_c,
                        SUM(CASE WHEN last_seen BETWEEN ? AND ? THEN 1 ELSE 0 END) AS online_c,
                        CASE WHEN TRIM(model) = '' THEN 1 ELSE 0 END AS is_unknown
                    FROM resolved_devices
                    GROUP BY m, is_unknown
                    ORDER BY is_unknown ASC, online_c DESC, total_c DESC, m ASC
                    LIMIT 20
                    """,
                    (online_cutoff, ts),
                ).fetchall()
            ]

        daily_series = []
        for offset in range(days - 1, -1, -1):
            d = (now_dt - dt.timedelta(days=offset)).strftime("%Y-%m-%d")
            daily_series.append(
                {
                    "day": d,
                    "dau": int(raw_daily.get(d, 0)),
                    "new_devices": int(raw_new.get(d, 0)),
                }
            )

        return {
            "generated_at": now_dt.isoformat(),
            "timezone": "UTC+8",
            "online_window_minutes": online_minutes,
            "online_now": online_now,
            "activity": self._activity(hourly, days, first_day),
            "dau_today": raw_daily.get(today, 0),
            "dau_yesterday": raw_daily.get(yesterday, 0),
            "wau_7d": wau_7d,
            "mau_month": mau_month,
            "mau_30d": mau_30d,
            "total_installs": total_installs,
            "new_today": raw_new.get(today, 0),
            "linked_installs": linked,
            "identity_conflicts": conflicts,
            "daily_series": daily_series,
            "versions": versions,
            "shapes": shapes,
            "sdks": sdks,
            "models": models,
            "hardware": hardware,
        }


def sanitize_model(raw: Any) -> str:
    if raw is None:
        return ""
    text = re.sub(r"[\x00-\x1f\x7f\s]+", " ", str(raw)).strip()
    if len(text) > MODEL_MAX_LEN:
        text = text[:MODEL_MAX_LEN].strip()
    return text


def parse_heartbeat_payload(raw: bytes) -> dict[str, Any]:
    if not raw or len(raw) > MAX_BODY_BYTES:
        raise ValueError("invalid body size")
    data = json.loads(raw.decode("utf-8"))
    if not isinstance(data, dict):
        raise ValueError("json body must be an object")
    install_id = str(data.get("install_id", "")).strip()
    if not INSTALL_ID_RE.match(install_id):
        raise ValueError("invalid install_id")
    version = str(data.get("version", "")).strip()
    if not VERSION_RE.match(version):
        raise ValueError("invalid version")
    version_code = data.get("version_code", 0)
    if not isinstance(version_code, int) or version_code < 0 or version_code > 10_000_000:
        raise ValueError("invalid version_code")
    shape = str(data.get("shape", "unknown")).strip().lower()
    if shape not in VALID_SHAPES:
        shape = "unknown"
    sdk = data.get("sdk", 0)
    if not isinstance(sdk, int) or sdk < 0 or sdk > 200:
        sdk = 0
    abi = str(data.get("abi", "")).strip()
    if not ABI_RE.match(abi):
        abi = ""
    model = sanitize_model(data.get("model", ""))
    return {
        "install_id": install_id,
        "analytics_device_id": valid_device_id(data.get("analytics_device_id")),
        "version": version,
        "version_code": version_code,
        "shape": shape,
        "sdk": sdk,
        "abi": abi,
        "model": model,
        "hardware": data.get("hardware") if isinstance(data.get("hardware"), dict) else None,
    }


def sanitize_next_url(raw: str | None, default: str = "/analytics/") -> str:
    if not raw:
        return default
    candidate = raw.strip()
    if not candidate.startswith("/") or candidate.startswith("//"):
        return default
    if any(ch in candidate for ch in ("\r", "\n", "\x00", "\\")):
        return default
    parsed = urlparse(candidate)
    if parsed.scheme or parsed.netloc:
        return default
    if parsed.path.startswith("/auth/"):
        return default
    return candidate


def load_or_create_session_secret(secret_path: str | None) -> bytes:
    if not secret_path:
        return secrets.token_bytes(32)
    parent = os.path.dirname(os.path.abspath(secret_path))
    os.makedirs(parent, exist_ok=True)
    if os.path.isfile(secret_path):
        with open(secret_path, "rb") as f:
            existing = f.read().strip()
        if len(existing) >= 32:
            return existing
    fresh = secrets.token_bytes(32)
    fd = os.open(secret_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        os.write(fd, fresh)
    finally:
        os.close(fd)
    return fresh


class AuthManager:
    """持久化 Cookie 自动登录 + 兼容原有 htpasswd / Basic Auth。"""

    def __init__(
        self,
        *,
        htpasswd_file: str = "",
        admin_user: str = "",
        admin_password: str = "",
        secret: bytes | None = None,
    ) -> None:
        self._htpasswd_file = htpasswd_file.strip()
        self._admin_user = admin_user
        self._admin_password = admin_password
        self._secret = secret if secret and len(secret) >= 16 else secrets.token_bytes(32)
        self._basic_cache: dict[tuple[int, str], float] = {}
        self._cache_lock = threading.Lock()

    def is_configured(self) -> bool:
        return bool(self._htpasswd_file or self._admin_password)

    def verify_credentials(self, username: str, password: str) -> bool:
        user = username.strip()
        if not user or not password or ":" in user or len(user) > 128 or len(password) > 256:
            return False
        if self._htpasswd_file:
            return self._verify_htpasswd(user, password)
        if not self._admin_password:
            return False
        return hmac.compare_digest(user, self._admin_user) and hmac.compare_digest(password, self._admin_password)

    def _verify_htpasswd(self, username: str, password: str) -> bool:
        try:
            mtime_ns = os.stat(self._htpasswd_file).st_mtime_ns
        except OSError:
            return False
        digest = hashlib.sha256(f"{username}\x00{password}".encode("utf-8")).hexdigest()
        cache_key = (mtime_ns, digest)
        now = time.monotonic()
        with self._cache_lock:
            exp = self._basic_cache.get(cache_key)
            if exp is not None and exp > now:
                return True
        try:
            proc = subprocess.run(
                ["htpasswd", "-vi", self._htpasswd_file, username],
                input=f"{password}\n".encode("utf-8"),
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=5,
                check=False,
            )
            ok = proc.returncode == 0
        except (OSError, subprocess.SubprocessError):
            ok = False
        if ok:
            with self._cache_lock:
                if len(self._basic_cache) > 128:
                    self._basic_cache = {k: v for k, v in self._basic_cache.items() if v > now}
                self._basic_cache[cache_key] = now + BASIC_CACHE_TTL_SEC
        return ok

    def issue_session_token(self, username: str, remember: bool = True, now_ts: float | None = None) -> tuple[str, int]:
        ts = int(time.time() if now_ts is None else now_ts)
        ttl = SESSION_REMEMBER_TTL_SEC if remember else SESSION_SHORT_TTL_SEC
        payload_obj = {"u": username, "exp": ts + ttl, "r": 1 if remember else 0}
        payload_b64 = base64.urlsafe_b64encode(
            json.dumps(payload_obj, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
        ).decode("ascii").rstrip("=")
        sig = hmac.new(self._secret, payload_b64.encode("ascii"), hashlib.sha256).digest()
        sig_b64 = base64.urlsafe_b64encode(sig).decode("ascii").rstrip("=")
        return f"{payload_b64}.{sig_b64}", ttl

    def verify_session_token(self, token: str, now_ts: float | None = None) -> str | None:
        if not token or "." not in token:
            return None
        parts = token.split(".", 1)
        if len(parts) != 2:
            return None
        payload_b64, sig_b64 = parts
        expected_sig = hmac.new(self._secret, payload_b64.encode("ascii"), hashlib.sha256).digest()
        expected_b64 = base64.urlsafe_b64encode(expected_sig).decode("ascii").rstrip("=")
        if not hmac.compare_digest(sig_b64, expected_b64):
            return None
        try:
            padded = payload_b64 + "=" * (-len(payload_b64) % 4)
            data = json.loads(base64.urlsafe_b64decode(padded.encode("ascii")).decode("utf-8"))
        except Exception:
            return None
        if not isinstance(data, dict):
            return None
        user = str(data.get("u", "")).strip()
        exp = data.get("exp", 0)
        ts = int(time.time() if now_ts is None else now_ts)
        if not user or not isinstance(exp, int) or exp <= ts:
            return None
        return user

    def authenticate_headers(self, headers: Any, now_ts: float | None = None) -> str | None:
        cookie_raw = headers.get("Cookie", "")
        if cookie_raw:
            jar = SimpleCookie()
            try:
                jar.load(cookie_raw)
            except Exception:
                jar = SimpleCookie()
            morsel = jar.get(SESSION_COOKIE_NAME)
            if morsel is not None:
                user = self.verify_session_token(morsel.value, now_ts=now_ts)
                if user:
                    return user
        auth_header = headers.get("Authorization", "")
        if auth_header.startswith("Basic "):
            try:
                decoded = base64.b64decode(auth_header[6:].strip()).decode("utf-8")
            except Exception:
                return None
            if ":" in decoded:
                username, password = decoded.split(":", 1)
                if self.verify_credentials(username, password):
                    return username.strip()
        return None


def render_login_html(next_url: str, error_message: str = "") -> str:
    return login_page(sanitize_next_url(next_url), error_message)


def make_handler(
    store: AnalyticsStore,
    admin_user: str,
    admin_password: str,
    limiter: RateLimiter,
    trust_proxy_auth: bool = False,
    auth_manager: AuthManager | None = None,
    login_limiter: RateLimiter | None = None,
) -> type[BaseHTTPRequestHandler]:
    auth = auth_manager or AuthManager(admin_user=admin_user, admin_password=admin_password)
    auth_rate_limiter = login_limiter or RateLimiter(
        max_hits=LOGIN_RATE_LIMIT_MAX_PER_IP,
        window_sec=LOGIN_RATE_LIMIT_WINDOW_SEC,
    )
    show_auth_nav = auth.is_configured()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:
            return

        def _send_json(self, status: int, payload: dict[str, Any]) -> None:
            raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(raw)

        def _send_html(self, status: int, body: str, extra_headers: list[tuple[str, str]] | None = None) -> None:
            raw = body.encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            for k, v in extra_headers or ():
                self.send_header(k, v)
            self.end_headers()
            self.wfile.write(raw)

        def _send_redirect(self, location: str, extra_headers: list[tuple[str, str]] | None = None) -> None:
            self.send_response(HTTPStatus.FOUND)
            self.send_header("Location", location)
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", "0")
            for k, v in extra_headers or ():
                self.send_header(k, v)
            self.end_headers()

        def _cookie_flags(self) -> str:
            proto = self.headers.get("X-Forwarded-Proto", "").lower()
            secure = "; Secure" if proto == "https" else ""
            return f"Path=/; HttpOnly; SameSite=Lax{secure}"

        def _require_admin(self) -> bool:
            if trust_proxy_auth:
                return True
            if auth.authenticate_headers(self.headers):
                return True
            self.send_response(HTTPStatus.UNAUTHORIZED)
            self.send_header("WWW-Authenticate", 'Basic realm="HongguoWatch Analytics"')
            self.send_header("Content-Length", "0")
            self.end_headers()
            return False

        def do_GET(self) -> None:
            parsed = urlparse(self.path)
            if parsed.path == "/health":
                self._send_json(HTTPStatus.OK, {"ok": True, "service": "hongguo-watch-analytics"})
                return
            if parsed.path == "/auth/verify":
                user = auth.authenticate_headers(self.headers)
                if user:
                    self.send_response(HTTPStatus.OK)
                    self.send_header("X-Auth-User", user)
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                else:
                    self.send_response(HTTPStatus.UNAUTHORIZED)
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                return
            if parsed.path == "/auth/login":
                qs = parse_qs(parsed.query)
                next_url = sanitize_next_url(qs.get("next", [""])[0])
                if auth.authenticate_headers(self.headers):
                    self._send_redirect(next_url)
                    return
                self._send_html(HTTPStatus.OK, render_login_html(next_url))
                return
            if parsed.path == "/auth/logout":
                clear_cookie = f"{SESSION_COOKIE_NAME}=; {self._cookie_flags()}; Max-Age=0"
                self._send_redirect("/auth/login", [("Set-Cookie", clear_cookie)])
                return
            if parsed.path in ("/", "/api/stats"):
                if not self._require_admin():
                    return
                qs = parse_qs(parsed.query)
                try:
                    days = int(qs.get("days", ["30"])[0])
                    online_minutes = int(qs.get("online_minutes", [str(DEFAULT_ONLINE_MINUTES)])[0])
                except ValueError:
                    self._send_json(HTTPStatus.BAD_REQUEST, {"code": 400, "error": "invalid query"})
                    return
                try:
                    data = store.stats(days=days, online_minutes=online_minutes)
                except sqlite3.Error:
                    self._send_json(HTTPStatus.SERVICE_UNAVAILABLE, {"code": 503, "error": "storage unavailable"})
                    return
                if parsed.path == "/api/stats":
                    self._send_json(HTTPStatus.OK, data)
                    return
                self._send_html(HTTPStatus.OK, render_dashboard_html(data, show_auth_nav=show_auth_nav))
                return
            self._send_json(HTTPStatus.NOT_FOUND, {"code": 404, "error": "not found"})

        def do_POST(self) -> None:
            parsed = urlparse(self.path)
            client_ip = self.headers.get("X-Real-IP") or self.client_address[0]
            if parsed.path == "/auth/logout":
                clear_cookie = f"{SESSION_COOKIE_NAME}=; {self._cookie_flags()}; Max-Age=0"
                self._send_redirect("/auth/login", [("Set-Cookie", clear_cookie)])
                return
            if parsed.path == "/auth/login":
                if not auth_rate_limiter.allow(client_ip):
                    self._send_html(
                        HTTPStatus.TOO_MANY_REQUESTS,
                        render_login_html("/analytics/", "登录尝试过于频繁，请 5 分钟后再试"),
                    )
                    return
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                except ValueError:
                    self._send_html(HTTPStatus.BAD_REQUEST, render_login_html("/analytics/", "请求格式错误"))
                    return
                if length <= 0 or length > MAX_FORM_BYTES:
                    self._send_html(HTTPStatus.BAD_REQUEST, render_login_html("/analytics/", "请求体异常"))
                    return
                raw_form = self.rfile.read(length).decode("utf-8", errors="replace")
                form = parse_qs(raw_form, keep_blank_values=True)
                username = form.get("username", [""])[0].strip()
                password = form.get("password", [""])[0]
                remember = form.get("remember", [""])[0] in ("1", "true", "on", "yes")
                next_url = sanitize_next_url(form.get("next", [""])[0])
                if not auth.verify_credentials(username, password):
                    self._send_html(
                        HTTPStatus.UNAUTHORIZED,
                        render_login_html(next_url, "账号或密码错误，请重试"),
                    )
                    return
                token, ttl = auth.issue_session_token(username, remember=remember)
                cookie_parts = [f"{SESSION_COOKIE_NAME}={token}", self._cookie_flags()]
                if remember:
                    cookie_parts.append(f"Max-Age={ttl}")
                self._send_redirect(next_url, [("Set-Cookie", "; ".join(cookie_parts))])
                return
            if parsed.path != "/terminal/heartbeat":
                self._send_json(HTTPStatus.NOT_FOUND, {"code": 404, "error": "not found"})
                return
            if not limiter.allow(client_ip):
                self._send_json(HTTPStatus.TOO_MANY_REQUESTS, {"code": 429, "error": "rate limited"})
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                self._send_json(HTTPStatus.BAD_REQUEST, {"code": 400, "error": "bad content-length"})
                return
            if length <= 0 or length > MAX_BODY_BYTES:
                self._send_json(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, {"code": 413, "error": "payload too large"})
                return
            raw = self.rfile.read(length)
            try:
                hb = parse_heartbeat_payload(raw)
            except (ValueError, UnicodeDecodeError, json.JSONDecodeError):
                self._send_json(HTTPStatus.BAD_REQUEST, {"code": 400, "error": "invalid payload"})
                return
            try:
                store.record_heartbeat(**hb)
            except sqlite3.Error:
                self._send_json(HTTPStatus.SERVICE_UNAVAILABLE, {"code": 503, "error": "storage unavailable"})
                return
            self._send_json(HTTPStatus.OK, {"code": 200, "ok": True})

    return Handler


def main() -> None:
    parser = argparse.ArgumentParser(description="HongguoWatch anonymous analytics & DAU/MAU dashboard")
    parser.add_argument("--database", default="./analytics.sqlite3", help="SQLite database path")
    parser.add_argument("--listen", default="127.0.0.1", help="Bind address")
    parser.add_argument("--port", type=int, default=18770, help="Listen port")
    parser.add_argument("--admin-user", default=os.environ.get("ANALYTICS_USER", "admin"))
    parser.add_argument("--admin-password", default=os.environ.get("ANALYTICS_PASSWORD", ""))
    parser.add_argument(
        "--htpasswd-file",
        default=os.environ.get("ANALYTICS_HTPASSWD", ""),
        help="Optional Apache htpasswd file for /auth/verify and persistent cookie login (/auth/login)",
    )
    parser.add_argument(
        "--session-secret-file",
        default="",
        help="Optional path to persist session HMAC secret (defaults to .session_secret next to database)",
    )
    parser.add_argument(
        "--trust-proxy-auth",
        action="store_true",
        help="Trust local reverse-proxy auth_request / Basic Auth (only allowed when --listen is 127.0.0.1 or ::1)",
    )
    args = parser.parse_args()
    if args.trust_proxy_auth:
        if args.listen not in ("127.0.0.1", "::1"):
            raise SystemExit("--trust-proxy-auth 仅允许配合 --listen 127.0.0.1 或 ::1 使用")
    elif not args.admin_password and not args.htpasswd_file:
        raise SystemExit("请通过 --admin-password / --htpasswd-file 或环境变量设置认证")

    secret_path = args.session_secret_file or os.path.join(
        os.path.dirname(os.path.abspath(args.database)), ".session_secret"
    )
    auth_manager = AuthManager(
        htpasswd_file=args.htpasswd_file,
        admin_user=args.admin_user,
        admin_password=args.admin_password,
        secret=load_or_create_session_secret(secret_path),
    )
    store = AnalyticsStore(args.database)
    server = ThreadingHTTPServer(
        (args.listen, args.port),
        make_handler(
            store,
            args.admin_user,
            args.admin_password,
            RateLimiter(),
            trust_proxy_auth=args.trust_proxy_auth,
            auth_manager=auth_manager,
        ),
    )
    print(f"HongguoWatch Analytics listening on http://{args.listen}:{args.port} (db={args.database})")
    stop = threading.Event()
    sampler = threading.Thread(target=store.run_sampler, args=(stop,), name="online-sampler", daemon=True)
    sampler.start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        stop.set()
        sampler.join()
        server.server_close()
        store.close()


if __name__ == "__main__":
    main()
