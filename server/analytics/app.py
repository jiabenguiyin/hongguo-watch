#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""
红果终端 0.7.1+ 匿名活跃统计与在线人数 / DAU / MAU 实时面板。

仅接收匿名随机 install_id、版本号、屏幕形态（round/rect）、Android SDK 与 ABI，
不采集也不存储任何红果账号、手机号、Cookie、剧名或观看历史。
"""

from __future__ import annotations

import argparse
import base64
import datetime as dt
import hashlib
import hmac
import html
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

TZ_SHANGHAI = dt.timezone(dt.timedelta(hours=8))
INSTALL_ID_RE = re.compile(r"^[A-Za-z0-9._-]{6,80}$")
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


class AnalyticsStore:
    def __init__(self, db_path: str) -> None:
        os.makedirs(os.path.dirname(os.path.abspath(db_path)), exist_ok=True)
        self._db_path = db_path
        self._lock = threading.Lock()
        self._conn = sqlite3.connect(db_path, check_same_thread=False)
        self._conn.execute("PRAGMA journal_mode=WAL")
        self._conn.execute("PRAGMA synchronous=NORMAL")
        self._init_schema()

    def _init_schema(self) -> None:
        with self._lock, self._conn:
            self._conn.executescript(
                """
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
                """
            )
            cols = {row[1] for row in self._conn.execute("PRAGMA table_info(devices)").fetchall()}
            if "model" not in cols:
                self._conn.execute("ALTER TABLE devices ADD COLUMN model TEXT NOT NULL DEFAULT ''")

    def close(self) -> None:
        with self._lock:
            self._conn.close()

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
    ) -> None:
        ts = int(time.time() if now_ts is None else now_ts)
        day = shanghai_day(ts)
        clean_model = sanitize_model(model)
        with self._lock, self._conn:
            self._conn.execute(
                """
                INSERT INTO devices (install_id, first_seen, last_seen, first_day, app_version, version_code, shape, sdk, abi, model)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(install_id) DO UPDATE SET
                    last_seen = MAX(devices.last_seen, excluded.last_seen),
                    app_version = excluded.app_version,
                    version_code = excluded.version_code,
                    shape = excluded.shape,
                    sdk = excluded.sdk,
                    abi = excluded.abi,
                    model = CASE WHEN excluded.model != '' THEN excluded.model ELSE devices.model END
                """,
                (install_id, ts, ts, day, version, version_code, shape, sdk, abi, clean_model),
            )
            self._conn.execute(
                """
                INSERT INTO daily_active (day, install_id, app_version, shape, last_seen)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(day, install_id) DO UPDATE SET
                    app_version = excluded.app_version,
                    shape = excluded.shape,
                    last_seen = MAX(daily_active.last_seen, excluded.last_seen)
                """,
                (day, install_id, version, shape, ts),
            )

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
        month_prefix = now_dt.strftime("%Y-%m")
        day_7_ago = (now_dt - dt.timedelta(days=6)).strftime("%Y-%m-%d")
        day_30_ago = (now_dt - dt.timedelta(days=29)).strftime("%Y-%m-%d")
        series_start = (now_dt - dt.timedelta(days=days - 1)).strftime("%Y-%m-%d")
        online_cutoff = ts - online_minutes * 60

        with self._lock:
            cur = self._conn.cursor()
            online_now = cur.execute(
                "SELECT COUNT(*) FROM devices WHERE last_seen >= ?", (online_cutoff,)
            ).fetchone()[0]
            total_installs = cur.execute("SELECT COUNT(*) FROM devices").fetchone()[0]
            new_today = cur.execute(
                "SELECT COUNT(*) FROM devices WHERE first_day = ?", (today,)
            ).fetchone()[0]
            dau_today = cur.execute(
                "SELECT COUNT(DISTINCT install_id) FROM daily_active WHERE day = ?", (today,)
            ).fetchone()[0]
            dau_yesterday = cur.execute(
                "SELECT COUNT(DISTINCT install_id) FROM daily_active WHERE day = ?", (yesterday,)
            ).fetchone()[0]
            wau_7d = cur.execute(
                "SELECT COUNT(DISTINCT install_id) FROM daily_active WHERE day >= ? AND day <= ?",
                (day_7_ago, today),
            ).fetchone()[0]
            mau_month = cur.execute(
                "SELECT COUNT(DISTINCT install_id) FROM daily_active WHERE day LIKE ?",
                (f"{month_prefix}-%",),
            ).fetchone()[0]
            mau_30d = cur.execute(
                "SELECT COUNT(DISTINCT install_id) FROM daily_active WHERE day >= ? AND day <= ?",
                (day_30_ago, today),
            ).fetchone()[0]

            raw_daily = dict(
                cur.execute(
                    """
                    SELECT day, COUNT(DISTINCT install_id)
                    FROM daily_active
                    WHERE day >= ? AND day <= ?
                    GROUP BY day
                    """,
                    (series_start, today),
                ).fetchall()
            )
            raw_new = dict(
                cur.execute(
                    """
                    SELECT first_day, COUNT(*)
                    FROM devices
                    WHERE first_day >= ? AND first_day <= ?
                    GROUP BY first_day
                    """,
                    (series_start, today),
                ).fetchall()
            )
            versions = [
                {"version": row[0], "devices": row[1]}
                for row in cur.execute(
                    "SELECT app_version, COUNT(*) AS c FROM devices GROUP BY app_version ORDER BY c DESC, app_version DESC LIMIT 12"
                ).fetchall()
            ]
            shapes = [
                {"shape": row[0], "devices": row[1]}
                for row in cur.execute(
                    "SELECT shape, COUNT(*) AS c FROM devices GROUP BY shape ORDER BY c DESC"
                ).fetchall()
            ]
            sdks = [
                {"sdk": row[0], "devices": row[1]}
                for row in cur.execute(
                    "SELECT sdk, COUNT(*) AS c FROM devices GROUP BY sdk ORDER BY c DESC, sdk DESC LIMIT 10"
                ).fetchall()
            ]
            models = [
                {"model": row[0], "devices": row[1], "online": row[2], "unknown": bool(row[3])}
                for row in cur.execute(
                    """
                    SELECT
                        CASE WHEN TRIM(model) = '' THEN '未上报（0.7.1 初版）' ELSE model END AS m,
                        COUNT(*) AS total_c,
                        SUM(CASE WHEN last_seen >= ? THEN 1 ELSE 0 END) AS online_c,
                        CASE WHEN TRIM(model) = '' THEN 1 ELSE 0 END AS is_unknown
                    FROM devices
                    GROUP BY m, is_unknown
                    ORDER BY is_unknown ASC, online_c DESC, total_c DESC, m ASC
                    LIMIT 20
                    """,
                    (online_cutoff,),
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
            "dau_today": dau_today,
            "dau_yesterday": dau_yesterday,
            "wau_7d": wau_7d,
            "mau_month": mau_month,
            "mau_30d": mau_30d,
            "total_installs": total_installs,
            "new_today": new_today,
            "daily_series": daily_series,
            "versions": versions,
            "shapes": shapes,
            "sdks": sdks,
            "models": models,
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
        "version": version,
        "version_code": version_code,
        "shape": shape,
        "sdk": sdk,
        "abi": abi,
        "model": model,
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
    safe_next = html.escape(sanitize_next_url(next_url))
    error_html = (
        f'<div class="err">{html.escape(error_message)}</div>'
        if error_message
        else ""
    )
    return f"""<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>红果终端 · 后台登录</title>
