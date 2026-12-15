#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""红果终端 · 活跃统计、星期×小时在线时段热力图与登录页渲染。"""

from __future__ import annotations

from typing import Any
from urllib.parse import urlencode

if __package__:
    from . import hardware_stats
    from .console_ui import CSS as BASE_CSS, empty, esc, format_android_sdk, icon, metric, shell
else:
    import hardware_stats
    from console_ui import CSS as BASE_CSS, empty, esc, format_android_sdk, icon, metric, shell

WEEKDAY_LABELS = ("周一", "周二", "周三", "周四", "周五", "周六", "周日")

DASHBOARD_CSS = BASE_CSS + """
.an { display: grid; gap: 18px; font-variant-numeric: tabular-nums; }
.an > * { min-width: 0; margin: 0; }
.an .metrics { --cols: 5; margin: 0; }
.an .heading { margin: 0; }
.an .heading p { margin: 6px 0 0; font-size: 13px; }
.an .toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.an .filter-group {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.an .filter-label { font-size: 12px; color: var(--muted); font-weight: 600; margin-right: 2px; }
.an .chip {
  display: inline-block;
  text-decoration: none;
  color: var(--muted);
  background: var(--paper);
  border: 1px solid var(--line);
  border-radius: 999px;
  padding: 4px 12px;
  font-size: 12px;
  font-weight: 600;
}
.an .chip:hover { color: var(--ink); border-color: #3a3a40; }
.an .chip.active {
  background: var(--accent-soft);
  border-color: var(--accent);
  color: #ff8fa3;
}
.an .row-title {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 14px;
}
.an h2 { margin: 0; font-size: 16px; }
.an .row-title small { color: var(--muted); font-size: 12px; }
.an .rec-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(230px, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}
.an .rec-box {
  border-radius: 12px;
  padding: 12px 14px;
  border: 1px solid var(--line);
  background: var(--soft);
}
.an .rec-box.ready {
  background: rgba(52, 199, 89, 0.12);
  border-color: rgba(52, 199, 89, 0.35);
}
.an .rec-box.pending {
  background: rgba(245, 158, 11, 0.12);
  border-color: rgba(245, 158, 11, 0.35);
}
.an .rec-label { font-size: 12px; font-weight: 600; color: var(--muted); margin-bottom: 4px; }
.an .rec-box.ready .rec-label { color: #4ade80; }
.an .rec-box.pending .rec-label { color: #fbbf24; }
.an .rec-val { font-size: 17px; font-weight: 700; color: var(--ink); }
.an .rec-sub { font-size: 12px; color: var(--muted); margin-top: 3px; }
.an .hm-wrap { overflow-x: auto; padding-bottom: 4px; }
.an .hm-grid {
  display: grid;
  grid-template-columns: 52px repeat(24, minmax(24px, 1fr));
  gap: 4px;
  min-width: 700px;
  align-items: center;
}
.an .hm-h {
  text-align: center;
  font-size: 11px;
  color: var(--muted);
  font-weight: 600;
}
.an .hm-row-label {
  font-size: 12px;
  color: var(--muted);
  font-weight: 600;
  white-space: nowrap;
}
.an .hm-row-label.summary-row { color: var(--ink); }
.an .hm-cell {
  height: 28px;
  border-radius: 6px;
  border: 1px solid transparent;
  padding: 0;
  font: inherit;
  font-size: 10px;
  font-weight: 700;
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: transform 0.1s ease, border-color 0.1s ease;
}
.an .hm-cell:hover, .an .hm-cell.selected {
  border-color: var(--ink);
  transform: scale(1.06);
  z-index: 2;
}
.an .hm-cell.missing {
  background: #0d0d0f;
  border: 1px dashed #2c2c32;
  color: #52525b;
  font-weight: 500;
}
.an .hm-cell.zero {
  background: rgba(52, 199, 89, 0.14);
  border-color: rgba(52, 199, 89, 0.32);
  color: #4ade80;
}
.an .hm-sep {
  grid-column: 1 / -1;
  height: 1px;
  background: var(--line);
  margin: 4px 0;
}
.an .hm-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-top: 12px;
  padding-top: 12px;
  border-top: 1px solid var(--line);
}
.an .hm-detail { font-size: 13px; color: var(--ink); font-weight: 500; }
.an .hm-legend {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  color: var(--muted);
}
.an .lg {
  width: 12px;
  height: 12px;
  border-radius: 3px;
  display: inline-block;
}
.an .cols {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 16px;
}
.an .bar-row { margin-bottom: 11px; }
.an .bar-row:last-child { margin-bottom: 0; }
.an .bar-head {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  font-size: 13px;
  margin-bottom: 4px;
}
.an .bar-track { height: 7px; border-radius: 99px; background: var(--soft); overflow: hidden; }
.an .bar-fill { height: 100%; border-radius: 99px; background: var(--accent); }
.an .bar-fill-muted { background: #4a4a50; }
.an .online-badge {
  display: inline-block;
  margin-left: 6px;
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  color: #34c759;
  background: rgba(52, 199, 89, 0.16);
  border: 1px solid rgba(52, 199, 89, 0.35);
  vertical-align: middle;
}
.an svg.chart { width: 100%; height: auto; display: block; }
@media (max-width: 960px) {
  .an .metrics { --cols: 2; }
  .an .cols { grid-template-columns: 1fr; }
}
"""


