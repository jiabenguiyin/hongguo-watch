# SPDX-License-Identifier: GPL-3.0-only
import concurrent.futures
import http.client
import json
from pathlib import Path
import re
import socket
import socketserver
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from http.server import ThreadingHTTPServer
from unittest import mock

if __package__:
    from .app import ADMIN, PUBLIC, Conflict, NoticeStore, make_handler
else:
    from app import ADMIN, PUBLIC, Conflict, NoticeStore, make_handler

PUBLISH = dict(action="publish", revision="", title="活动提醒", message="测试内容\n仅用于测试", days=1, audience="all")


class NoticeTests(unittest.TestCase):
    def setUp(self):
        root = tempfile.TemporaryDirectory()
        self.addCleanup(root.cleanup)
        self.path = Path(root.name) / "notice.json"
        self.store = NoticeStore(self.path)

    def test_visibility_restart_expiration_and_withdrawal(self):
        self.assertIsNone(self.store.public(999)["notice"])
        active = self.store.change(PUBLISH, 1000)
        self.assertEqual(self.store.public(1000)["notice"]["expires_in"], 86400)
        restored = NoticeStore(self.path)
        self.assertEqual(active, restored.snapshot())
        self.assertIsNone(restored.public(999)["notice"])
        self.assertEqual(restored.public(87399)["notice"]["expires_in"], 1)
        self.assertIsNone(restored.public(87400)["notice"])
        state = restored.change(dict(action="withdraw", revision=active["revision"]), 2000)
        self.assertIsNone(NoticeStore(self.path).public(2001)["notice"])
        self.assertNotEqual(state["revision"], active["revision"])
        with self.assertRaises(Conflict):
            restored.change(PUBLISH, 2001)

    def test_renewing_without_changes_preserves_the_read_receipt(self):
        first = self.store.change(PUBLISH, 1000)
        second = self.store.change(dict(PUBLISH, revision=first["revision"], days=7), 1010)
        self.assertEqual(first["notice"]["id"], second["notice"]["id"])
        self.assertNotEqual(first["revision"], second["revision"])
        third = self.store.change(dict(PUBLISH, revision=second["revision"], message="消息已更新"), 1020)
        self.assertNotEqual(second["notice"]["id"], third["notice"]["id"])
        fourth = self.store.change(dict(PUBLISH, revision=third["revision"], audience="first_run"), 1030)
        self.assertNotEqual(third["notice"]["id"], fourth["notice"]["id"])

    def test_two_editors_cannot_overwrite_one_another(self):
        def publish(i):
            try:
                self.store.change(dict(PUBLISH, message=str(i)), 1000)
                return 1
            except Conflict:
                return 0
        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
            self.assertEqual(sum(pool.map(publish, range(12))), 1)
        self.assertEqual(self.store.snapshot(), NoticeStore(self.path).snapshot())

    def test_failed_write_preserves_previous_state(self):
        before = self.store.change(PUBLISH, 1000)
        with mock.patch("os.replace", side_effect=OSError("full")), self.assertRaises(OSError):
            self.store.change(dict(action="withdraw", revision=before["revision"]), 1010)
        self.assertEqual(before, self.store.snapshot())
        self.assertEqual(before, NoticeStore(self.path).snapshot())
        self.assertEqual(list(self.path.parent.iterdir()), [self.path])

    def test_invalid_inputs_never_create_state(self):
        for options in (dict(title=" "), dict(title="x\ny"), dict(message="A"*401),
                        dict(title="字"*21), dict(audience="unknown"), dict(days=True),
                        dict(days=0), dict(days=31), dict(redirect="https://example.org"),
                        dict(message="\u202eabc"), dict(message="xy\ud800"), dict(message=23)):
            with self.subTest(options=options), self.assertRaises(ValueError):
                self.store.change(dict(PUBLISH, **options), 1000)
        self.assertFalse(self.path.exists())

    def server(self):
        httpd = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(self.store))
        thread = threading.Thread(target=httpd.serve_forever, args=(0.03,), daemon=True)
        thread.start()
        self.addCleanup(httpd.server_close)
        self.addCleanup(httpd.shutdown)
        self.port = httpd.server_port

    def request(self, method, path, data=None, **headers):
        body = json.dumps(data).encode() if isinstance(data, dict) else data
        client = http.client.HTTPConnection("127.0.0.1", self.port, timeout=4)
        try:
            client.request(method, path, body=body, headers=headers)
            result = client.getresponse()
            raw = result.read().decode()
            self.assertEqual(result.getheader("Cache-Control"), "no-store")
            return result.status, raw
        finally:
            client.close()

    def test_routes_publish_and_revoke(self):
        self.server()
        self.assertEqual(self.request("GET", ADMIN)[0], 401)
        self.assertEqual(self.request("POST", ADMIN, PUBLISH)[0], 401)
        self.assertEqual(self.request("POST", PUBLIC, PUBLISH)[0], 405)
        self.assertEqual(self.request("GET", PUBLIC + "/private")[0], 404)
        self.assertIsNone(json.loads(self.request("GET", PUBLIC)[1])["notice"])
        admin = {"X-HG-Admin": "test"}
        html = self.request("GET", ADMIN, **admin)[1]
        token = re.search(r'"csrf": "([a-f0-9]+)"', html).group(1)
        self.assertEqual(self.request("POST", ADMIN, PUBLISH, **admin)[0], 403)
        admin["X-HG-CSRF"] = token
        self.assertEqual(self.request("POST", ADMIN, PUBLISH, **admin)[0], 415)
        admin["Content-Type"] = "application/json"
        for extra in ({"X-HG-Admin": "other"}, {"Sec-Fetch-Site": "cross-site"}):
            self.assertEqual(self.request("POST", ADMIN, PUBLISH, **{**admin, **extra})[0], 403)
        self.assertEqual(self.request("POST", ADMIN, b"a"*9000, **admin)[0], 413)
        self.assertEqual(self.request("POST", ADMIN, b"{", **admin)[0], 400)
        code, result = self.request("POST", ADMIN, PUBLISH, **admin)
        self.assertEqual(code, 200)
        self.assertEqual(self.request("POST", ADMIN, PUBLISH, **admin)[0], 409)
        public = json.loads(self.request("GET", PUBLIC)[1])["notice"]
        self.assertEqual(set(public), {"id", "title", "message", "audience", "expires_in"})
        self.assertEqual(public["title"], PUBLISH["title"])
        self.assertEqual(self.request("POST", ADMIN, dict(action="withdraw", revision=json.loads(result)["revision"]), **admin)[0], 200)
        self.assertIsNone(json.loads(self.request("GET", PUBLIC)[1])["notice"])

    def test_welcome_previews_match_watch_resources(self):
        from xml.etree import ElementTree

        values = Path(__file__).resolve().parents[2] / "app/src/main/res/values"
        if not values.is_dir():
            self.skipTest("Android resources are not in this server-only checkout")
        strings = {}
        for name in ("strings.xml", "strings_first_run_layout.xml"):
            for node in ElementTree.parse(values / name).findall("string"):
                strings[node.attrib["name"]] = node.text
        html = Path(__file__).with_name("admin.html").read_text(encoding="utf-8")
        for shape, key in (("round", "first_run_notice_message_compact"),
                           ("square", "first_run_notice_message")):
            welcome = strings[key].replace("%1$s", strings["qq_group"])
            self.assertIn(f"{shape}:'{welcome}'", html)
        for key in ("first_run_notice_title", "notice_header", "first_run_notice_acknowledge"):
            self.assertIn(strings[key], html)

    def test_preview_data_is_inert(self):
        self.server()
        sample = "</script><b>测试</b>"
        self.store.change(dict(PUBLISH, message=sample), int(time.time()))
        code, html = self.request("GET", ADMIN, **{"X-HG-Admin": "qa"})
        self.assertEqual(code, 200)
        self.assertNotIn(sample, html)
        escaped = re.search(r'id="state"[^>]+>(.*?)</script>', html, re.S).group(1)
        self.assertEqual(json.loads(escaped)["notice"]["message"], sample)
        self.assertNotIn("innerHTML", html)

    @unittest.skipUnless(hasattr(socketserver, "ThreadingUnixStreamServer"), "Unix socket on Linux")
    def test_service_entrypoint_uses_a_private_unix_socket(self):
        path = self.path.parent / "http.sock"
        process = subprocess.Popen([
            sys.executable, "-B", str(Path(__file__).with_name("app.py")),
            "--state", str(self.path), "--socket", str(path),
        ])
        try:
            for _ in range(100):
                if path.exists() or process.poll() is not None:
                    break
                time.sleep(0.02)
            self.assertTrue(path.is_socket())
            self.assertEqual(path.stat().st_mode & 0o007, 0)
            for uri, status in ((PUBLIC, 200), (ADMIN, 401)):
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
                    client.settimeout(3)
                    client.connect(str(path))
                    client.sendall(f"GET {uri} HTTP/1.0\r\nHost: localhost\r\n\r\n".encode())
                    response = http.client.HTTPResponse(client)
                    response.begin()
                    self.assertEqual(response.status, status)
                    if uri == PUBLIC:
                        self.assertEqual(json.loads(response.read()), {"notice": None})
                    response.close()
        finally:
            process.terminate()
            process.wait(timeout=4)


if __name__ == "__main__":
    unittest.main()
