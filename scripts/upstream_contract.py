"""Read-only contract checks for configured routes and a public upstream CI signal."""

import datetime
import http.client
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass

REFERENCE = (
    "https://api.github.com/repos/beilunyang/openhongguo/actions/workflows/"
    "contract.yml/runs?event=schedule&status=completed&per_page=1"
)
MAX_JSON_BYTES = 2 * 1024 * 1024
MEDIA_BYTES = 1024
TIMEOUT_SECONDS = 15


@dataclass(frozen=True)
class Check:
    route: str
    stage: str
    status: str
    detail: str


class ProbeError(Exception):
    pass


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def https_url(value):
    if not isinstance(value, str) or re.search(r"[\s\\]", value):
        return None
    try:
        parsed = urllib.parse.urlsplit(value)
        if (
            parsed.scheme == "https"
            and parsed.hostname
            and "@" not in parsed.netloc
            and not parsed.fragment
            and parsed.port != 0
        ):
            return parsed
    except ValueError:
        pass
    return None


def request_json_or_media(url, *, token="", media=False):
    headers = {"User-Agent": "hongguo-watch-contract"}
    if media:
        headers["Range"] = f"bytes=0-{MEDIA_BYTES - 1}"
    else:
        headers["Accept"] = "application/json"
    if token and not media:
        headers["Authorization"] = f"Bearer {token}"

    request = urllib.request.Request(url, headers=headers)
    opener = urllib.request.build_opener(NoRedirect())
    try:
        with opener.open(request, timeout=TIMEOUT_SECONDS) as response:
            if media:
                content_type = response.headers.get_content_type()
                if response.status not in (200, 206) or not (
                    content_type.startswith(("video/", "audio/"))
                    or content_type == "application/octet-stream"
                ):
                    raise ProbeError("INVALID_MEDIA_RESPONSE")
                if response.status == 206 and not re.fullmatch(
                    r"bytes 0-[0-9]+/(?:[0-9]+|\*)", response.headers.get("Content-Range", "")
                ):
                    raise ProbeError("INVALID_CONTENT_RANGE")
                if not response.read(MEDIA_BYTES):
                    raise ProbeError("EMPTY_MEDIA")
                return None
            if response.status != 200:
                raise ProbeError(f"HTTP_{response.status}")
            body = response.read(MAX_JSON_BYTES + 1)
            if len(body) > MAX_JSON_BYTES:
                raise ProbeError("RESPONSE_TOO_LARGE")
            return json.loads(body)
    except urllib.error.HTTPError as error:
        with error:
            if not media and error.code == 502:
                try:
                    body = json.loads(error.read(4096))
                except (ValueError, OSError, RecursionError, http.client.HTTPException):
                    body = None
                if isinstance(body, dict) and body.get("error") in ("upstream_empty", "no_content"):
                    raise ProbeError("EMPTY_UPSTREAM") from None
            raise ProbeError(f"HTTP_{error.code}") from None
    except (OSError, http.client.HTTPException) as error:
        reason = error.reason if isinstance(error, urllib.error.URLError) else error
        status = "TIMEOUT" if isinstance(reason, TimeoutError) else "NETWORK_ERROR"
        raise ProbeError(status) from None
    except (ValueError, RecursionError):
        raise ProbeError("INVALID_JSON") from None


def field(value, key, kind):
    if not isinstance(value, dict) or type(value.get(key)) is not kind:
        raise ProbeError(f"FIELD_{key.upper()}_EXPECTED_{kind.__name__.upper()}")
    return value[key]


def lookup(items, key, expected):
    for item in items:
        if field(item, key, str) == expected:
            return item
    raise ProbeError("EXPECTED_ID_MISSING")


def perform(route, stage, checks, action):
    start = time.monotonic()
    try:
        result = action()
    except ProbeError as error:
        detail = str(error)
        if not re.fullmatch(r"[A-Z][A-Z0-9_]{0,80}", detail):
            detail = "REQUEST_FAILED"
        checks.append(Check(route, stage, "FAIL", detail))
        return None
    elapsed = int((time.monotonic() - start) * 1000)
    checks.append(Check(route, stage, "PASS", f"{elapsed} ms"))
    return result