<style>
  :root {{ color-scheme: dark; --bg:#000000; --card:#141414; --input:#1c1c1e; --border:#2a2a2a; --text:#ffffff; --muted:#9a9a9a; --accent:#ff3b5c; }}
  * {{ box-sizing:border-box; }}
  body {{ margin:0; min-height:100vh; display:flex; align-items:center; justify-content:center; padding:20px; background:var(--bg); color:var(--text); font:14px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC","Microsoft YaHei",sans-serif; }}
  .box {{ width:100%; max-width:380px; background:var(--card); border:1px solid var(--border); border-radius:18px; padding:26px 24px 24px; }}
  h1 {{ margin:0 0 6px; font-size:20px; }}
  .sub {{ color:var(--muted); font-size:13px; margin:0 0 20px; }}
  label.field {{ display:block; margin-bottom:14px; }}
  label.field span {{ display:block; font-size:12px; color:var(--muted); margin-bottom:6px; }}
  input[type="text"], input[type="password"] {{ width:100%; height:44px; padding:0 14px; border-radius:12px; border:1px solid var(--border); background:var(--input); color:var(--text); font-size:15px; outline:none; }}
  input[type="text"]:focus, input[type="password"]:focus {{ border-color:var(--accent); }}
  .remember {{ display:flex; align-items:center; gap:8px; margin:4px 0 18px; font-size:13px; color:#d4d4d4; cursor:pointer; user-select:none; }}
  .remember input {{ width:16px; height:16px; accent-color:var(--accent); cursor:pointer; }}
  button {{ width:100%; height:44px; border:0; border-radius:12px; background:var(--accent); color:#ffffff; font-size:15px; font-weight:600; cursor:pointer; }}
  button:hover {{ filter:brightness(1.06); }}
  .err {{ margin-bottom:14px; padding:10px 12px; border-radius:10px; background:rgba(255,59,92,0.14); border:1px solid rgba(255,59,92,0.45); color:#ff8fa3; font-size:13px; }}
  .tip {{ margin-top:14px; color:var(--muted); font-size:12px; text-align:center; }}
</style>
</head>
<body>
<form class="box" method="post" action="/auth/login">
  <h1>红果终端 · 后台登录</h1>
  <p class="sub">登录一次即可自动保持登录，覆盖 AI 诊断后台与在线统计面板</p>
  {error_html}
  <input type="hidden" name="next" value="{safe_next}" />
  <label class="field">
    <span>账号</span>
    <input type="text" name="username" autocomplete="username" required autofocus />
  </label>
  <label class="field">
    <span>密码</span>
    <input type="password" name="password" autocomplete="current-password" required />
  </label>
  <label class="remember">
    <input type="checkbox" name="remember" value="1" checked />
    <span>保持登录 30 天（下次打开自动登录）</span>
  </label>
  <button type="submit">登录</button>
  <div class="tip">API 调用仍兼容原有 HTTP Basic Auth</div>
</form>
</body>
</html>
"""


def render_dashboard_html(stats: dict[str, Any], show_auth_nav: bool = False) -> str:
    series = stats["daily_series"]
    max_dau = max((p["dau"] for p in series), default=0)
    chart_w, chart_h = 720, 180
    pad_l, pad_r, pad_t, pad_b = 36, 14, 16, 26
    plot_w = chart_w - pad_l - pad_r
    plot_h = chart_h - pad_t - pad_b
    n = max(1, len(series))
    bar_w = max(4.0, (plot_w / n) * 0.62)

    bars_svg = []
    line_pts = []
    labels_svg = []
    y_max = max(1, max_dau)
    for idx, point in enumerate(series):
        cx = pad_l + (idx + 0.5) * (plot_w / n)
        h = (point["dau"] / y_max) * plot_h
        y = pad_t + plot_h - h
        bars_svg.append(
            f'<rect x="{cx - bar_w / 2:.1f}" y="{y:.1f}" width="{bar_w:.1f}" height="{max(1.5, h):.1f}" '
            f'rx="2" fill="rgba(255,59,92,0.35)"><title>{html.escape(point["day"])}: DAU {point["dau"]} / 新增 {point["new_devices"]}</title></rect>'
        )
        line_pts.append(f"{cx:.1f},{y:.1f}")
        if idx in (0, n // 2, n - 1):
            labels_svg.append(
                f'<text x="{cx:.1f}" y="{chart_h - 6}" fill="#9a9a9a" font-size="11" text-anchor="middle">{html.escape(point["day"][5:])}</text>'
            )

    polyline = f'<polyline fill="none" stroke="#ff3b5c" stroke-width="2.2" points="{" ".join(line_pts)}" />' if line_pts else ""

    def render_bars(items: list[dict[str, Any]], label_key: str, label_map: dict[str, str] | None = None) -> str:
        total = max(1, sum(int(i["devices"]) for i in items))
        rows = []
        for item in items:
            raw_label = str(item[label_key])
            label = (label_map or {}).get(raw_label, raw_label)
            count = int(item["devices"])
            pct = (count * 100.0) / total
            rows.append(
                f'<div class="bar-row">'
                f'<div class="bar-head"><span>{html.escape(label)}</span><span>{count} ({pct:.1f}%)</span></div>'
                f'<div class="bar-track"><div class="bar-fill" style="width:{pct:.1f}%"></div></div>'
                f'</div>'
            )
        return "".join(rows) or '<div class="muted">暂无数据</div>'

    versions_html = render_bars(stats["versions"], "version")
    shapes_html = render_bars(
        stats["shapes"], "shape", {"round": "圆屏手表", "rect": "方屏手表", "unknown": "未知"}
    )
    sdks_html = render_bars(
        [{"label": f"API {s['sdk']}", "devices": s["devices"]} for s in stats["sdks"]],
        "label",
    )

    def render_models(items: list[dict[str, Any]]) -> str:
        total = max(1, sum(int(i["devices"]) for i in items))
        rows = []
        for item in items:
            label = html.escape(str(item["model"]))
            count = int(item["devices"])
            online = int(item.get("online", 0))
            pct = (count * 100.0) / total
            badge = f' <span class="online-badge">在线 {online}</span>' if online > 0 else ""
            fill_cls = "bar-fill bar-fill-muted" if item.get("unknown") else "bar-fill"
            rows.append(
                f'<div class="bar-row">'
                f'<div class="bar-head"><span>{label}{badge}</span><span>{count} ({pct:.1f}%)</span></div>'
                f'<div class="bar-track"><div class="{fill_cls}" style="width:{pct:.1f}%"></div></div>'
                f'</div>'
            )
        return "".join(rows) or '<div class="muted">暂无数据</div>'

    models_html = render_models(stats.get("models", []))

    return f"""<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<meta http-equiv="refresh" content="30" />
<title>红果终端 · 活跃统计面板</title>
<style>
  :root {{ color-scheme: dark; --bg:#000000; --card:#141414; --border:#2a2a2a; --text:#ffffff; --muted:#9a9a9a; --accent:#ff3b5c; --green:#34c759; }}
  * {{ box-sizing:border-box; }}
  body {{ margin:0; padding:24px; background:var(--bg); color:var(--text); font:14px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC","Microsoft YaHei",sans-serif; }}
  .wrap {{ max-width:960px; margin:0 auto; }}
  .top {{ display:flex; justify-content:space-between; align-items:baseline; flex-wrap:wrap; gap:8px; margin-bottom:20px; }}
  h1 {{ margin:0; font-size:20px; }}
  .muted {{ color:var(--muted); font-size:12px; }}
  .grid {{ display:grid; grid-template-columns:repeat(auto-fit,minmax(160px,1fr)); gap:12px; margin-bottom:18px; }}
  .card {{ background:var(--card); border:1px solid var(--border); border-radius:14px; padding:14px 16px; }}
  .kpi-label {{ color:var(--muted); font-size:12px; margin-bottom:6px; }}
  .kpi-val {{ font-size:28px; font-weight:700; letter-spacing:-0.5px; }}
  .online-dot {{ display:inline-block; width:8px; height:8px; border-radius:50%; background:var(--green); margin-right:6px; vertical-align:middle; }}
  .section {{ background:var(--card); border:1px solid var(--border); border-radius:14px; padding:16px; margin-bottom:16px; }}
  .section h2 {{ margin:0 0 12px; font-size:15px; }}
  .cols {{ display:grid; grid-template-columns:repeat(auto-fit,minmax(260px,1fr)); gap:14px; }}
  .bar-row {{ margin-bottom:10px; }}
  .bar-head {{ display:flex; justify-content:space-between; font-size:13px; margin-bottom:4px; }}
  .bar-track {{ height:7px; border-radius:99px; background:#1c1c1e; overflow:hidden; }}
  .bar-fill {{ height:100%; border-radius:99px; background:var(--accent); }}
  .bar-fill-muted {{ background:#4a4a4e; }}
  .online-badge {{ display:inline-block; margin-left:6px; padding:1px 6px; border-radius:99px; font-size:11px; color:var(--green); background:rgba(52,199,89,0.16); border:1px solid rgba(52,199,89,0.35); vertical-align:middle; }}
  .nav-links {{ display:flex; align-items:center; gap:8px; flex-wrap:wrap; }}
  .nav-pill {{ color:#d4d4d4; text-decoration:none; font-size:12px; padding:4px 10px; border-radius:99px; border:1px solid var(--border); background:#1c1c1e; }}
  .nav-pill:hover {{ border-color:var(--accent); color:#ffffff; }}
  svg {{ width:100%; height:auto; display:block; }}
</style>
</head>
<body>
<div class="wrap">
  <div class="top">
    <h1>红果终端 · 在线人数与日活 / 月活面板</h1>
    <div class="nav-links">
      <div class="muted">每 30 秒自动刷新 · UTC+8 · 更新于 {html.escape(stats["generated_at"][:19].replace("T", " "))}</div>
      {('<a class="nav-pill" href="/">AI 诊断后台</a><a class="nav-pill" href="/auth/logout">退出登录</a>' if show_auth_nav else '')}
    </div>
  </div>
  <div class="grid">
    <div class="card"><div class="kpi-label"><span class="online-dot"></span>当前在线（{stats["online_window_minutes"]} 分钟）</div><div class="kpi-val">{stats["online_now"]}</div></div>
    <div class="card"><div class="kpi-label">今日日活（DAU）</div><div class="kpi-val">{stats["dau_today"]}</div><div class="muted">昨日 {stats["dau_yesterday"]} · 今日新增 {stats["new_today"]}</div></div>
    <div class="card"><div class="kpi-label">近 7 日活跃（WAU）</div><div class="kpi-val">{stats["wau_7d"]}</div></div>
    <div class="card"><div class="kpi-label">本月月活（MAU）</div><div class="kpi-val">{stats["mau_month"]}</div><div class="muted">近 30 日 {stats["mau_30d"]}</div></div>
    <div class="card"><div class="kpi-label">累计独立设备</div><div class="kpi-val">{stats["total_installs"]}</div></div>
  </div>
  <div class="section">
    <h2>近 {len(series)} 天日活趋势（DAU）</h2>
    <svg viewBox="0 0 {chart_w} {chart_h}">
      <line x1="{pad_l}" y1="{pad_t}" x2="{chart_w - pad_r}" y2="{pad_t}" stroke="#2a2a2a" stroke-dasharray="3 3" />
      <line x1="{pad_l}" y1="{pad_t + plot_h}" x2="{chart_w - pad_r}" y2="{pad_t + plot_h}" stroke="#2a2a2a" />
      <text x="{pad_l - 6}" y="{pad_t + 4}" fill="#9a9a9a" font-size="11" text-anchor="end">{max_dau}</text>
      <text x="{pad_l - 6}" y="{pad_t + plot_h + 4}" fill="#9a9a9a" font-size="11" text-anchor="end">0</text>
      {"".join(bars_svg)}
      {polyline}
      {"".join(labels_svg)}
    </svg>
  </div>
  <div class="section">
    <h2>设备型号分布（Top 20）</h2>
    {models_html}
  </div>
  <div class="cols">
    <div class="section"><h2>版本分布</h2>{versions_html}</div>
    <div class="section"><h2>圆屏 / 方屏占比</h2>{shapes_html}</div>
    <div class="section"><h2>Android SDK 分布</h2>{sdks_html}</div>
  </div>
</div>
</body>
</html>
"""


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
                data = store.stats(days=days, online_minutes=online_minutes)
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
            store.record_heartbeat(**hb)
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
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
        store.close()


if __name__ == "__main__":
    main()
