# SPDX-License-Identifier: GPL-3.0-only
"""Read-only diagnostics view. The existing report handler also serves CSS at /style.css."""
import json
from datetime import datetime, timedelta, timezone
from urllib.parse import urlencode

if __package__:
    from .console_ui import CSS as BASE_CSS, shell, icon, metric, esc, empty, format_android_sdk
else:
    from console_ui import CSS as BASE_CSS, shell, icon, metric, esc, empty, format_android_sdk


# Keep the diagnostic service's no-scripts, no-inline-styles CSP.
CSS = BASE_CSS + """
.dx { display:grid; gap:18px; font-variant-numeric:tabular-nums }
.dx>* { min-width:0; margin:0 }
.dx .metrics { --cols:4; margin:0 }
.dx .heading { margin:0 }
.dx .heading p { margin:6px 0 0; font-size:13px }
.dx .card { min-width:0; margin:0 }
.dx h2 { font-size:16px; margin:0 }
.dx .row-title { display:flex; gap:8px; align-items:center; justify-content:space-between; margin-bottom:14px; flex-wrap:wrap }
.dx .row-title small, .dx .muted { color:var(--muted); font-size:12px }
.dx a:not(.btn) { text-decoration:none; color:var(--blue) }
.dx a:hover:not(.btn) { text-decoration:underline }
.dx .query { display:grid; grid-template-columns:1fr 1fr 1.65fr 1.55fr 1.5fr .8fr auto; align-items:end; gap:12px }
.dx label { font-size:12px; color:var(--muted); font-weight:500; min-width:0 }
.dx input,.dx select { display:block; width:100%; min-width:0; font:inherit; font-size:14px; color:var(--ink);
   background:var(--soft); border:1px solid var(--line); border-radius:9px; padding:0 9px; margin-top:6px; height:40px }
.dx input:focus,.dx select:focus { outline:2px solid var(--accent); outline-offset:1px }
.dx .query .actions { display:flex; gap:8px; flex-wrap:nowrap }
.dx .query .btn { height:40px; white-space:nowrap }
.dx .api { border-top:1px solid var(--line); margin-top:17px; padding-top:14px; font-size:13px }
.dx summary { list-style:none; cursor:pointer; display:flex; align-items:center; gap:10px }
.dx summary::-webkit-details-marker { display:none }
.dx summary:after { content:""; border:solid var(--muted); border-width:0 1.5px 1.5px 0; width:6px; height:6px;
  transform:rotate(45deg); margin:0 3px 3px auto; flex-shrink:0 }
.dx details[open]>summary:after { transform:rotate(225deg); margin-bottom:-3px }
.dx .api code,.dx .api pre { font:13px/1.6 ui-monospace,Consolas,monospace }
.dx .api code { color:var(--muted) }
.dx .api p { margin:10px 0 0 }
.dx .api pre { background:var(--soft); color:var(--ink); user-select:all; margin:12px 0 0 }
.dx .notice { display:flex; align-items:center; gap:9px; border-radius:10px; background:rgba(245,158,11,0.14); border:1px solid rgba(245,158,11,0.35); padding:12px 16px; color:#fcd34d }
.dx .notice svg { flex:none }
.dx .pair { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:18px }
.dx .rank { display:grid; grid-template-columns:22px minmax(0,1fr) auto; align-items:center; gap:11px; min-height:40px; padding:6px 0 }
.dx .rank .index { font-size:11px; font-weight:600; color:var(--muted); text-align:center; background:var(--soft); border-radius:6px; line-height:22px }
.dx .rank a { overflow-wrap:anywhere; font-size:13px; color:var(--ink); font-weight:500 }
.dx .rank b { color:var(--ink); font-size:13px }
.dx progress { display:block; margin-top:5px; height:4px; width:100%; border:none; border-radius:5px; overflow:hidden;
   background:var(--soft); color:var(--bar); appearance:none; accent-color:var(--bar) }
.dx progress::-webkit-progress-bar { background:var(--soft) }
.dx progress::-webkit-progress-value { background:var(--bar); border-radius:5px }
.dx progress::-moz-progress-bar { background:var(--bar); border-radius:5px }
.dx .events { --bar:var(--blue) }
.dx .errors { --bar:var(--accent) }
.dx .more { font-size:13px; color:var(--muted); margin-top:10px; padding-top:10px; border-top:1px solid var(--line) }
.dx .more summary { min-height:26px }
.dx .device-list { overflow:auto; max-height:390px }
.dx .device-list table { margin:0; min-width:0; table-layout:fixed; width:100% }
.dx .device-list th { position:sticky; top:0; background:var(--soft); white-space:nowrap }
.dx .device-list th:first-child { width:28% }
.dx .device-list th:nth-child(2) { width:24% }
.dx .device-list th:last-child { width:18% }
.dx .device-list td { overflow-wrap:anywhere; white-space:normal }
.dx .device-list .num { text-align:right }
.dx .device-list .bad { color:#ff6b81; font-weight:600 }
.dx .device-list small { display:block; font-size:12px; color:var(--muted); margin-top:2px }
.dx .records { max-height:650px; overflow:auto }
.dx .log { border-top:1px solid var(--line) }
.dx .log summary { display:grid; grid-template-columns:145px 52px minmax(0,1.3fr) minmax(0,1fr) 16px;
    gap:14px; padding:14px 6px; font-size:13px; overflow-wrap:anywhere }
.dx .log summary:hover { background:var(--soft) }
.dx .log summary time,.dx .log summary .id { color:var(--muted) }
.dx .log summary b { font-weight:600 }
.dx .pill { font-size:12px; padding:3px 8px; border-radius:7px; text-align:center; font-weight:600; line-height:1.5 }
.dx .error { background:rgba(255,59,92,0.16); color:#ff8fa3 }
.dx .warn { background:rgba(245,158,11,0.16); color:#fcd34d }
.dx .info { background:rgba(96,165,250,0.16); color:#93c5fd }
.dx pre { white-space:pre-wrap; overflow-wrap:anywhere; margin:0 0 12px; padding:14px 16px; color:#e4e4e7;
  background:#0c0c0e; border:1px solid var(--line); border-radius:10px; font:12px/1.6 ui-monospace,Consolas,monospace; max-height:400px; overflow:auto }
@media(max-width:1110px){
  .dx .query { grid-template-columns:repeat(4,minmax(0,1fr)) }
  .dx .query .actions { grid-column:span 2; justify-content:flex-end }
}
@media(max-width:800px){
  .dx .metrics { --cols:2 }
  .dx .pair { grid-template-columns:1fr }
  .dx .query { grid-template-columns:repeat(2,minmax(0,1fr)) }
  .dx .query .actions .btn { flex:1; justify-content:center }
  .dx .device-list thead { display:none }
  .dx .device-list table,.dx .device-list tbody { display:block }
  .dx .device-list tr { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:5px 10px;
    padding:12px 0; border-top:1px solid var(--line); font-size:12px }
  .dx .device-list td { padding:0; border:0; font-size:12px; min-width:0 }
  .dx .device-list td:first-child { grid-column:1/-1; font-size:13px }
  .dx .device-list td:nth-child(2) { grid-row:span 2 }
  .dx .device-list td:nth-child(3) { text-align:right }
  .dx .device-list td:nth-child(4) { text-align:left }
  .dx .device-list td:nth-child(6) { grid-column:1/-1 }
  .dx .device-list td[data-label]:before { content:attr(data-label) " "; color:var(--muted); font-weight:400 }
  .dx .log summary { grid-template-columns:48px minmax(0,1fr) 14px; gap:5px 10px; padding:12px 0 }
  .dx .log summary .pill { grid-column:1; grid-row:1 }
  .dx .log summary b { grid-column:2; grid-row:1 }
  .dx .log summary time,.dx .log summary .id { grid-column:2; font-size:12px }
  .dx .log summary:after { grid-column:3; grid-row:1 }
}
@media(max-width:520px){
  .dx,.dx .pair { gap:12px }
  .dx input,.dx select { font-size:16px }
  .dx .api summary { gap:6px }
  .dx .api code { font-size:11px }
}
"""


