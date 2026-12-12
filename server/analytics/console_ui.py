#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""红果终端控制台共享 UI 壳层与样式（兼容 AI 诊断中心无脚本/无内联样式 CSP）。"""

from __future__ import annotations

import html
from typing import Any


def esc(value: Any) -> str:
    return html.escape(str(value), quote=True)


ANDROID_VERSION_BY_SDK: dict[int, str] = {
    21: "5.0",
    22: "5.1",
    23: "6.0",
    24: "7.0",
    25: "7.1",
    26: "8.0",
    27: "8.1",
    28: "9",
    29: "10",
    30: "11",
    31: "12",
    32: "12L",
    33: "13",
    34: "14",
    35: "15",
    36: "16",
    37: "17",
}


def format_android_sdk(raw: Any) -> str:
    text = str(raw).strip() if raw is not None else ""
    if not text:
        return "未知"
    if text.isdigit():
        sdk = int(text)
        if sdk <= 0:
            return "未知"
        ver = ANDROID_VERSION_BY_SDK.get(sdk)
        return f"Android {ver} (API {sdk})" if ver else f"API {sdk}"
    return text


_ICONS: dict[str, str] = {
    "search": '<circle cx="11" cy="11" r="7"/><path d="M20 20l-3.5-3.5"/>',
    "code": '<path d="M8 9l-3 3 3 3"/><path d="M16 9l3 3-3 3"/><path d="M14 6l-4 12"/>',
    "warning": '<path d="M12 4L3 19h18L12 4z"/><path d="M12 10v4"/><circle cx="12" cy="16.5" r=".7" fill="currentColor"/>',
    "alert": '<circle cx="12" cy="12" r="9"/><path d="M12 8v5"/><circle cx="12" cy="16" r=".8" fill="currentColor"/>',
    "watch": '<rect x="7" y="6" width="10" height="12" rx="3"/><path d="M9 6V3h6v3"/><path d="M9 18v3h6v-3"/>',
    "activity": '<path d="M3 12h4l2.5-6 4.5 12 2.5-6H21"/>',
    "users": '<circle cx="9" cy="8" r="3"/><path d="M3.5 18c.7-2.8 3-4.5 5.5-4.5s4.8 1.7 5.5 4.5"/><circle cx="16.5" cy="9" r="2.3"/><path d="M16.5 13.8c1.9 0 3.5 1.1 4 3.2"/>',
    "clock": '<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3.5 2"/>',
    "trend": '<path d="M4 17l5-5 4 4 7-8"/><path d="M15 8h5v5"/>',
    "logout": '<path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"/><path d="M16 17l5-5-5-5"/><path d="M21 12H9"/>',
}


def icon(name: str) -> str:
    body = _ICONS.get(name, _ICONS["activity"])
    return (
        '<svg class="ic" width="16" height="16" viewBox="0 0 24 24" fill="none" '
        'stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" '
        f'aria-hidden="true">{body}</svg>'
    )


