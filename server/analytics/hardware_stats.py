# SPDX-License-Identifier: GPL-3.0-only
"""可选硬件字段。每个安装的每项指标只保留一个值，汇总时再按既有设备键去重。"""
from __future__ import annotations

import html
import re
import sqlite3
from typing import Any

LABELS = {
    "refresh": {
        "le30": "≤30 Hz", "31_49": "31–49 Hz", "50_60": "50–60 Hz",
        "61_89": "61–89 Hz", "90_119": "90–119 Hz", "ge120": "≥120 Hz",
    },
    "ram_total": {
        "lt512m": "<512 MiB", "512m_1g": "512 MiB–<1 GiB", "1g_2g": "1–<2 GiB",
        "2g_3g": "2–<3 GiB", "3g_4g": "3–<4 GiB", "4g_6g": "4–<6 GiB",
        "6g_8g": "6–<8 GiB", "ge8g": "≥8 GiB",
    },
    "ram_available": {
        "lt128m": "<128 MiB", "128m_256m": "128–<256 MiB", "256m_512m": "256–<512 MiB",
        "512m_1g": "512 MiB–<1 GiB", "1g_2g": "1–<2 GiB", "2g_4g": "2–<4 GiB", "ge4g": "≥4 GiB",
    },
    "device_type": {
        "watch": "手表", "normal": "普通模式", "television": "电视", "car": "车载",
        "desk": "桌面底座", "appliance": "家电", "vr_headset": "VR 头显",
    },
}
TITLES = {
    "resolution": "屏幕分辨率", "density_dpi": "系统 DPI", "refresh": "刷新率",
    "ram_total": "系统总内存", "ram_available": "前台可用内存",
    "cpu_model": "芯片型号（SoC）", "device_type": "Android 原生类型",
}
CHIP = re.compile(r"[A-Za-z0-9][A-Za-z0-9 ._+()/-]{0,47}")
NON_MODELS = {"unknown", "null", "none", "n/a", "generic", "qcom", "qualcomm", "mediatek", "mtk",
              "sprd", "unisoc", "arm", "arm64", "ranchu", "goldfish", "cuttlefish", "qemu", "emulator"}
IDENTIFIER = re.compile(r"[0-9a-fA-F]{16,}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-|[0-9]{10,}")


def normalize(raw: Any) -> dict[str, str]:
    if not isinstance(raw, dict):
        return {}
    values: dict[str, str] = {}
    width, height, dpi = (raw.get(k) for k in ("width_px", "height_px", "density_dpi"))
    if all(type(v) is int and 64 <= v <= 16384 for v in (width, height)):
        values["resolution"] = f"{width}×{height}"
    if type(dpi) is int and 40 <= dpi <= 1600:
        values["density_dpi"] = str(dpi)
    for key, allowed in LABELS.items():
        value = raw.get(key)
        if isinstance(value, str) and value in allowed:
            values[key] = value
    chip = raw.get("cpu_model")
    if isinstance(chip, str):
        chip = re.sub(" +", " ", chip.strip())
        if (CHIP.fullmatch(chip) and re.search("[a-zA-Z]", chip)
                and chip.lower() not in NON_MODELS
                and not IDENTIFIER.search(chip)):
            values["cpu_model"] = chip.upper()
    return values


def init_schema(conn: sqlite3.Connection) -> None:
    conn.execute(
        """CREATE TABLE IF NOT EXISTS device_hardware (
               install_id TEXT NOT NULL REFERENCES devices(install_id),
               metric TEXT NOT NULL,
               value TEXT NOT NULL,
               observed_at INTEGER NOT NULL,
               PRIMARY KEY (install_id, metric)
           ) WITHOUT ROWID"""
    )
    conn.execute("CREATE INDEX IF NOT EXISTS idx_hardware_time ON device_hardware(observed_at)")


def record(conn: sqlite3.Connection, install_id: str, observed_at: int, values: dict[str, str]) -> None:
    conn.executemany(
        """INSERT INTO device_hardware(install_id, metric, value, observed_at) VALUES (?, ?, ?, ?)
           ON CONFLICT(install_id, metric) DO UPDATE SET
             value = excluded.value, observed_at = excluded.observed_at
           WHERE excluded.observed_at >= device_hardware.observed_at""",
        [(install_id, key, value, observed_at) for key, value in values.items()],
    )


