import io
import json
import unittest
from unittest.mock import patch
from urllib.error import HTTPError, URLError
from urllib.parse import parse_qs, urlsplit

from upstream_contract import ProbeError, check_reference, check_targets, render, request_json_or_media


NOW = 1_800_000_000
QUERY = "测试短剧"
SERIES = "123456789"
EPISODE = "234567891"
TOKEN = "fixture-token"
MEDIA_URL = "https://media.example/video.mp4?signature=fixture-signed-value"


def target(name="primary", **settings):
    return {"name": name, "base_url": f"https://{name}.example", **settings}


def stream():
    return {
        "episode_id": EPISODE, "expires_at": NOW + 3600,
        "renditions": [{"url": MEDIA_URL, "quality": "720p", "codec": "h264"}],
    }


class UpstreamContractTests(unittest.TestCase):
    def run_targets(self, request, *targets):
        return check_targets(json.dumps(targets), request, NOW)

    def test_valid_chain_forwards_fixture_and_keeps_media_unauthenticated(self):
        calls = {}

        def request(url, *, token="", media=False):
            parts = urlsplit(url)
            calls[parts.path] = (parts, token, media)
            return {
                "/health": {"ok": True, "service": "hongguo-playback-proxy"},
                "/api/search": {"items": [{"id": SERIES, "title": QUERY}]},
                "/api/detail": {"id": SERIES, "episodes": [{"id": EPISODE, "number": 4}]},
                "/v1/stream": stream(),
                "/video.mp4": None,
            }[parts.path]

        checks = self.run_targets(request, target(
            health=True, token=TOKEN, search_path="/api/search", detail_path="/api/detail",
            query=QUERY, series_id=SERIES, episode_id=EPISODE, media_hosts=["media.example"],
        ))
        self.assertEqual(
            {check.stage: check.status for check in checks},
            dict.fromkeys(("health", "search", "detail", "episode", "stream", "media"), "PASS"),
        )
        for path, value in (("/api/search", QUERY), ("/api/detail", SERIES), ("/v1/stream", EPISODE)):
            parts, token, media = calls[path]
            self.assertIn([value], parse_qs(parts.query).values())
            self.assertEqual((token, media), (TOKEN, False))
        media_parts, media_token, media_request = calls["/video.mp4"]
        self.assertEqual((media_parts.geturl(), media_token, media_request), (MEDIA_URL, "", True))
        report = render(checks)
        for private_value in (TOKEN, MEDIA_URL, "fixture-signed-value"):
            self.assertNotIn(private_value, report)

    def test_one_route_times_out_without_hiding_other_route_success(self):
        def request(url, **kwargs):
            if urlsplit(url).hostname == "backup.example":
                raise ProbeError("TIMEOUT")
            return stream()

        checks = self.run_targets(
            request, target(episode_id=EPISODE), target("backup", episode_id=EPISODE),
        )
        streams = {check.route: check for check in checks if check.stage == "stream"}
        self.assertEqual(streams["primary"].status, "PASS")
        self.assertEqual(streams["backup"].status, "FAIL")
        self.assertIn("TIMEOUT", streams["backup"].detail)

    def test_empty_stream_and_type_drift_fail(self):
        for field, value in (("renditions", []), ("renditions", {}), ("expires_at", str(NOW + 3600))):
            with self.subTest(field=field, value=value):
                response = {**stream(), field: value}
                checks = self.run_targets(lambda url, **kwargs: response, target(episode_id=EPISODE))
                statuses = {check.stage: check.status for check in checks}
                self.assertEqual(statuses["stream"], "FAIL")
                self.assertEqual(statuses["media"], "SKIP")

    def test_media_host_outside_allowlist_is_never_requested(self):
        requests = []

        def request(url, **kwargs):
            requests.append(urlsplit(url).hostname)
            return stream()

        checks = self.run_targets(request, target(episode_id=EPISODE, media_hosts=["other.example"]))
        self.assertEqual(requests, ["primary.example"])
        statuses = {check.stage: check.status for check in checks}
        self.assertEqual(statuses["stream"], "PASS")
        self.assertEqual(statuses["media"], "FAIL")
        self.assertNotIn(MEDIA_URL, render(checks))

    def test_empty_config_and_missing_episode_fixture_are_visible(self):
        for raw in ("", "[]"):
            with self.subTest(raw=raw):
                (check,) = check_targets(raw, self.fail, NOW)
                self.assertEqual((check.stage, check.status), ("configuration", "SKIP"))
        (check,) = self.run_targets(self.fail, target())
        self.assertEqual((check.stage, check.status), ("configuration", "FAIL"))

        def request(url, **kwargs):
            self.assertEqual(urlsplit(url).path, "/health")
            return {"ok": True, "service": "hongguo-playback-proxy"}

        statuses = {c.stage: c.status for c in self.run_targets(request, target(health=True))}
        self.assertEqual((statuses["health"], statuses["stream"]), ("PASS", "SKIP"))

    def test_reference_latest_run_must_be_recent_and_successful(self):
        fresh = {"event": "schedule", "status": "completed", "created_at": "2027-01-15T08:00:00Z"}
        for conclusion, now, status in (
            ("success", NOW, "PASS"), ("failure", NOW, "FAIL"), ("success", NOW + 49 * 3600, "FAIL"),
        ):
            with self.subTest(conclusion=conclusion, now=now):
                response = {"workflow_runs": [{**fresh, "conclusion": conclusion}]}
                check = check_reference(lambda url: response, now)
                self.assertEqual(check.status, status)

    def test_transport_distinguishes_proxy_empty_from_network_timeout(self):
        endpoint = "https://primary.example/v1/stream"
        empty = HTTPError(endpoint, 502, "Bad Gateway", {}, io.BytesIO(b'{"error":"upstream_empty"}'))
        timeout = URLError(TimeoutError("request timed out"))
        with patch("upstream_contract.urllib.request.build_opener") as build_opener:
            opener = build_opener.return_value
            opener.open.side_effect = [empty, timeout]
            with self.assertRaisesRegex(ProbeError, "^EMPTY_UPSTREAM$"):
                request_json_or_media(endpoint)
            with self.assertRaisesRegex(ProbeError, "^TIMEOUT$"):
                request_json_or_media(endpoint)

    def test_media_requests_are_bounded_and_ignore_tokens(self):
        with patch("upstream_contract.urllib.request.build_opener") as build_opener:
            opener = build_opener.return_value
            resource = opener.open.return_value.__enter__.return_value
            resource.status = 206
            resource.headers.get_content_type.return_value = "video/mp4"
            resource.headers.get.return_value = "bytes 0-1023/2048"
            resource.read.return_value = b"media data"

            request_json_or_media(MEDIA_URL, media=True, token=TOKEN)

            request = opener.open.call_args.args[0]
            self.assertEqual(request.get_header("Range"), "bytes=0-1023")
            self.assertIsNone(request.get_header("Authorization"))
            resource.read.assert_called_once_with(1024)
