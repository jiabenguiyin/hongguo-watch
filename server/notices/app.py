#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""红果终端启动公告。生产进程只监听 Nginx 使用的 Unix 套接字。"""
from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
from pathlib import Path
import re
import secrets
import socketserver
import tempfile
import threading
import time
import unicodedata
from http.server import BaseHTTPRequestHandler
from typing import Any

PUBLIC = "/terminal/notice"
ADMIN = "/analytics/notices/"
DURATIONS = (1, 3, 7, 14, 30)
MAX_BODY = 8192
ID = re.compile(r"[0-9a-f]{32}")
TEXT_LIMITS = {"title": 20, "message": 400}


class Conflict(Exception):
    pass


def clean_text(value: Any, field: str) -> str:
    if not isinstance(value, str):
        raise ValueError("需要纯文本")
    text = value.replace("\r\n", "\n").replace("\r", "\n").strip()
    if not text or len(text) > TEXT_LIMITS[field]:
        raise ValueError("标题限 1–20 字，正文限 1–400 字")
    if field == "title" and "\n" in text:
        raise ValueError("标题不能换行")
    if any((unicodedata.category(c) in {"Cc", "Cs"} and c != "\n")
           or c in "\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069" for c in text):
        raise ValueError("请移除不可见的控制字符")
    return text


def validate_content(data: dict[str, Any]) -> dict[str, Any]:
    fields = {key: clean_text(data.get(key), key) for key in TEXT_LIMITS}
    if data.get("audience") not in ("all", "first_run"):
        raise ValueError("请选择接收范围")
    if type(data.get("days")) is not int or data["days"] not in DURATIONS:
        raise ValueError("请选择有效期")
    return dict(fields, audience=data["audience"], days=data["days"])


class NoticeStore:
    """一个当前版本。单进程串行写入，先落盘再切换，读请求不读取统计库。"""

    def __init__(self, path: Path):
        self.path = path
        self.lock = threading.Lock()
        self.revision = ""
        self.notice: dict[str, Any] | None = None
        if not path.exists():
            return
        raw = json.loads(path.read_text(encoding="utf-8"))
        if not isinstance(raw, dict) or not isinstance(raw.get("revision"), str) or not ID.fullmatch(raw["revision"]):
            raise ValueError("公告状态无效")
        self.revision = raw["revision"]
        saved = raw["notice"]
        if saved is not None:
            data = validate_content(saved)
            issued = saved["published_at"]
            if type(issued) is not int or not isinstance(saved["id"], str) or not ID.fullmatch(saved["id"]):
                raise ValueError("公告版本无效")
            self.notice = dict(data, id=saved["id"], published_at=issued,
                               expires_at=issued + data["days"] * 86400)

    def public(self, now: int) -> dict[str, Any]:
        with self.lock:
            row = self.notice
            if not row or not row["published_at"] <= now < row["expires_at"]:
                return {"notice": None}
            result = {k: row[k] for k in ("id", "title", "message", "audience")}
            result["expires_in"] = row["expires_at"] - now
            return {"notice": result}

    def snapshot(self) -> dict[str, Any]:
        with self.lock:
            return {"revision": self.revision, "notice": self.notice.copy() if self.notice else None}

    def change(self, request: dict[str, Any], now: int) -> dict[str, Any]:
        action = request.get("action")
        keys = {"revision", "action"}
        if action == "publish":
            keys.update({"audience", "title", "message", "days"})
        if action not in ("publish", "withdraw") or set(request) != keys:
            raise ValueError("操作或参数无效")
        with self.lock:
            if request["revision"] != self.revision:
                raise Conflict("公告已变更，请刷新后再操作")
            updated = None
            if action == "publish":
                content = validate_content(request)
                old = self.notice
                same = old and old["expires_at"] > now and all(
                    old[k] == content[k] for k in ("title", "message", "audience")
                )
                # 只改有效期不重复提醒已经确认过的用户。
                key = old["id"] if same else secrets.token_hex(16)
                updated = dict(content, id=key, published_at=now, expires_at=now + 86400 * content["days"])
            elif not self.notice:
                raise Conflict("当前没有可撤回的公告")
            revision = secrets.token_hex(16)
            state = {"revision": revision, "notice": updated}
            self._write(state)
            self.revision, self.notice = revision, updated
            return state

    def _write(self, state: dict[str, Any]) -> None:
        fd, name = tempfile.mkstemp(dir=self.path.parent, prefix=".notice-")
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as tmp:
                json.dump(state, tmp, ensure_ascii=False)
                tmp.flush()
                os.fsync(tmp.fileno())
            os.replace(name, self.path)
        except BaseException:
            Path(name).unlink(missing_ok=True)
            raise