def _time(raw):
    """Normalize timestamps that carry an offset; keep unzoned or malformed ones as-is."""
    try:
        ts = datetime.fromisoformat(str(raw).replace("Z", "+00:00"))
        if ts.tzinfo:
            return ts.astimezone(timezone(timedelta(hours=8))).strftime("%Y-%m-%d %H:%M:%S")
    except (ValueError, OverflowError):
        pass
    return esc(raw or "—")


def _query(q):
    fields = ("days", "severity", "install_id", "event", "q", "limit")
    params = {k: q[k][0][:200] for k in fields if q.get(k) and q[k][0]}
    if params.get("days") not in ("1", "7", "30", "90"):
        params["days"] = "7"
    limit = params.get("limit", "")
    params["limit"] = str(max(1, min(200, int(limit)))) if limit.isdecimal() else "100"
    return params


def _filters(params, api):
    def select(name, label, choices):
        options = "".join(
            f'<option value="{v}"{" selected" if params.get(name) == v else ""}>{title}</option>'
            for v, title in choices
        )
        return f'<label>{label}<select name="{name}">{options}</select></label>'

    def field(name, label, placeholder):
        return (f'<label>{label}<input name="{name}" value="{esc(params.get(name, ""))}" '
                f'placeholder="{placeholder}" maxlength="200"></label>')

    ranges = [("1", "今天"), ("7", "近 7 天"), ("30", "近 30 天"), ("90", "近 90 天")]
    levels = [("all", "全部"), ("error", "错误"), ("warn", "警告"), ("info", "信息")]
    return f"""
    <section class="card">
      <form class="query" action="/" method="get">
        {select("days", "日期范围", ranges)}
        {select("severity", "事件级别", levels)}
        {field("install_id", "安装 ID", "完整 ID")}
        {field("event", "事件名称", "按名称筛选")}
        {field("q", "关键词", "搜索日志内容")}
        <label>最近条数<input name="limit" type="number" min="1" max="200" value="{params['limit']}"></label>
        <div class="actions"><a href="/" class="btn">重置</a>
        <button class="btn primary" type="submit">{icon("search")}查询</button></div>
      </form>
      <details class="api">
        <summary>{icon("code")}<b>AI 数据接口</b> <code>GET /api/report</code></summary>
        <p>按上方已生效的条件返回只读 JSON。最近事件最多 200 条，条数限制不影响汇总。部分敏感字段已遮盖。</p>
        <pre>{api}</pre><p><a href="{api}">查看本次查询的 JSON</a></p>
      </details>
    </section>"""