def check_reference(request, now):
    def verify():
        payload = request(REFERENCE)
        runs = field(payload, "workflow_runs", list)
        if not runs:
            raise ProbeError("NO_SCHEDULED_RUN")
        run = runs[0]
        if field(run, "event", str) != "schedule" or field(run, "status", str) != "completed":
            raise ProbeError("UNEXPECTED_WORKFLOW_RUN")
        try:
            created = datetime.datetime.fromisoformat(field(run, "created_at", str).replace("Z", "+00:00"))
            if created.tzinfo is None:
                raise ValueError
            age = now - created.timestamp()
        except (OSError, OverflowError, ValueError):
            raise ProbeError("INVALID_RUN_DATE") from None
        if not -300 <= age <= 48 * 3600:
            raise ProbeError("STALE_RUN" if age > 0 else "INVALID_RUN_DATE")
        conclusion = field(run, "conclusion", str)
        if conclusion != "success":
            if conclusion in ("failure", "cancelled", "timed_out"):
                raise ProbeError(f"LATEST_RUN_{conclusion.upper()}")
            raise ProbeError("LATEST_RUN_NOT_SUCCESSFUL")
        return age

    checks = []
    age = perform("openhongguo", "reference", checks, verify)
    if age is not None:
        return Check("openhongguo", "reference", "PASS", f"latest scheduled run, {max(0, int(age / 3600))} h ago")
    return checks[0]


def route_config(route):
    if not isinstance(route, dict):
        raise ProbeError("INVALID_ROUTE")
    name = route.get("name")
    origin = https_url(route.get("base_url"))
    if not isinstance(name, str) or not re.fullmatch(r"[a-z][a-z0-9_-]{0,23}", name):
        raise ProbeError("INVALID_ROUTE_NAME")
    if origin is None or origin.path not in ("", "/") or origin.query:
        raise ProbeError("HTTPS_ORIGIN_REQUIRED")

    token = route.get("token", "")
    episode = route.get("episode_id", "")
    health = route.get("health", False)
    search, detail = route.get("search_path", ""), route.get("detail_path", "")
    query, series = route.get("query", ""), route.get("series_id", "")
    hosts = route.get("media_hosts", [])
    if type(health) is not bool or not isinstance(token, str) or "\r" in token or "\n" in token:
        raise ProbeError("INVALID_HEALTH_OR_TOKEN")
    if not isinstance(episode, str) or (episode and not re.fullmatch(r"[0-9]{1,30}", episode)):
        raise ProbeError("INVALID_EPISODE_CONFIG")
    if search or detail:
        if not all(isinstance(path, str) and re.fullmatch(r"/[A-Za-z0-9/_-]+", path)
                   and "//" not in path for path in (search, detail)):
            raise ProbeError("SEARCH_AND_DETAIL_PATHS_REQUIRED")
        if not episode or not isinstance(query, str) or not query.strip() or not isinstance(series, str) or not series.strip():
            raise ProbeError("CATALOG_NEEDS_QUERY_SERIES_EPISODE")
    if not isinstance(hosts, list) or any(
        not isinstance(host, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.-]*", host)
        for host in hosts
    ):
        raise ProbeError("INVALID_MEDIA_HOSTS")
    if hosts and not episode:
        raise ProbeError("MEDIA_NEEDS_EPISODE")
    if not episode and not health:
        raise ProbeError("NO_CHECKS_CONFIGURED")
    return name, urllib.parse.urlunsplit(("https", origin.netloc, "", "", ""))