CSS = """
:root {
  color-scheme: dark;
  --bg: #000000;
  --paper: #141414;
  --soft: #1c1c1e;
  --ink: #ffffff;
  --muted: #9a9a9a;
  --line: #2a2a2a;
  --accent: #ff3b5c;
  --accent-soft: rgba(255, 59, 92, 0.16);
  --blue: #60a5fa;
  --blue-soft: rgba(96, 165, 250, 0.16);
  --green: #34c759;
  --green-soft: rgba(52, 199, 89, 0.16);
  --purple: #a78bfa;
  --purple-soft: rgba(167, 139, 250, 0.16);
  --amber: #f59e0b;
  --amber-soft: rgba(245, 158, 11, 0.16);
  --red: #ff453a;
  --red-soft: rgba(255, 69, 58, 0.16);
}
* { box-sizing: border-box; }
body {
  margin: 0;
  background: var(--bg);
  color: var(--ink);
  font: 14px/1.55 -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "PingFang SC", "Microsoft YaHei", sans-serif;
  -webkit-font-smoothing: antialiased;
}
.ic { display: inline-block; vertical-align: -2px; flex-shrink: 0; }
.topbar {
  position: sticky;
  top: 0;
  z-index: 30;
  background: rgba(0, 0, 0, 0.88);
  backdrop-filter: blur(12px);
  -webkit-backdrop-filter: blur(12px);
  border-bottom: 1px solid var(--line);
}
.topbar-inner {
  max-width: 1140px;
  margin: 0 auto;
  padding: 12px 20px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.brand {
  display: inline-flex;
  align-items: center;
  gap: 9px;
  font-weight: 700;
  font-size: 15px;
  color: var(--ink);
  text-decoration: none;
}
.brand-mark {
  width: 10px;
  height: 10px;
  border-radius: 3px;
  background: var(--accent);
}
.nav-tabs {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px;
  border-radius: 999px;
  background: var(--soft);
  border: 1px solid var(--line);
}
.nav-tab {
  text-decoration: none;
  color: var(--muted);
  font-size: 13px;
  font-weight: 600;
  padding: 5px 14px;
  border-radius: 999px;
  white-space: nowrap;
}
.nav-tab:hover { color: var(--ink); }
.nav-tab.active {
  background: var(--accent);
  color: #ffffff;
}
.nav-right {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.page-shell {
  max-width: 1140px;
  margin: 0 auto;
  padding: 22px 20px 44px;
}
.heading {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 18px;
}
.heading h1 { margin: 0; font-size: 24px; line-height: 1.25; letter-spacing: -0.3px; }
.heading .actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.muted { color: var(--muted); }
.card {
  background: var(--paper);
  border: 1px solid var(--line);
  border-radius: 14px;
  padding: 18px 20px;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.03);
}
.metrics {
  display: grid;
  grid-template-columns: repeat(var(--cols, 5), minmax(0, 1fr));
  gap: 14px;
  margin-bottom: 18px;
}
.metric {
  background: var(--paper);
  border: 1px solid var(--line);
  border-radius: 14px;
  padding: 15px 16px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}
.metric-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
  font-weight: 600;
  color: var(--muted);
}
.metric-badge {
  width: 28px;
  height: 28px;
  border-radius: 8px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.tone-blue { background: var(--blue-soft); color: var(--blue); }
.tone-green { background: var(--green-soft); color: var(--green); }
.tone-red { background: var(--red-soft); color: var(--red); }
.tone-amber { background: var(--amber-soft); color: var(--amber); }
.tone-purple { background: var(--purple-soft); color: var(--purple); }
.metric b {
  font-size: 28px;
  line-height: 1.15;
  letter-spacing: -0.5px;
  font-variant-numeric: tabular-nums;
  color: var(--ink);
}
.metric small { font-size: 12px; color: var(--muted); }
.btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 0 13px;
  height: 36px;
  border-radius: 9px;
  border: 1px solid var(--line);
  background: var(--paper);
  color: var(--ink);
  font: inherit;
  font-size: 13px;
  font-weight: 600;
  text-decoration: none;
  cursor: pointer;
  white-space: nowrap;
}
.btn:hover { background: #26262a; border-color: #3a3a40; }
.btn.primary {
  background: var(--accent);
  border-color: var(--accent);
  color: #ffffff;
}
.btn.primary:hover { filter: brightness(1.08); }
.table-wrap { overflow-x: auto; }
table { width: 100%; border-collapse: collapse; text-align: left; font-size: 13px; }
th, td { padding: 10px 10px; border-bottom: 1px solid var(--line); vertical-align: top; }
th { font-size: 12px; font-weight: 600; color: var(--muted); background: var(--soft); }
.empty {
  padding: 28px 16px;
  text-align: center;
  color: var(--muted);
  font-size: 13px;
  border: 1px dashed var(--line);
  border-radius: 10px;
  background: var(--soft);
}
@media (max-width: 900px) {
  .metrics { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 560px) {
  .topbar-inner { padding: 10px 14px; }
  .page-shell { padding: 16px 14px 36px; }
  .card { padding: 14px; }
}
"""


def metric(label: str, value: Any, sub: str = "", icon_name: str = "activity", tone: str = "blue") -> str:
    val_str = f"{value:,}" if isinstance(value, int) else esc(value)
    sub_html = f"<small>{esc(sub)}</small>" if sub else ""
    return (
        '<div class="metric">'
        f'<div class="metric-head"><span>{esc(label)}</span>'
        f'<span class="metric-badge tone-{esc(tone)}">{icon(icon_name)}</span></div>'
        f"<b>{val_str}</b>{sub_html}"
        "</div>"
    )


def empty(message: str) -> str:
    return f'<div class="empty">{esc(message)}</div>'


def shell(
    title: str,
    active: str,
    body: str,
    *,
    show_auth_nav: bool = True,
    inline_css: str = "",
    stylesheet_href: str = "/style.css",
    extra_head: str = "",
) -> str:
    analytics_cls = "nav-tab active" if active == "analytics" else "nav-tab"
    diag_cls = "nav-tab active" if active == "diagnostics" else "nav-tab"
    logout_html = (
        f'<a class="btn" href="/auth/logout">{icon("logout")}退出登录</a>'
        if show_auth_nav
        else ""
    )
    style_tag = (
        f"<style>{inline_css}</style>"
        if inline_css
        else f'<link rel="stylesheet" href="{esc(stylesheet_href)}">'
    )
    return (
        '<!doctype html><html lang="zh-CN"><head>'
        '<meta charset="utf-8">'
        '<meta name="viewport" content="width=device-width,initial-scale=1">'
        f"{extra_head}"
        f"<title>红果终端 · {esc(title)}</title>"
        f"{style_tag}"
        "</head><body>"
        '<header class="topbar"><div class="topbar-inner">'
        '<a class="brand" href="/analytics/"><span class="brand-mark"></span><span>红果终端 · 控制台</span></a>'
        '<nav class="nav-tabs" aria-label="功能切换">'
        f'<a class="{analytics_cls}" href="/analytics/">活跃统计</a>'
        f'<a class="{diag_cls}" href="/">AI 诊断中心</a>'
        "</nav>"
        f'<div class="nav-right">{logout_html}</div>'
        "</div></header>"
        f'<main class="page-shell">{body}</main>'
        "</body></html>"
    )