def _ranking(pairs, params, errors):
    title = "高频错误" if errors else "高频事件"
    rows = []
    for i, (name, count) in enumerate(pairs, 1):
        query = dict(params, event=name)
        if errors:
            query["severity"] = "error"
        rows.append(f"""
          <div class="rank"><span class="index">{i:02d}</span>
            <a href="?{esc(urlencode(query))}">{esc(name)}
              <progress aria-label="相对最高频次" value="{count}" max="{pairs[0][1]}"></progress>
            </a><b>{count:,}</b></div>""")
    body = "".join(rows[:5]) if rows else empty(f"当前条件下暂无{title[2:]}")
    if len(rows) > 5:
        body += (f'<details class="more"><summary>其余 {len(rows) - 5} 项</summary>'
                 f'{"".join(rows[5:])}</details>')
    return (f'<section class="card {"errors" if errors else "events"}">'
            f'<div class="row-title"><h2>{title}</h2><small>发生次数</small></div>{body}</section>')


def _devices(devices, params):
    if not devices:
        return empty("暂无匹配的安装实例")
    rows = []
    for d in devices:
        current = dict(params, install_id=d["install_id"])
        android = f'<small>{esc(format_android_sdk(d["android"]))}</small>' if d["android"] else ""
        errors = (f'<a class="bad" href="?{esc(urlencode(dict(current, severity="error")))}">'
                  f'{d["errors"]:,}</a>') if d["errors"] else "0"
        rows.append(f"""
          <tr><td><a href="?{esc(urlencode(current))}">{esc(d["install_id"])}</a></td>
            <td>{esc(d["model"] or "未上报")}{android}</td>
            <td data-label="版本">{esc(d["version"] or "未上报")}</td>
            <td class="num" data-label="事件">{d["events"]:,}</td>
            <td class="num" data-label="错误">{errors}</td>
            <td data-label="最近上报">{_time(d["last_seen"])}</td></tr>""")
    return f"""
      <div class="table-wrap device-list" tabindex="0" aria-label="安装实例列表">
        <table><thead><tr><th>安装 ID</th><th>手表型号</th><th>版本</th>
          <th class="num">事件</th><th class="num">错误</th><th>最近上报</th></tr></thead>
          <tbody>{"".join(rows)}</tbody></table>
      </div>"""


