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
import hmac
import html
import json
import os
import re
import sqlite3
import threading
import time
from collections import deque
from http import HTTPStatus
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
DEFAULT_ONLINE_MINUTES = 5
RATE_LIMIT_WINDOW_SEC = 60.0
RATE_LIMIT_MAX_PER_IP = 60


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
                {"model": row[0], "devices": row[1], "online": row[2]}
                for row in cur.execute(
                    """
                    SELECT
                        CASE WHEN TRIM(model) = '' THEN '未上报（0.7.1）' ELSE model END AS m,
                        COUNT(*) AS total_c,
                        SUM(CASE WHEN last_seen >= ? THEN 1 ELSE 0 END) AS online_c
                    FROM devices
                    GROUP BY m
                    ORDER BY online_c DESC, total_c DESC, m ASC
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


def render_dashboard_html(stats: dict[str, Any]) -> str:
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
            rows.append(
                f'<div class="bar-row">'
                f'<div class="bar-head"><span>{label}{badge}</span><span>{count} ({pct:.1f}%)</span></div>'
                f'<div class="bar-track"><div class="bar-fill" style="width:{pct:.1f}%"></div></div>'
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
  .online-badge {{ display:inline-block; margin-left:6px; padding:1px 6px; border-radius:99px; font-size:11px; color:var(--green); background:rgba(52,199,89,0.16); border:1px solid rgba(52,199,89,0.35); vertical-align:middle; }}
  svg {{ width:100%; height:auto; display:block; }}
</style>
</head>
<body>
<div class="wrap">
  <div class="top">
    <h1>红果终端 · 在线人数与日活 / 月活面板</h1>
    <div class="muted">每 30 秒自动刷新 · 统计时区 UTC+8 · 更新于 {html.escape(stats["generated_at"][:19].replace("T", " "))}</div>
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
) -> type[BaseHTTPRequestHandler]:
    expected_token = (
        base64.b64encode(f"{admin_user}:{admin_password}".encode("utf-8")).decode("ascii")
        if admin_password
        else ""
    )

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

        def _require_admin(self) -> bool:
            if trust_proxy_auth:
                return True
            header = self.headers.get("Authorization", "")
            if expected_token and header.startswith("Basic "):
                provided = header[6:].strip()
                if hmac.compare_digest(provided, expected_token):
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
                page = render_dashboard_html(data).encode("utf-8")
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(page)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(page)
                return
            self._send_json(HTTPStatus.NOT_FOUND, {"code": 404, "error": "not found"})

        def do_POST(self) -> None:
            parsed = urlparse(self.path)
            if parsed.path != "/terminal/heartbeat":
                self._send_json(HTTPStatus.NOT_FOUND, {"code": 404, "error": "not found"})
                return
            client_ip = self.headers.get("X-Real-IP") or self.client_address[0]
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
        "--trust-proxy-auth",
        action="store_true",
        help="Trust local reverse-proxy Basic Auth (only allowed when --listen is 127.0.0.1 or ::1)",
    )
    args = parser.parse_args()
    if args.trust_proxy_auth:
        if args.listen not in ("127.0.0.1", "::1"):
            raise SystemExit("--trust-proxy-auth 仅允许配合 --listen 127.0.0.1 或 ::1 使用")
    elif not args.admin_password:
        raise SystemExit("请通过 --admin-password 或环境变量 ANALYTICS_PASSWORD 设置面板登录密码")

    store = AnalyticsStore(args.database)
    server = ThreadingHTTPServer(
        (args.listen, args.port),
        make_handler(
            store,
            args.admin_user,
            args.admin_password,
            RateLimiter(),
            trust_proxy_auth=args.trust_proxy_auth,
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