def make_handler(store: NoticeStore):
    page = Path(__file__).with_name("admin.html").read_text(encoding="utf-8")
    secret = secrets.token_bytes(32)

    class Handler(BaseHTTPRequestHandler):
        server_version = "HongguoNotice"
        sys_version = ""
        timeout = 6

        def log_message(self, *args: Any) -> None:
            pass

        def send_bytes(self, status: int, body: bytes, nonce: str = "") -> None:
            self.send_response(status)
            mime = "text/html" if nonce else "application/json"
            self.send_header("Content-Type", mime + "; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("Connection", "close")
            self.send_header("X-Content-Type-Options", "nosniff")
            if nonce:
                self.send_header("Referrer-Policy", "no-referrer")
                self.send_header("Content-Security-Policy",
                                 "default-src 'none'; connect-src 'self'; frame-ancestors 'none'; "
                                 "base-uri 'none'; form-action 'none'; "
                                 f"style-src 'nonce-{nonce}'; script-src 'nonce-{nonce}'")
            self.end_headers()
            self.wfile.write(body)

        def reply(self, status: int, data: dict[str, Any]) -> None:
            self.send_bytes(status, json.dumps(data, ensure_ascii=False).encode("utf-8"))

        def token(self) -> str | None:
            # 只接受由本机 Nginx auth_request 验证并覆盖写入的身份。
            identities = self.headers.get_all("X-HG-Admin") or []
            if len(identities) != 1 or not identities[0].strip():
                self.reply(401, {"error": "请重新登录"})
                return None
            return hmac.new(secret, identities[0].encode(), hashlib.sha256).hexdigest()

        def do_GET(self) -> None:
            if self.path == PUBLIC:
                self.reply(200, store.public(int(time.time())))
                return
            if self.path != ADMIN:
                self.reply(404, {"error": "未找到页面"})
                return
            csrf = self.token()
            if csrf is None:
                return
            nonce = secrets.token_urlsafe(18)
            data = json.dumps(dict(store.snapshot(), csrf=csrf, now=int(time.time())), ensure_ascii=True)
            # 即使正文包含 HTML 标签也只能作为文本显示。
            html = page.replace("__NONCE__", nonce).replace("__STATE__", data.replace("<", "\\u003c"))
            self.send_bytes(200, html.encode("utf-8"), nonce)

        def do_POST(self) -> None:
            if self.path != ADMIN:
                self.reply(405 if self.path == PUBLIC else 404, {"error": "不支持此操作"})
                return
            csrf = self.token()
            if csrf is None:
                return
            supplied = self.headers.get("X-HG-CSRF", "")
            if (not supplied.isascii() or not hmac.compare_digest(csrf, supplied)
                    or self.headers.get("Sec-Fetch-Site", "same-origin") != "same-origin"):
                self.reply(403, {"error": "页面已过期，请刷新后重试"})
                return
            if self.headers.get_content_type() != "application/json":
                self.reply(415, {"error": "请提交 JSON"})
                return
            lengths = self.headers.get_all("Content-Length") or []
            if (len(lengths) != 1 or "Transfer-Encoding" in self.headers
                    or not re.fullmatch(r"[0-9]{1,5}", lengths[0]) or not 0 < int(lengths[0]) <= MAX_BODY):
                self.reply(413, {"error": "请求大小无效"})
                return
            try:
                raw = self.rfile.read(int(lengths[0]))
                request = json.loads(raw.decode("utf-8"))
                if len(raw) != int(lengths[0]) or not isinstance(request, dict):
                    raise ValueError("请求格式无效")
                result = store.change(request, int(time.time()))
            except (UnicodeError, json.JSONDecodeError, RecursionError):
                self.reply(400, {"error": "请求格式无效"})
            except ValueError as exc:
                self.reply(400, {"error": str(exc)})
            except Conflict as exc:
                self.reply(409, {"error": str(exc)})
            except OSError:
                self.reply(503, {"error": "公告未保存，原公告仍然有效"})
            else:
                self.reply(200, dict(result, now=int(time.time())))

    return Handler


def main() -> None:
    parser = argparse.ArgumentParser(description="红果终端公告服务")
    parser.add_argument("--socket", required=True, type=Path)
    parser.add_argument("--state", required=True, type=Path)
    args = parser.parse_args()
    store = NoticeStore(args.state)
    os.umask(0o007)
    with socketserver.ThreadingUnixStreamServer(str(args.socket), make_handler(store)) as server:
        args.socket.chmod(0o660)
        server.serve_forever()


if __name__ == "__main__":
    main()