def _log(log):
    labels = {"error": "错误", "warn": "警告", "info": "信息"}
    level = log["severity"] if log["severity"] in labels else "info"
    raw = esc(json.dumps(log, ensure_ascii=False, indent=2))
    return f"""
      <details class="log">
        <summary><time>{_time(log["received_at"])}</time>
          <span class="pill {level}">{labels[level]}</span>
          <b>{esc(log["name"])}</b><span class="id">{esc(log["install_id"])}</span></summary>
        <pre>{raw}</pre>
      </details>"""


def page(q, r):
    params = _query(q)
    api = "/api/report?" + esc(urlencode(params))
    summary = r["summary"]
    n = summary["events"]
    notices = []
    if summary["truncated"]:
        notices.append("已达到扫描上限，结果不完整。请缩短日期范围或指定安装 ID。")
    if summary["malformed"]:
        notices.append(f'跳过 {summary["malformed"]:,} 条格式异常的记录。')
    notice = f'<div class="notice">{icon("warning")}{" ".join(notices)}</div>' if notices else ""
    logs = "".join(_log(item) for item in r["logs"]) or empty("当前条件下暂无事件")

    def share(count):
        return f"占事件总数 {count/n:.1%}" if n else "暂无匹配事件"

    body = f"""
    <div class="dx">
      <div class="heading">
        <div><h1>AI 诊断中心</h1><p class="muted">{esc(r["range"]["from"])} 至 {esc(r["range"]["to"])} · UTC+8</p></div>
        <div class="actions"><a class="btn" href="{api}">{icon("code")}查看 JSON</a></div>
      </div>
      {_filters(params, api)}
      {notice}
      <div class="metrics">
        {metric("安装实例", summary["devices"], "按安装 ID 去重", "watch", "purple")}
        {metric("匹配事件", n, f'已扫描 {summary["scanned"]:,} 条记录', "activity", "blue")}
        {metric("错误", summary["errors"], share(summary["errors"]), "alert", "red")}
        {metric("警告", summary["warnings"], share(summary["warnings"]), "warning", "amber")}
      </div>
      <div class="pair">
        {_ranking(r["top_errors"], params, True)}
        {_ranking(r["top_events"], params, False)}
      </div>
      <section class="card">
        <div class="row-title"><h2>安装实例</h2><small>显示 {len(r["devices"]):,} / {summary["devices"]:,} · 按错误数优先</small></div>
        {_devices(r["devices"], params)}
      </section>
      <section class="card">
        <div class="row-title"><h2>最近事件</h2><small>显示 {len(r["logs"]):,} / {n:,} · 点击展开详情</small></div>
        <div class="records">{logs}</div>
      </section>
    </div>"""
    return shell("AI 诊断中心", "diagnostics", body)