def check_route(route, name, origin, request, checks, now):
    token = route.get("token", "")
    episode = route.get("episode_id", "")
    series = route.get("series_id", "")

    def get(path, **parameters):
        suffix = "?" + urllib.parse.urlencode(parameters) if parameters else ""
        return request(origin + path + suffix, token=token)

    def health():
        response = get("/health")
        if not field(response, "ok", bool) or field(response, "service", str) != "hongguo-playback-proxy":
            raise ProbeError("PROXY_UNHEALTHY")

    def search():
        response = get(route["search_path"], query=route["query"])
        item = lookup(field(response, "items", list), "id", series)
        if not field(item, "title", str).strip():
            raise ProbeError("EMPTY_TITLE")

    def detail():
        response = get(route["detail_path"], series_id=series)
        if field(response, "id", str) != series:
            raise ProbeError("SERIES_ID_MISMATCH")
        return field(response, "episodes", list)

    def selected_episode(items):
        item = lookup(items, "id", episode)
        if field(item, "number", int) < 1:
            raise ProbeError("INVALID_EPISODE_NUMBER")

    def stream():
        response = get("/v1/stream", episode_id=episode, quality="auto")
        if field(response, "episode_id", str) != episode:
            raise ProbeError("EPISODE_ID_MISMATCH")
        if field(response, "expires_at", int) <= now:
            raise ProbeError("EXPIRED_STREAM")
        renditions = field(response, "renditions", list)
        if not renditions:
            raise ProbeError("EMPTY_RENDITIONS")
        urls = []
        for item in renditions:
            url = field(item, "url", str)
            field(item, "quality", str)
            field(item, "codec", str)
            parsed = https_url(url)
            if parsed:
                urls.append(parsed)
        if not urls:
            raise ProbeError("NO_HTTPS_RENDITION")
        return urls

    def media(urls, hosts):
        for url in urls:
            if url.hostname in hosts and url.port in (None, 443):
                request(url.geturl(), media=True)
                return
        raise ProbeError("NO_ALLOWED_MEDIA_HOST")

    if route.get("health", False):
        perform(name, "health", checks, health)
    if route.get("search_path"):
        perform(name, "search", checks, search)
        items = perform(name, "detail", checks, detail)
        if items is not None:
            perform(name, "episode", checks, lambda: selected_episode(items))
        else:
            checks.append(Check(name, "episode", "SKIP", "detail unavailable"))
    else:
        checks.append(Check(name, "catalog", "SKIP", "search and detail not configured"))
    if episode:
        urls = perform(name, "stream", checks, stream)
        hosts = {host.lower() for host in route.get("media_hosts", [])}
        if urls and hosts:
            perform(name, "media", checks, lambda: media(urls, hosts))
        else:
            reason = "stream unavailable" if urls is None else "media hosts not configured"
            checks.append(Check(name, "media", "SKIP", reason))
    else:
        checks.append(Check(name, "stream", "SKIP", "episode not configured"))


def check_targets(raw, request, now):
    if not raw.strip():
        return [Check("routes", "configuration", "SKIP", "no live routes configured")]
    try:
        targets = json.loads(raw)
    except (ValueError, RecursionError):
        targets = None
    if targets == []:
        return [Check("routes", "configuration", "SKIP", "no live routes configured")]
    if not isinstance(targets, list) or len(targets) > 4:
        return [Check("routes", "configuration", "FAIL", "EXPECTED_1_TO_4_ROUTES")]
    checks = []
    names = set()
    for index, target in enumerate(targets, start=1):
        try:
            name, origin = route_config(target)
            if name in names:
                raise ProbeError("DUPLICATE_ROUTE_NAME")
            names.add(name)
        except ProbeError as error:
            checks.append(Check(f"route-{index}", "configuration", "FAIL", str(error)))
            continue
        check_route(target, name, origin, request, checks, now)
    return checks


def render(checks):
    lines = [
        "## Upstream contract",
        "",
        "| Route | Stage | Status | Result |",
        "| --- | --- | --- | --- |",
    ]
    lines.extend(f"| {check.route} | {check.stage} | {check.status} | {check.detail} |" for check in checks)
    return "\n".join(lines) + "\n"


def main():
    now = time.time()
    checks = [check_reference(request_json_or_media, now)]
    checks.extend(check_targets(os.environ.get("HONGGUO_CONTRACT_TARGETS", ""), request_json_or_media, now))
    report = render(checks)
    print(report)
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as output:
            output.write(report)
    return int(any(check.status == "FAIL" for check in checks))


if __name__ == "__main__":
    sys.exit(main())