def _fmt_hour_range(hour: int) -> str:
    return f"{hour:02d}:00–{(hour + 1) % 24:02d}:00"


def _fmt_num(val: float) -> str:
    return f"{val:.0f}" if val >= 10 else f"{val:.1f}".rstrip("0").rstrip(".")


def _heat_cell_style(val: float, max_val: float) -> str:
    if max_val <= 0:
        return "background:rgba(255,59,92,0.28);color:#ffffff;"
    ratio = min(1.0, val / max_val)
    if ratio < 0.28:
        return "background:rgba(255,59,92,0.22);color:#fda4af;"
    if ratio < 0.55:
        return "background:rgba(255,59,92,0.46);color:#ffffff;"
    if ratio < 0.80:
        return "background:rgba(255,59,92,0.72);color:#ffffff;"
    return "background:#ff3b5c;color:#ffffff;"


def _render_activity_section(activity: dict[str, Any]) -> str:
    days = int(activity.get("days", 30))
    interval = int(activity.get("interval_minutes", 5))
    complete_days = int(activity.get("complete_days", 0))
    sample_count = int(activity.get("sample_count", 0))
    hourly = activity.get("hourly") or [None] * 24
    by_hour_samples = activity.get("by_hour_samples") or [0] * 24
    weekdays = activity.get("weekdays") or [[None] * 24 for _ in range(7)]
    today_row = activity.get("today") or [None] * 24
    quiet_hour = activity.get("quiet_hour")
    quiet_avg = activity.get("quiet_average")
    peak_hour = activity.get("peak_hour")
    peak_avg = activity.get("peak_average")

    # Determine max observed mean for color normalization
    all_vals = [
        float(v)
        for row in (*weekdays, hourly, today_row)
        for v in row
        if v is not None and v > 0
    ]
    max_val = max(all_vals, default=0.0)

    # Recommendation & peak cards
    if quiet_hour is not None and quiet_avg is not None:
        rec_box = (
            '<div class="rec-box ready">'
            '<div class="rec-label">推荐低峰更新时段（已达标）</div>'
            f'<div class="rec-val">{_fmt_hour_range(int(quiet_hour))}（均在线 {float(quiet_avg):.2f} 台）</div>'
            f'<div class="rec-sub">基于 {complete_days} 个覆盖完整的自然日计算 · 排除停机缺数与今日未完时段</div>'
            "</div>"
        )
    else:
        remain = max(0, 3 - complete_days)
        if complete_days >= 3:
            reason = "各时段均值持平，暂不做随意推荐"
        else:
            reason = f"还需积累 {remain} 个完整自然日（需全部 24 小时无缺漏）"
        rec_box = (
            '<div class="rec-box pending">'
            f'<div class="rec-label">低峰更新时段推荐（进度 {complete_days} / 3 个完整自然日）</div>'
            f'<div class="rec-val">{esc(reason)}</div>'
            f'<div class="rec-sub">后台每 {interval} 分钟自动采样一次，不开面板也会持续记录</div>'
            "</div>"
        )

    if peak_hour is not None and peak_avg is not None:
        peak_box = (
            '<div class="rec-box">'
            '<div class="rec-label">群体活跃高峰时段（建议避开重启）</div>'
            f'<div class="rec-val">{_fmt_hour_range(int(peak_hour))}（均在线 {float(peak_avg):.2f} 台）</div>'
            f'<div class="rec-sub">近 {days} 天累计采集 {sample_count:,} 个 {interval} 分钟样本</div>'
            "</div>"
        )
    else:
        peak_box = (
            '<div class="rec-box">'
            '<div class="rec-label">后台采样状态</div>'
            f'<div class="rec-val">已采集 {sample_count:,} 个样本</div>'
            f'<div class="rec-sub">每 {interval} 分钟自动落盘一次 · 停机缺数留空不伪造 0</div>'
            "</div>"
        )

    parts = ['<div class="hm-h"></div>']
    for h in range(24):
        parts.append(f'<div class="hm-h">{h:02d}</div>')

    def append_row(label: str, row_vals: list[Any], *, summary_row: bool = False, hour_counts: list[int] | None = None) -> None:
        cls = "hm-row-label summary-row" if summary_row else "hm-row-label"
        parts.append(f'<div class="{cls}">{esc(label)}</div>')
        for h in range(24):
            val = row_vals[h] if h < len(row_vals) else None
            slot = f"{label} {_fmt_hour_range(h)}"
            if val is None:
                tip = f"{slot} · 暂无采样（停机或尚未覆盖）"
                parts.append(
                    f'<button type="button" class="hm-cell missing" '
                    f'data-tip="{esc(tip)}" title="{esc(tip)}" aria-label="{esc(tip)}">·</button>'
                )
            elif float(val) == 0.0:
                extra = f"（{hour_counts[h]} 次采样）" if hour_counts else ""
                tip = f"{slot} · 平均在线 0 台{extra}"
                parts.append(
                    f'<button type="button" class="hm-cell zero" '
                    f'data-tip="{esc(tip)}" title="{esc(tip)}" aria-label="{esc(tip)}">0</button>'
                )
            else:
                fval = float(val)
                extra = f"（{hour_counts[h]} 次采样）" if hour_counts else ""
                tip = f"{slot} · 平均在线 {fval:.2f} 台{extra}"
                style = _heat_cell_style(fval, max_val)
                parts.append(
                    f'<button type="button" class="hm-cell" style="{style}" '
                    f'data-tip="{esc(tip)}" title="{esc(tip)}" aria-label="{esc(tip)}">{_fmt_num(fval)}</button>'
                )

    for idx in range(7):
        append_row(WEEKDAY_LABELS[idx], weekdays[idx] if idx < len(weekdays) else [None] * 24)
    parts.append('<div class="hm-sep"></div>')
    append_row("全期均值", hourly, summary_row=True, hour_counts=by_hour_samples)
    append_row("今日", today_row, summary_row=True)

    return (
        '<section class="card" id="activity-heatmap">'
        '<div class="row-title">'
        f'<h2>群体在线时段热力图（星期 × 小时 · 近 {days} 天）</h2>'
        f'<small>每 {interval} 分钟后台采样 · 缺数留空 · 完整自然日 {complete_days} 天</small>'
        "</div>"
        f'<div class="rec-grid">{rec_box}{peak_box}</div>'
        f'<div class="hm-wrap"><div class="hm-grid" id="hmGrid">{"".join(parts)}</div></div>'
        '<div class="hm-foot">'
        '<div class="hm-detail" id="hmDetail">点击任意时段格子查看平均在线人数（支持桌面点击与手机轻触）</div>'
        '<div class="hm-legend">'
        '<span class="lg" style="background:#0d0d0f;border:1px dashed #2c2c32;"></span><span>缺采样</span>'
        '<span class="lg" style="background:rgba(52,199,89,0.16);border:1px solid rgba(52,199,89,0.35);"></span><span>0 台</span>'
        '<span class="lg" style="background:rgba(255,59,92,0.22);"></span>'
        '<span class="lg" style="background:rgba(255,59,92,0.46);"></span>'
        '<span class="lg" style="background:rgba(255,59,92,0.72);"></span>'
        '<span class="lg" style="background:#ff3b5c;"></span><span>高峰</span>'
        "</div>"
        "</div>"
        "<script>"
        "(function(){"
        'var g=document.getElementById("hmGrid"),d=document.getElementById("hmDetail"),cur=null;'
        "if(!g||!d)return;"
        'g.addEventListener("click",function(e){'
        'var b=e.target.closest(".hm-cell");if(!b)return;'
        'if(cur)cur.classList.remove("selected");'
        'b.classList.add("selected");cur=b;'
        'd.textContent=b.getAttribute("data-tip")||"";'
        "});"
        "})();"
        "</script>"
        "</section>"
    )