def breakdown(cur: sqlite3.Cursor, start: int, end: int, days: int) -> dict[str, Any]:
    total = cur.execute(
        "SELECT COUNT(DISTINCT device_key) FROM resolved_installs WHERE last_seen BETWEEN ? AND ?",
        (start, end),
    ).fetchone()[0]
    # 同一设备的旧安装和新安装可能各自只提供部分字段，每一项独立取窗口内最新有效值。
    rows = cur.execute(
        """WITH ranked AS (
              SELECT i.device_key, h.metric, h.value, ROW_NUMBER() OVER (
                  PARTITION BY i.device_key, h.metric
                  ORDER BY h.observed_at DESC, i.last_seen DESC, i.version_code DESC, i.install_id DESC
              ) AS rn
              FROM device_hardware h JOIN resolved_installs i USING(install_id)
              WHERE h.observed_at BETWEEN ? AND ? AND i.last_seen BETWEEN ? AND ?
           )
           SELECT metric, value, COUNT(*) FROM ranked WHERE rn = 1 GROUP BY metric, value
           UNION ALL SELECT '*', '', COUNT(DISTINCT device_key) FROM ranked""",
        (start, end, start, end),
    ).fetchall()
    counts: dict[str, list] = {k: [] for k in TITLES}
    reported = 0
    for key, value, number in rows:
        if key == "*":
            reported = number
        elif key in counts:
            counts[key].append({"value": value, "devices": number})
    groups = {}
    for key, items in counts.items():
        items.sort(key=lambda row: (-row["devices"], row["value"]))
        known = sum(row["devices"] for row in items)
        groups[key] = dict(reported=known, missing=total - known, items=items[:12],
                           other=sum(row["devices"] for row in items[12:]))
    return dict(days=days, active_devices=total, reporting_devices=reported, groups=groups)


CSS = """
.hw-panel .hw-grid {display:flex; flex-wrap:wrap; gap:14px}
.hw-panel .hw-box {flex:1 1 295px; min-width:0; border:1px solid var(--line); padding:15px; border-radius:14px}
.hw-panel .hw-box h3 {margin:0; font-size:14px; font-weight:650}
.hw-panel .hw-sub {color:var(--muted); font-size:12px; margin:4px 0 10px}
.hw-panel .hw-row {display:grid; grid-template-columns:minmax(0,1fr) auto 4.5em; gap:8px; align-items:baseline; margin-top:10px; font-size:13px; font-variant-numeric:tabular-nums}
.hw-panel .hw-label {overflow-wrap:anywhere}
.hw-panel .hw-row small {color:var(--muted); text-align:right; font-size:12px}
.hw-panel .hw-meter {display:block; height:4px; border-radius:8px; background:var(--line); margin-top:5px}
.hw-panel .hw-meter i {display:block; height:100%; background:var(--blue,#60a5fa); border-radius:inherit}
.hw-panel .hw-box:nth-child(3n+2) .hw-meter i {background:var(--green,#34c759)}
.hw-panel .hw-box:nth-child(3n) .hw-meter i {background:var(--purple,#a78bfa)}
.hw-panel details {margin-top:12px}
.hw-panel summary {font-size:12px; color:var(--muted); cursor:pointer}
.hw-panel .hw-note {margin:0 0 16px; font-size:13px; color:var(--muted)}
"""


def render(report: dict[str, Any] | None) -> str:
    if not report:
        return '<section class="card hw-panel"><h2>硬件分布</h2><p class="hw-sub">暂时无法读取硬件统计</p></section>'
    total, count = report["active_devices"], report["reporting_devices"]
    heading = (
        '<section class="card hw-panel" id="hardwareStats"><div class="row-title"><h2>硬件分布</h2>'
        f'<small>近 {report["days"]} 天 · {count:,} / {total:,} 台活跃设备提供了数据</small></div>'
    )
    if count == 0:
        return (heading + '<p class="hw-note">本时段暂无硬件样本。支持此功能的客户端前台运行后，'
                '这里将展示屏幕、DPI、刷新率、内存、芯片和系统类型。旧版和缺失值不计入占比。</p></section>')
    parts = [heading, '<p class="hw-note">每台设备每项取最近一次有效值，占比按该项已上报设备计算。'
             '可用内存是前台瞬时值。普通模式也可能是手表。</p><div class="hw-grid">']
    for key, title in TITLES.items():
        group = report["groups"][key]
        known = group["reported"]
        parts.append(f'<article class="hw-box"><h3>{title}</h3><p class="hw-sub">已上报 {known:,} 台 · '
                     f'未上报 {group["missing"]:,} 台</p>')
        items = list(group["items"])
        if group["other"]:
            items.append({"value": "其他", "devices": group["other"]})
        for index, item in enumerate(items):
            if index == 4:
                parts.append(f'<details><summary>展开其余 {len(items) - 4} 项</summary>')
            value, number = item["value"], item["devices"]
            text = LABELS.get(key, {}).get(value, value)
            ratio = 100 * number / known
            parts.append(
                f'<div class="hw-row"><span class="hw-label">{html.escape(text)}</span><b>{number:,}</b>'
                f'<small>{ratio:.1f}%</small></div><span class="hw-meter" aria-hidden="true">'
                f'<i style="width:{ratio:.2f}%"></i></span>'
            )
        if len(items) > 4:
            parts.append("</details>")
        parts.append("</article>")
    parts.append("</div></section>")
    return "".join(parts)