def render_dashboard_html(stats: dict[str, Any], show_auth_nav: bool = False) -> str:
    series = stats["daily_series"]
    days = len(series) or 30
    online_minutes = int(stats.get("online_window_minutes", 5))
    max_dau = max((p["dau"] for p in series), default=0)
    chart_w, chart_h = 760, 184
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
            f'rx="2" fill="rgba(255,59,92,0.35)"><title>{esc(point["day"])}: DAU {point["dau"]} / 新增 {point["new_devices"]}</title></rect>'
        )
        line_pts.append(f"{cx:.1f},{y:.1f}")
        if idx in (0, n // 2, n - 1):
            labels_svg.append(
                f'<text x="{cx:.1f}" y="{chart_h - 6}" fill="#9a9a9a" font-size="11" text-anchor="middle">{esc(point["day"][5:])}</text>'
            )

    polyline = (
        f'<polyline fill="none" stroke="#ff3b5c" stroke-width="2.2" points="{" ".join(line_pts)}" />'
        if line_pts
        else ""
    )

    def render_bars(items: list[dict[str, Any]], label_key: str, label_map: dict[str, str] | None = None) -> str:
        if not items:
            return empty("暂无数据")
        total = max(1, sum(int(i["devices"]) for i in items))
        rows = []
        for item in items:
            raw_label = str(item[label_key])
            label = (label_map or {}).get(raw_label, raw_label)
            count = int(item["devices"])
            pct = (count * 100.0) / total
            rows.append(
                '<div class="bar-row">'
                f'<div class="bar-head"><span>{esc(label)}</span><span>{count} ({pct:.1f}%)</span></div>'
                f'<div class="bar-track"><div class="bar-fill" style="width:{pct:.1f}%"></div></div>'
                "</div>"
            )
        return "".join(rows)

    def render_models(items: list[dict[str, Any]]) -> str:
        if not items:
            return empty("暂无设备型号数据")
        total = max(1, sum(int(i["devices"]) for i in items))
        rows = []
        for item in items:
            label = esc(str(item["model"]))
            count = int(item["devices"])
            online = int(item.get("online", 0))
            pct = (count * 100.0) / total
            badge = f'<span class="online-badge">在线 {online}</span>' if online > 0 else ""
            fill_cls = "bar-fill bar-fill-muted" if item.get("unknown") else "bar-fill"
            rows.append(
                '<div class="bar-row">'
                f'<div class="bar-head"><span>{label}{badge}</span><span>{count} ({pct:.1f}%)</span></div>'
                f'<div class="bar-track"><div class="{fill_cls}" style="width:{pct:.1f}%"></div></div>'
                "</div>"
            )
        return "".join(rows)

    versions_html = render_bars(stats["versions"], "version")
    shapes_html = render_bars(
        stats["shapes"], "shape", {"round": "圆屏手表", "rect": "方屏手表", "unknown": "未知"}
    )
    sdks_html = render_bars(
        [{"label": format_android_sdk(s["sdk"]), "devices": s["devices"]} for s in stats["sdks"]],
        "label",
    )
    models_html = render_models(stats.get("models", []))
    activity_html = _render_activity_section(stats.get("activity", {}))

    def filter_href(d: int, w: int) -> str:
        return "/analytics/?" + urlencode({"days": d, "online_minutes": w})

    day_chips = "".join(
        f'<a class="chip{" active" if d == days else ""}" href="{filter_href(d, online_minutes)}">近 {d} 天</a>'
        for d in (7, 14, 30, 90)
    )
    win_chips = "".join(
        f'<a class="chip{" active" if w == online_minutes else ""}" href="{filter_href(days, w)}">{w} 分钟</a>'
        for w in (5, 15, 30)
    )
    api_href = "/analytics/api/stats?" + urlencode({"days": days, "online_minutes": online_minutes})
    updated_at = stats["generated_at"][:19].replace("T", " ")

    body = f"""
    <div class="an">
      <div class="heading">
        <div>
          <h1>在线人数与日活 / 月活面板</h1>
          <p class="muted">每 60 秒自动刷新 · UTC+8 · 更新于 {esc(updated_at)}</p>
        </div>
        <div class="actions">
          <a class="btn" href="{esc(api_href)}">{icon("code")}查看 JSON</a>
        </div>
      </div>
      <div class="toolbar">
        <div class="filter-group">
          <span class="filter-label">统计区间</span>{day_chips}
        </div>
        <div class="filter-group">
          <span class="filter-label">在线窗口</span>{win_chips}
        </div>
      </div>
      <div class="metrics">
        {metric(f"当前在线（{online_minutes} 分钟）", stats["online_now"], "前台亮屏实时去重", "activity", "green")}
        {metric("今日日活（DAU）", stats["dau_today"], f'昨日 {stats["dau_yesterday"]} · 今日新增 {stats["new_today"]}', "users", "blue")}
        {metric("近 7 日活跃（WAU）", stats["wau_7d"], "最近 7 天去重设备", "trend", "purple")}
        {metric("本月月活（MAU）", stats["mau_month"], f'近 30 日 {stats["mau_30d"]}', "clock", "amber")}
        {metric("累计独立设备", stats["total_installs"], f'已关联 {stats.get("linked_installs", 0)} 个安装 · 冲突 {stats.get("identity_conflicts", 0)} 个', "watch", "red")}
      </div>
      {activity_html}
      <section class="card">
        <div class="row-title">
          <h2>近 {len(series)} 天日活趋势（DAU）</h2>
          <small>区间峰值 {max_dau} 台</small>
        </div>
        <svg class="chart" viewBox="0 0 {chart_w} {chart_h}">
          <line x1="{pad_l}" y1="{pad_t}" x2="{chart_w - pad_r}" y2="{pad_t}" stroke="#2a2a2a" stroke-dasharray="3 3" />
          <line x1="{pad_l}" y1="{pad_t + plot_h}" x2="{chart_w - pad_r}" y2="{pad_t + plot_h}" stroke="#2a2a2a" />
          <text x="{pad_l - 6}" y="{pad_t + 4}" fill="#9a9a9a" font-size="11" text-anchor="end">{max_dau}</text>
          <text x="{pad_l - 6}" y="{pad_t + plot_h + 4}" fill="#9a9a9a" font-size="11" text-anchor="end">0</text>
          {"".join(bars_svg)}
          {polyline}
          {"".join(labels_svg)}
        </svg>
      </section>
      <section class="card">
        <div class="row-title"><h2>设备型号分布（Top 20）</h2><small>按实时在线与累计设备排序</small></div>
        {models_html}
      </section>
      {hardware_stats.render(stats.get("hardware"))}
      <div class="cols">
        <section class="card"><div class="row-title"><h2>版本分布</h2></div>{versions_html}</section>
        <section class="card"><div class="row-title"><h2>圆屏 / 方屏占比</h2></div>{shapes_html}</section>
        <section class="card"><div class="row-title"><h2>Android SDK 分布</h2></div>{sdks_html}</section>
      </div>
    </div>"""
    return shell(
        "活跃统计面板",
        "analytics",
        body,
        show_auth_nav=show_auth_nav,
        inline_css=DASHBOARD_CSS + hardware_stats.CSS,
        extra_head='<meta http-equiv="refresh" content="60">',
    )


def login_page(next_url: str, error_message: str = "") -> str:
    safe_next = esc(next_url)
    err_html = f'<div class="err">{esc(error_message)}</div>' if error_message else ""
    return f"""<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>红果终端 · 后台登录</title>
<style>
  :root {{ color-scheme: dark; --bg:#000000; --card:#141414; --input:#1c1c1e; --border:#2a2a2a; --text:#ffffff; --muted:#9a9a9a; --accent:#ff3b5c; }}
  * {{ box-sizing:border-box; }}
  body {{ margin:0; min-height:100vh; display:flex; align-items:center; justify-content:center; padding:20px; background:var(--bg); color:var(--text); font:14px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,"PingFang SC","Microsoft YaHei",sans-serif; }}
  .box {{ width:100%; max-width:390px; background:var(--card); border:1px solid var(--border); border-radius:18px; padding:28px 24px 24px; }}
  h1 {{ margin:0 0 6px; font-size:20px; }}
  .sub {{ color:var(--muted); font-size:13px; margin:0 0 20px; }}
  label.field {{ display:block; margin-bottom:14px; }}
  label.field span {{ display:block; font-size:12px; font-weight:600; color:var(--muted); margin-bottom:6px; }}
  input[type="text"], input[type="password"] {{ width:100%; height:44px; padding:0 14px; border-radius:10px; border:1px solid var(--border); background:var(--input); color:var(--text); font-size:15px; outline:none; }}
  input[type="text"]:focus, input[type="password"]:focus {{ border-color:var(--accent); }}
  .remember {{ display:flex; align-items:center; gap:8px; margin:4px 0 18px; font-size:13px; color:#d4d4d4; cursor:pointer; user-select:none; }}
  .remember input {{ width:16px; height:16px; accent-color:var(--accent); cursor:pointer; }}
  button {{ width:100%; height:44px; border:0; border-radius:10px; background:var(--accent); color:#ffffff; font-size:15px; font-weight:600; cursor:pointer; }}
  button:hover {{ filter:brightness(1.06); }}
  .err {{ margin-bottom:14px; padding:10px 12px; border-radius:10px; background:rgba(255,59,92,0.14); border:1px solid rgba(255,59,92,0.45); color:#ff8fa3; font-size:13px; }}
  .tip {{ margin-top:14px; color:var(--muted); font-size:12px; text-align:center; }}
</style>
</head>
<body>
<form class="box" method="post" action="/auth/login">
  <h1>红果终端 · 后台登录</h1>
  <p class="sub">登录一次即可保持 30 天免密访问，覆盖活跃统计与 AI 诊断中心</p>
  {err_html}
  <input type="hidden" name="next" value="{safe_next}">
  <label class="field">
    <span>账号</span>
    <input type="text" name="username" autocomplete="username" required autofocus>
  </label>
  <label class="field">
    <span>密码</span>
    <input type="password" name="password" autocomplete="current-password" required>
  </label>
  <label class="remember">
    <input type="checkbox" name="remember" value="1" checked>
    <span>保持登录 30 天（下次打开自动登录）</span>
  </label>
  <button type="submit">登录</button>
  <div class="tip">API 调用仍兼容原有 HTTP Basic Auth</div>
</form>
</body>
</html>
"""
