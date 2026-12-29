#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Tests for scripts/official-apk-watch.py.

Run from the repo root (Windows PowerShell or Linux):

    python -m unittest scripts/test_official_apk_watch.py -v
    python -m unittest discover -s scripts -p "test_official_apk_watch.py" -v

All inputs are synthetic temp APK/zip/dir/text fixtures built in-memory; nothing here
needs a real APK, network, aapt, jadx or any third-party Python package.
"""

from __future__ import annotations

import hashlib
import importlib.util
import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

HERE = Path(__file__).resolve().parent
REPO = HERE.parent
SCRIPT = HERE / "official-apk-watch.py"
BASELINE = HERE / "official-apk-baseline.json"
ANDROID_NS = "http://schemas.android.com/apk/res/android"


def _load_module():
    spec = importlib.util.spec_from_file_location("official_apk_watch_under_test", str(SCRIPT))
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


MOD = _load_module()


class EndpointCoverageTest(unittest.TestCase):
    def test_declarations_and_candidates_remain_distinct(self):
        paths = ["x/detail/v1", "x/dir/v:version", "x/dir/v2", "x/model/:dr_scene/v1", "x/raw", "x/tab/v1"]
        observed = {"endpoints": paths, "rpcMethods": {p: ["GET"] for p in paths if p != "x/raw"}}
        before = {"endpoints": ["x/detail/v1", "x/dir/v1", "x/model/preload/v1", "x/raw", "x/tab/v", "x/old"]}
        rows = {r["path"]: r for r in MOD.endpoint_coverage(before, observed)}
        self.assertEqual(rows["x/detail/v1"]["status"], "declared")
        self.assertEqual(rows["x/dir/v1"]["evidence"], [{"path": "x/dir/v:version", "methods": ["GET"]}])
        self.assertEqual(rows["x/model/preload/v1"]["status"], "template")
        self.assertEqual(rows["x/tab/v"]["status"], "version_candidate")
        self.assertEqual(rows["x/raw"]["status"], "string_only")
        self.assertEqual(rows["x/old"]["status"], "unresolved")


# ---------------------------------------------------------------------------
# Synthetic fixture builders
# ---------------------------------------------------------------------------


def uleb128(value: int) -> bytes:
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            break
    return bytes(out)


def make_dex(strings: Sequence[str]) -> bytes:
    """Minimal valid-enough DEX containing only a string table (no code/classes)."""
    header = bytearray(0x70)
    header[0:8] = b"dex\n035\x00"
    struct.pack_into("<I", header, 0x24, 0x70)  # header_size
    struct.pack_into("<I", header, 0x28, 0x12345678)  # endian_tag
    ids_off = 0x70
    data_off = ids_off + 4 * len(strings)
    data = bytearray()
    offsets: List[int] = []
    for s in strings:
        offsets.append(data_off + len(data))
        data += uleb128(len(s)) + s.encode("utf-8", "surrogatepass") + b"\x00"
    total = data_off + len(data)
    struct.pack_into("<I", header, 0x20, total)  # file_size
    struct.pack_into("<I", header, 0x38, len(strings))  # string_ids_size
    struct.pack_into("<I", header, 0x3C, ids_off)  # string_ids_off
    ids = b"".join(struct.pack("<I", o) for o in offsets)
    return bytes(header) + ids + bytes(data)


def make_string_pool(strings: Sequence[str], utf8: bool = True) -> bytes:
    data = bytearray()
    offsets: List[int] = []
    for s in strings:
        offsets.append(len(data))
        if utf8:
            raw = s.encode("utf-8")
            assert len(s) < 128 and len(raw) < 128, "fixture pool strings must be short"
            data += bytes([len(s), len(raw)]) + raw + b"\x00"
        else:
            raw = s.encode("utf-16-le")
            data += struct.pack("<H", len(s)) + raw + b"\x00\x00"
    while len(data) % 4:
        data.append(0)
    strings_start = 28 + 4 * len(strings)
    total = strings_start + len(data)
    header = struct.pack(
        "<HHIIIIII",
        0x0001,
        28,
        total,
        len(strings),
        0,
        0x100 if utf8 else 0,
        strings_start,
        0,
    )
    return header + b"".join(struct.pack("<I", o) for o in offsets) + bytes(data)


def make_binary_manifest(
    package: str = "com.phoenix.read",
    version_name: str = "7.5.0.32",
    version_code: int = 75032,
    utf8_pool: bool = True,
) -> bytes:
    strings: List[str] = []
    for s in [
        "manifest",
        "package",
        "versionName",
        "versionCode",
        "android",
        ANDROID_NS,
        package,
        version_name,
    ]:
        if s not in strings:
            strings.append(s)
    idx = {s: i for i, s in enumerate(strings)}

    def str_attr(name: str, ns: int, value: str) -> Tuple[int, int, int, int, int]:
        return (ns, idx[name], idx[value], 0x03, idx[value])

    def int_attr(name: str, ns: int, value: int) -> Tuple[int, int, int, int, int]:
        return (ns, idx[name], 0xFFFFFFFF, 0x10, int(value))

    attrs = [
        str_attr("package", 0xFFFFFFFF, package),
        str_attr("versionName", idx[ANDROID_NS], version_name),
        int_attr("versionCode", idx[ANDROID_NS], version_code),
    ]
    attr_bytes = b"".join(
        struct.pack("<IIIHBBI", ns, name, raw, 8, 0, dtype, data)
        for ns, name, raw, dtype, data in attrs
    )
    attr_ext = struct.pack(
        "<IIHHHHHH",
        0xFFFFFFFF,
        idx["manifest"],
        20,
        20,
        len(attrs),
        0,
        0,
        0,
    )
    start_size = 16 + len(attr_ext) + len(attr_bytes)
    start = (
        struct.pack("<HHI", 0x0102, 16, start_size)
        + struct.pack("<II", 0, 0xFFFFFFFF)
        + attr_ext
        + attr_bytes
    )
    pool = make_string_pool(strings, utf8=utf8_pool)
    total = 8 + len(pool) + len(start)
    return struct.pack("<HHI", 0x0003, 8, total) + pool + start


def make_plain_manifest(
    package: str = "com.phoenix.read",
    version_name: str = "7.5.0.32",
    version_code: int = 75032,
) -> bytes:
    text = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        f'<manifest xmlns:android="{ANDROID_NS}" package="{package}" '
        f'android:versionName="{version_name}" android:versionCode="{version_code}"/>\n'
    )
    return text.encode("utf-8")


def make_apk(
    path: Path,
    *,
    dex_strings: Optional[Sequence[str]] = None,
    version_name: str = "7.5.0.32",
    version_code: int = 75032,
    package: str = "com.phoenix.read",
    manifest: Optional[str] = "binary",
    utf8_pool: bool = True,
    dex_files: Optional[Sequence[Tuple[str, bytes]]] = None,
    entries: Optional[Dict[str, bytes]] = None,
    text_files: Optional[Dict[str, str]] = None,
) -> Path:
    with zipfile.ZipFile(str(path), "w", zipfile.ZIP_DEFLATED) as zf:
        if manifest == "binary":
            zf.writestr(
                "AndroidManifest.xml",
                make_binary_manifest(
                    package=package,
                    version_name=version_name,
                    version_code=version_code,
                    utf8_pool=utf8_pool,
                ),
            )
        elif manifest == "plain":
            zf.writestr(
                "AndroidManifest.xml",
                make_plain_manifest(
                    package=package, version_name=version_name, version_code=version_code
                ),
            )
        elif manifest is None:
            pass
        else:
            raise ValueError("unknown manifest mode")
        if dex_files is None:
            dex_files = (
                [("classes.dex", make_dex(dex_strings))] if dex_strings is not None else []
            )
        for name, data in dex_files:
            zf.writestr(name, data)
        for name, data in (entries or {}).items():
            zf.writestr(name, data)
        for name, text in (text_files or {}).items():
            zf.writestr(name, text.encode("utf-8"))
    return path


def write_json(path: Path, obj: Any) -> None:
    # Write canonical LF bytes so byte-for-byte comparisons are identical on Windows/Linux.
    path.write_bytes(
        (json.dumps(obj, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8")
    )


def write_baseline(path: Path, obj: Any) -> Path:
    write_json(path, obj)
    return path


def small_baseline() -> Dict[str, Any]:
    """A compact baseline that exercises every diff category without the big repo file."""
    return {
        "schemaVersion": 1,
        "kind": "official-apk-watch-baseline",
        "officialVersionName": "7.4.9.32",
        "versionCode": 74932,
        "package": "com.phoenix.read",
        "sha256": None,
        "sha256Scope": "unavailable",
        "profiles": {
            "playback": {"versionCode": "74932", "versionName": "7.4.9.32"},
            "common": {"versionCode": "74532", "versionName": "7.4.5.32"},
        },
        "hosts": ["api5-normal-sinfonlinea.fqnovel.com", "old-only.fqnovel.com"],
        "endpoints": ["reading/bookapi/search/tab/v", "reading/old/path/v1"],
        "signature": {
            "headers": ["x-gorgon"],
            "tokens": ["MetaSec", "OldToken"],
            "artifacts": ["libold_signer.so"],
        },
        "classHints": ["OldClass"],
        "responseFields": ["video_data", "old_field"],
        "responseFieldCandidates": [],
        "pathRoots": ["reading", "novel", "passport", "service"],
        "hostGroups": {},
        "sources": [],
        "notes": [],
    }


TARGET_DEX_STRINGS = [
    "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
    "https://api5-normal-new.fqnovel.com/novel/player/new_pager/v1?x=1",
    "/novel/player/video_model/v1/",
    "x-gorgon",
    "X-Helios",
    "MetaSec",
    "Gorgon",
    "GetVideoModelRequest",
    "video_data",
    "book_data",
    "video_data_list",
    "new_video_data",
    "7.5.0.32",
    "75032",
    "Designer",
    "novel/KmpSearchResultBookTabDelegate",
    "novel/base/cn/Foo",
    "novel/a",
    "service/AbsImageXCertificateApi",
    "novel/skipCard.html",
    "passport/byteacctimg",
    "service/2/device_register/",
    "novel/1/task/foo",
    "reading/ugc/novel_comment/book/v1/",
    "reading/ai_answer_card_stream/v",
    "reading/user/info",
    "reading/base/foo",
]

TARGET_ENDPOINTS = {
    "reading/bookapi/search/tab/v",
    "novel/player/new_pager/v1",
    "novel/player/video_model/v1",
    "passport/byteacctimg",
    "service/2/device_register",
    "novel/1/task/foo",
    "reading/ugc/novel_comment/book/v1",
    "reading/ai_answer_card_stream/v",
    "reading/user/info",
}


def run_cli(*args: Any, cwd: Optional[Path] = None) -> subprocess.CompletedProcess:
    env = dict(os.environ)
    env["PYTHONIOENCODING"] = "utf-8"
    return subprocess.run(
        [sys.executable, str(SCRIPT)] + [str(a) for a in args],
        cwd=str(cwd or REPO),
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=120,
    )


class TempDirTestCase(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="official-apk-watch-test-"))
        self.addCleanup(shutil.rmtree, str(self.tmp), True)


# ---------------------------------------------------------------------------
# Manifest / DEX parsing and helper units
# ---------------------------------------------------------------------------


class ManifestAndDexTests(TempDirTestCase):
    def test_binary_manifest_utf8_and_utf16_pools(self) -> None:
        for utf8_pool in (True, False):
            attrs, strings, fmt = MOD.parse_manifest_bytes(
                make_binary_manifest("com.phoenix.read", "7.5.0.32", 75032, utf8_pool=utf8_pool)
            )
            meta = MOD.metadata_from_attrs(attrs)
            self.assertEqual(fmt, "binary-axml")
            self.assertEqual(
                meta,
                {
                    "versionName": "7.5.0.32",
                    "versionCode": 75032,
                    "package": "com.phoenix.read",
                },
            )
            self.assertIn("manifest", strings)
            self.assertEqual(MOD.metadata_status(meta), "ok")

    def test_plain_xml_manifest(self) -> None:
        attrs, strings, fmt = MOD.parse_manifest_bytes(make_plain_manifest())
        meta = MOD.metadata_from_attrs(attrs)
        self.assertEqual(fmt, "plain-xml")
        self.assertIsNone(strings)
        self.assertEqual(meta["versionName"], "7.5.0.32")
        self.assertEqual(meta["versionCode"], 75032)
        self.assertEqual(meta["package"], "com.phoenix.read")

    def test_metadata_status_and_apktool_fallback(self) -> None:
        self.assertEqual(MOD.metadata_status({"versionName": "1", "versionCode": 1, "package": "p"}), "ok")
        self.assertEqual(MOD.metadata_status({"versionName": "1", "versionCode": None, "package": "p"}), "partial")
        self.assertEqual(MOD.metadata_status({}), "missing")
        yml = "versionInfo:\n  versionCode: '74932'\n  versionName: 7.4.9.32\n"
        parsed = MOD.parse_apktool_yml(yml)
        self.assertEqual(parsed, {"versionCode": 74932, "versionName": "7.4.9.32"})

    def test_dex_string_table_roundtrip(self) -> None:
        strings = ["plain", "中文", "line\nbreak", "video_data", "https://api5-normal-a.fqnovel.com/x"]
        self.assertEqual(MOD.parse_dex_strings(make_dex(strings)), strings)

    def test_mutf8_decoder_handles_nul_and_surrogate_pairs(self) -> None:
        self.assertEqual(MOD._decode_mutf8(b"hi\xc0\x80there"), "hi\x00there")
        # CESU-8 encoding of U+1F600 (two 3-byte surrogates).
        self.assertEqual(MOD._decode_mutf8(b"\xed\xa0\xbd\xed\xb8\x80"), "\U0001f600")

    def test_bad_dex_is_rejected(self) -> None:
        with self.assertRaises(ValueError):
            MOD.parse_dex_strings(b"not a dex")
        with self.assertRaises(ValueError):
            MOD.parse_dex_strings(b"dex\n035\x00" + b"\x00" * 20)


# ---------------------------------------------------------------------------
# Extractor units (no subprocess)
# ---------------------------------------------------------------------------


class ExtractorTests(TempDirTestCase):
    def _acc(self, baseline: Optional[Dict[str, Any]] = None):
        base = MOD.validate_baseline(baseline or small_baseline(), None)
        limits = {"hosts": 100, "endpoints": 100, "field_candidates": 100}
        return MOD.ScanAccumulator(base, limits, base["pathRoots"])

    def test_method_evidence_requires_dex_and_never_includes_query(self):
        acc = self._acc()
        path = "reading/bookapi/search/tab/v"
        acc.add_string("POST /" + path)
        acc.add_text("POST /" + path)
        acc.add_string("POST /" + path + "?dummy=sample", "classes.dex")
        for dex in ("classes3.dex", "classes.dex", "classes3.dex"):
            acc.add_string("$GET /" + path + "/", dex)
        acc.add_string("$POST /novel/player/video_detail/v1/,/novel/player/video_model/v1/", "classes2.dex")
        observed, _, _, _ = acc.finalize()
        self.assertEqual(observed["rpcMethods"][path], ["GET"])
        self.assertEqual(observed["rpcSources"][path], {"GET": ["classes.dex", "classes3.dex"]})
        self.assertEqual(observed["rpcMethods"]["novel/player/video_model/v1"], ["POST"])
        self.assertNotIn("dummy", str(observed["rpcSources"]))

    def test_encoded_separators_do_not_invent_new_hosts(self):
        acc = self._acc()
        for s in ("https%3A%2F%2Freading.snssdk.com%2Ffoo", "https%253A%252F%252Freading.snssdk.com"):
            acc.add_string(s)
        observed, _, _, _ = acc.finalize()
        self.assertEqual(observed["hosts"], ["reading.snssdk.com"])

    def test_templates_cannot_turn_unknown_versions_into_exact_hits(self):
        template = "novel/player/multi_video_detail/:dr_scene/v:version"
        paths = {"endpoints": [template], "rpcMethods": {template: ["POST"]}}
        base = {"endpoints": ["novel/player/multi_video_detail/preload/v1"]}
        self.assertEqual(MOD.endpoint_coverage(base, paths)[0]["status"], "template")

    def test_paths_hosts_profiles_and_noise_filters(self) -> None:
        acc = self._acc()
        for s in TARGET_DEX_STRINGS:
            acc.add_string(s)
        observed, totals, truncated, warnings = acc.finalize()
        self.assertFalse(any(truncated.values()))
        self.assertEqual(
            set(observed["hosts"]),
            {"api5-normal-sinfonlinea.fqnovel.com", "api5-normal-new.fqnovel.com"},
        )
        self.assertEqual(set(observed["endpoints"]), TARGET_ENDPOINTS)
        self.assertEqual(observed["profiles"]["codes"], ["75032"])
        self.assertEqual(observed["profiles"]["versionNames"], ["7.5.0.32"])
        self.assertEqual(
            observed["profiles"]["pairs"], [{"versionCode": "75032", "versionName": "7.5.0.32"}]
        )
        self.assertEqual(observed["signature"]["headers"], ["x-gorgon", "x-helios"])
        self.assertEqual(observed["signature"]["tokens"], ["Gorgon", "Helios", "MetaSec"])
        self.assertEqual(observed["responseFields"], ["book_data", "video_data"])
        self.assertEqual(observed["responseFieldCandidates"], ["new_video_data", "video_data_list"])
        self.assertEqual(observed["classHints"], ["GetVideoModelRequest"])
        self.assertEqual(totals["endpoints"], len(TARGET_ENDPOINTS))
        self.assertFalse(warnings)

    def test_endpoint_normalisation_and_accept_filter(self) -> None:
        accept = MOD.ScanAccumulator(
            MOD.validate_baseline(small_baseline(), None),
            {"hosts": 10, "endpoints": 50, "field_candidates": 10},
            ("reading", "novel", "passport", "service"),
        )
        for s in [
            "https://api5-normal-a.fqnovel.com/reading/bookapi/search/tab/v/?q=1#frag",
            "see /reading/reader/full/v/.",
            "/novel/player/video_detail/v1/",
            "reading/ugc/novel_comment/book/v1/",
            "reading/user/info",
            "novel/1/task/foo",
            "novel/commentapi/comment/list",
            "passport/byteacctimg",
            "service/2/device_register/",
            "reading/ai_answer_card_stream/v",
            "novel/v:version/task/done",
            "novel/commentapi/comment/list/{group_id}/v{version}",
            "novel/KmpSearchResultBookTabDelegate",
            "novel/base/cn/whatever",
            "novel/a",
            "service/AbsImageXCertificateApi",
            "novel/skipCard.html",
            "reading/base/foo",
            "reading/",
            "novel/",
        ]:
            accept.add_string(s)
        observed, _, _, _ = accept.finalize()
        self.assertEqual(
            set(observed["endpoints"]),
            {
                "reading/bookapi/search/tab/v",
                "reading/reader/full/v",
                "novel/player/video_detail/v1",
                "reading/ugc/novel_comment/book/v1",
                "reading/user/info",
                "novel/1/task/foo",
                "novel/commentapi/comment/list",
                "passport/byteacctimg",
                "service/2/device_register",
                "reading/ai_answer_card_stream/v",
                "novel/v:version/task/done",
                "novel/commentapi/comment/list/{group_id}/v{version}",
            },
        )

    def test_host_and_profile_boundaries(self) -> None:
        acc = self._acc()
        for s in [
            "badapi5-normal-x.fqnovel.com.evil.com",
            "notfqnovel.com",
            "https://API5-Normal-HL.FQNOVEL.COM/reading/foo/bar/v1",
            "1749321",
            "749321",
            "7.4.9.32.1",
            "7.4.10.32",
            "741032",
            "7.5.0.32",
            "75032",
        ]:
            acc.add_string(s)
        observed, _, _, _ = acc.finalize()
        self.assertEqual(observed["hosts"], ["api5-normal-hl.fqnovel.com"])
        self.assertEqual(
            set(observed["profiles"]["versionNames"]), {"7.4.10.32", "7.5.0.32"}
        )
        self.assertEqual(set(observed["profiles"]["codes"]), {"741032", "75032"})
        self.assertNotIn("74932", observed["profiles"]["codes"])
        self.assertNotIn("7.4.9.32", observed["profiles"]["versionNames"])

    def test_signature_token_boundary_signer(self) -> None:
        acc = self._acc()
        acc.add_string("Designer")
        observed, _, _, _ = acc.finalize()
        self.assertNotIn("Signer", observed["signature"]["tokens"])
        acc2 = self._acc()
        acc2.add_string("PlayerSigner")
        acc2.add_string("a lowercase signer word")
        observed2, _, _, _ = acc2.finalize()
        self.assertIn("Signer", observed2["signature"]["tokens"])

    def test_candidate_heuristic_is_bounded(self) -> None:
        acc = self._acc()
        for s in [
            "new_video_data",
            "video_data_v2",
            "video_detail_list",
            "aweme_data",
            "some_random_thing",
            "video_data",
            "book_data",
            "reading/bookapi/search/tab/v",
        ]:
            acc.add_string(s)
        observed, _, _, _ = acc.finalize()
        self.assertIn("new_video_data", observed["responseFieldCandidates"])
        self.assertIn("video_data_v2", observed["responseFieldCandidates"])
        self.assertIn("video_detail_list", observed["responseFieldCandidates"])
        self.assertNotIn("aweme_data", observed["responseFieldCandidates"])
        self.assertNotIn("some_random_thing", observed["responseFieldCandidates"])
        self.assertNotIn("video_data", observed["responseFieldCandidates"])
        self.assertNotIn("book_data", observed["responseFieldCandidates"])

    def test_text_scanning_finds_unquoted_values_and_quoted_candidates(self) -> None:
        acc = self._acc()
        acc.add_text(
            'see https://api5-normal-text.fqnovel.com/novel/player/text_path/v1?q=1\n'
            'String f = "new_video_data"; String g = "video_data";\n'
            "headers: x-argus, MetaSec\n"
        )
        observed, _, _, _ = acc.finalize()
        self.assertIn("api5-normal-text.fqnovel.com", observed["hosts"])
        self.assertIn("novel/player/text_path/v1", observed["endpoints"])
        self.assertIn("new_video_data", observed["responseFieldCandidates"])
        self.assertIn("video_data", observed["responseFields"])
        self.assertIn("x-argus", observed["signature"]["headers"])
        self.assertIn("MetaSec", observed["signature"]["tokens"])

    def test_limits_mark_truncation_and_warn(self) -> None:
        base = MOD.validate_baseline(small_baseline(), None)
        acc = MOD.ScanAccumulator(base, {"hosts": 1, "endpoints": 1, "field_candidates": 1}, base["pathRoots"])
        for s in [
            "https://a.fqnovel.com/reading/one/v1",
            "https://b.fqnovel.com/reading/two/v1",
            "new_video_data",
            "video_detail_list",
        ]:
            acc.add_string(s)
        observed, totals, truncated, warnings = acc.finalize()
        self.assertEqual(len(observed["endpoints"]), 1)
        self.assertEqual(totals["endpoints"], 2)
        self.assertTrue(truncated["endpoints"])
        self.assertTrue(truncated["responseFieldCandidates"])
        self.assertEqual(len(observed["hosts"]), 1)
        self.assertTrue(truncated["hosts"])
        self.assertTrue(any("超过上限" in w for w in warnings))


class VersionDiffTests(unittest.TestCase):
    def test_version_levels_direction_and_unknown(self) -> None:
        base = {"officialVersionName": "7.4.9.32", "versionCode": 74932}

        def diff(name, code):
            return MOD.build_version_diff(
                base, {"versionName": name, "versionCode": code}
            )

        d = diff("7.5.0.32", 75032)
        self.assertTrue(d["changed"])
        self.assertEqual((d["level"], d["direction"]), ("minor", "newer"))
        d = diff("7.4.10.32", 741032)
        self.assertEqual((d["level"], d["direction"]), ("patch", "newer"))
        d = diff("7.3.9.32", 73932)
        self.assertEqual((d["level"], d["direction"]), ("minor", "older"))
        d = diff("8.0.0.32", 800032)
        self.assertEqual((d["level"], d["direction"]), ("major", "newer"))
        d = diff("7.4.9.32", 74932)
        self.assertFalse(d["changed"])
        self.assertEqual((d["level"], d["direction"]), ("same", "same"))
        d = diff(None, None)
        self.assertTrue(d["changed"])
        self.assertEqual(d["direction"], "unknown")
        self.assertEqual(d["level"], "unknown")


# ---------------------------------------------------------------------------
# CLI compare tests
# ---------------------------------------------------------------------------


class CompareCliTests(TempDirTestCase):
    def _setup_compare(self):
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        target = make_apk(
            self.tmp / "target-7.5.0.32.apk",
            dex_strings=TARGET_DEX_STRINGS,
            entries={"lib/arm64-v8a/libmetasec_ml.so": b"\x7fELF"},
        )
        report_path = self.tmp / "report.json"
        proc = run_cli(target, "--baseline", base_path, "--json", report_path)
        return base_path, target, report_path, proc

    def test_compare_report_and_diff_classification(self) -> None:
        base_path, target, report_path, proc = self._setup_compare()
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stderr, "")
        report = json.loads(report_path.read_text(encoding="utf-8"))
        raw_sha = hashlib.sha256(target.read_bytes()).hexdigest()

        self.assertEqual(report["schemaVersion"], 1)
        self.assertEqual(report["tool"], "official-apk-watch")
        self.assertEqual(report["mode"], "compare")
        self.assertEqual(report["input"]["kind"], "apk")
        self.assertEqual(report["input"]["sha256"], raw_sha)
        self.assertEqual(report["input"]["sha256Scope"], "file")
        self.assertEqual(report["input"]["memberCount"], 3)  # manifest + classes.dex + libmetasec_ml.so
        self.assertEqual(
            {k: report["apk"][k] for k in ("package", "versionName", "versionCode")},
            {"package": "com.phoenix.read", "versionName": "7.5.0.32", "versionCode": 75032},
        )
        self.assertEqual(report["apk"]["sha256"], raw_sha)
        self.assertEqual(report["apk"]["metadataStatus"], "ok")
        self.assertEqual(report["apk"]["metadataSource"], "AndroidManifest.xml")
        self.assertEqual(report["extraction"]["coverage"], "dex-only")
        self.assertEqual(report["extraction"]["manifest"]["format"], "binary-axml")
        self.assertEqual(
            report["extraction"]["dex"]["files"],
            [{"name": "classes.dex", "bytes": len(make_dex(TARGET_DEX_STRINGS)), "strings": len(TARGET_DEX_STRINGS)}],
        )
        self.assertFalse(report["extraction"]["truncated"]["endpoints"])

        observed = report["observed"]
        self.assertEqual(set(observed["endpoints"]), TARGET_ENDPOINTS)
        self.assertEqual(observed["signature"]["artifacts"], ["libmetasec_ml.so"])
        self.assertEqual(observed["responseFieldCandidates"], ["new_video_data", "video_data_list"])

        diff = report["diff"]
        self.assertTrue(diff["changed"])
        self.assertEqual(diff["version"]["level"], "minor")
        self.assertEqual(diff["version"]["direction"], "newer")
        self.assertEqual(diff["version"]["baselineVersionCode"], 74932)
        self.assertEqual(diff["version"]["targetVersionCode"], 75032)
        self.assertFalse(diff["package"]["changed"])
        self.assertEqual(diff["added"]["hosts"], ["api5-normal-new.fqnovel.com"])
        self.assertEqual(diff["removed"]["hosts"], ["old-only.fqnovel.com"])
        self.assertEqual(diff["removed"]["endpoints"], ["reading/old/path/v1"])
        self.assertEqual(
            diff["added"]["endpoints"], sorted(TARGET_ENDPOINTS - {"reading/bookapi/search/tab/v"})
        )
        self.assertEqual(diff["added"]["profiles"]["codes"], ["75032"])
        self.assertEqual(diff["added"]["profiles"]["versionNames"], ["7.5.0.32"])
        self.assertEqual(
            diff["added"]["profiles"]["pairs"],
            [{"versionCode": "75032", "versionName": "7.5.0.32"}],
        )
        self.assertEqual(diff["removed"]["profiles"]["codes"], ["74532", "74932"])
        self.assertEqual(
            diff["removed"]["profiles"]["versionNames"], ["7.4.5.32", "7.4.9.32"]
        )
        self.assertEqual(
            diff["removed"]["profiles"]["pairs"],
            [
                {"versionCode": "74532", "versionName": "7.4.5.32"},
                {"versionCode": "74932", "versionName": "7.4.9.32"},
            ],
        )
        self.assertEqual(diff["added"]["signature"]["headers"], ["x-helios"])
        self.assertEqual(diff["added"]["signature"]["tokens"], ["Gorgon", "Helios"])
        self.assertEqual(diff["added"]["signature"]["artifacts"], ["libmetasec_ml.so"])
        self.assertEqual(diff["removed"]["signature"]["headers"], [])
        self.assertEqual(diff["removed"]["signature"]["tokens"], ["OldToken"])
        self.assertEqual(diff["removed"]["signature"]["artifacts"], ["libold_signer.so"])
        self.assertEqual(diff["added"]["classHints"], ["GetVideoModelRequest"])
        self.assertEqual(diff["removed"]["classHints"], ["OldClass"])
        self.assertEqual(diff["added"]["responseFields"], ["book_data"])
        self.assertEqual(diff["removed"]["responseFields"], ["old_field"])
        self.assertEqual(
            diff["added"]["responseFieldCandidates"], ["new_video_data", "video_data_list"]
        )
        self.assertEqual(diff["removed"]["responseFieldCandidates"], [])
        self.assertEqual(diff["staleNamedProfiles"], ["common", "playback"])
        self.assertFalse(diff["officialVersionInNamedProfiles"])
        self.assertEqual(
            diff["counts"]["added"]["hosts"], 1
        )
        self.assertEqual(diff["totalAdded"], sum(diff["counts"]["added"].values()))
        self.assertEqual(diff["totalRemoved"], sum(diff["counts"]["removed"].values()))
        self.assertGreater(diff["totalAdded"], 0)
        self.assertGreater(diff["totalRemoved"], 0)

        # Read-only compare must never touch the baseline file.
        self.assertEqual(
            base_path.read_bytes(),
            (json.dumps(small_baseline(), ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8"),
        )

        out = proc.stdout
        self.assertIn("版本: 7.4.9.32 -> 7.5.0.32", out)
        self.assertIn("[新增]", out)
        self.assertIn("[消失]", out)
        self.assertIn("静态字符串线索", out)
        self.assertIn("未联网", out)
        self.assertNotIn("基线已更新", out)

    def test_text_target_metadata_missing_is_explicit(self) -> None:
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        sample = self.tmp / "sample.txt"
        sample.write_text(
            "GET https://api5-normal-text.fqnovel.com/novel/player/text_only/v1\n"
            'x-argus MetaSec "video_data" "new_video_data"\n',
            encoding="utf-8",
        )
        report_path = self.tmp / "report.json"
        proc = run_cli(sample, "--baseline", base_path, "--json", report_path)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["input"]["kind"], "text")
        self.assertIsNone(report["apk"]["versionName"])
        self.assertIsNone(report["apk"]["versionCode"])
        self.assertEqual(report["apk"]["metadataStatus"], "missing")
        self.assertEqual(report["extraction"]["coverage"], "text-only")
        self.assertTrue(any("没有 AndroidManifest.xml" in w for w in report["extraction"]["warnings"]))
        self.assertIn("api5-normal-text.fqnovel.com", report["observed"]["hosts"])
        self.assertIn("novel/player/text_only/v1", report["observed"]["endpoints"])
        self.assertIn("new_video_data", report["observed"]["responseFieldCandidates"])
        self.assertIn("无法比较", proc.stdout)
        self.assertNotIn("-> None", proc.stdout)
        self.assertNotIn("--set-profile playback=None", proc.stdout)
        self.assertFalse(report["diff"]["package"]["changed"])

    def test_missing_manifest_but_valid_dex_still_reports(self) -> None:
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        apk = make_apk(
            self.tmp / "nomanifest.apk",
            manifest=None,
            dex_strings=["video_data", "https://api5-normal-a.fqnovel.com/reading/bookapi/search/tab/v"],
        )
        report_path = self.tmp / "report.json"
        proc = run_cli(apk, "--baseline", base_path, "--json", report_path)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["apk"]["metadataStatus"], "missing")
        self.assertEqual(report["extraction"]["coverage"], "dex-only")
        self.assertTrue(any("没有 AndroidManifest.xml" in w for w in report["extraction"]["warnings"]))
        self.assertEqual(report["observed"]["responseFields"], ["video_data"])

    def test_fail_on_change_exit_code(self) -> None:
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        target = make_apk(self.tmp / "target.apk", dex_strings=TARGET_DEX_STRINGS)
        report_path = self.tmp / "report.json"
        proc = run_cli(target, "--baseline", base_path, "--json", report_path, "--fail-on-change")
        self.assertEqual(proc.returncode, 1)
        self.assertTrue(report_path.exists())

        # No target: baseline-only mode is never a "change".
        proc = run_cli("--baseline", base_path, "--fail-on-change")
        self.assertEqual(proc.returncode, 0, proc.stderr)

        # Mutually exclusive with update mode.
        proc = run_cli(target, "--baseline", base_path, "--update-baseline", "--fail-on-change")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("不能与 --fail-on-change 同时使用", proc.stderr)

    def test_deterministic_report_and_stdout(self) -> None:
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        target = make_apk(
            self.tmp / "target.apk",
            dex_strings=TARGET_DEX_STRINGS,
            text_files={"assets/config.json": '{"video_data": 1, "k": "v"}'},
            entries={"lib/arm64-v8a/libmetasec_ml.so": b"\x7fELF"},
        )
        report_path = self.tmp / "report.json"
        args = [str(target), "--baseline", str(base_path), "--json", str(report_path)]
        proc1 = run_cli(*args, cwd=REPO)
        first_report = report_path.read_bytes()
        first_stdout = proc1.stdout
        self.assertEqual(proc1.returncode, 0, proc1.stderr)
        proc2 = run_cli(*args, cwd=self.tmp)
        self.assertEqual(proc2.returncode, 0, proc2.stderr)
        self.assertEqual(report_path.read_bytes(), first_report)
        self.assertEqual(proc2.stdout, first_stdout)
        self.assertEqual(proc1.stderr, "")
        text = first_report.decode("utf-8")
        for token in ("generatedAt", "generated_at", "timestamp", "createdAt"):
            self.assertNotIn(token, text)
        # The report must not embed the absolute temp paths.
        self.assertNotIn(str(self.tmp), text)
        self.assertEqual(text.count("\r"), 0)


# ---------------------------------------------------------------------------
# Directory / zip / text input modes
# ---------------------------------------------------------------------------


class DirectoryInputTests(TempDirTestCase):
    def _make_dir(self, name="decoded", version_name="7.5.0.32", version_code=75032):
        root = self.tmp / name
        (root / "res").mkdir(parents=True)
        (root / "src" / "demo").mkdir(parents=True)
        (root / "res" / "AndroidManifest.xml").write_bytes(
            make_plain_manifest(version_name=version_name, version_code=version_code)
        )
        (root / "classes.dex").write_bytes(
            make_dex(
                [
                    "https://api5-normal-dir.fqnovel.com/novel/player/dir_dex/v1/",
                    "x-helios",
                    "MetaSec",
                    "video_data",
                ]
            )
        )
        (root / "src" / "demo" / "Foo.java").write_text(
            'class Foo {\n'
            '  String u = "https://api5-normal-src.fqnovel.com/reading/bookapi/dir_java/v1/";\n'
            '  String f = "book_data";\n'
            '  String c = "GetVideoModelRequest";\n'
            '  String p = "7.5.0.32";\n'
            '}\n',
            encoding="utf-8",
        )
        return root

    def test_directory_target_extracts_metadata_dex_and_sources(self) -> None:
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        root = self._make_dir()
        report_path = self.tmp / "report.json"
        proc = run_cli(root, "--baseline", base_path, "--json", report_path)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["input"]["kind"], "directory")
        self.assertEqual(report["input"]["sha256Scope"], "directory-tree")
        self.assertEqual(len(report["input"]["sha256"]), 64)
        self.assertEqual(report["input"]["fileCount"], 3)
        self.assertEqual(report["apk"]["metadataStatus"], "ok")
        self.assertEqual(report["apk"]["versionName"], "7.5.0.32")
        self.assertEqual(report["apk"]["versionCode"], 75032)
        self.assertEqual(report["apk"]["package"], "com.phoenix.read")
        self.assertEqual(report["apk"]["metadataSource"], "res/AndroidManifest.xml")
        self.assertEqual(report["extraction"]["coverage"], "dex+text")
        self.assertEqual(report["extraction"]["dex"]["files"][0]["name"], "classes.dex")
        self.assertEqual(report["extraction"]["text"]["files"], 1)
        observed = report["observed"]
        self.assertEqual(
            set(observed["hosts"]),
            {"api5-normal-dir.fqnovel.com", "api5-normal-src.fqnovel.com"},
        )
        self.assertEqual(
            set(observed["endpoints"]),
            {"novel/player/dir_dex/v1", "reading/bookapi/dir_java/v1"},
        )
        self.assertIn("book_data", observed["responseFields"])
        self.assertIn("x-helios", observed["signature"]["headers"])
        self.assertIn("GetVideoModelRequest", observed["classHints"])
        self.assertEqual(observed["profiles"]["codes"], ["75032"])

        # Tree hash is stable and content-sensitive.
        sha1 = report["input"]["sha256"]
        report_path2 = self.tmp / "report2.json"
        proc2 = run_cli(root, "--baseline", base_path, "--json", report_path2)
        self.assertEqual(proc2.returncode, 0, proc2.stderr)
        self.assertEqual(json.loads(report_path2.read_text(encoding="utf-8"))["input"]["sha256"], sha1)
        (root / "src" / "demo" / "Foo.java").write_text("// changed\n", encoding="utf-8")
        report_path3 = self.tmp / "report3.json"
        proc3 = run_cli(root, "--baseline", base_path, "--json", report_path3)
        self.assertEqual(proc3.returncode, 0, proc3.stderr)
        self.assertNotEqual(
            json.loads(report_path3.read_text(encoding="utf-8"))["input"]["sha256"], sha1
        )

    def test_directory_apktool_yml_fallback(self) -> None:
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        root = self.tmp / "apktool-out"
        (root / "sources").mkdir(parents=True)
        (root / "apktool.yml").write_text(
            "package: com.phoenix.read\n"
            "versionInfo:\n  versionCode: '75032'\n  versionName: 7.5.0.32\n",
            encoding="utf-8",
        )
        (root / "sources" / "Sample.java").write_text(
            'String u = "/reading/bookapi/dir_yaml/v1/";\n', encoding="utf-8"
        )
        report_path = self.tmp / "report.json"
        proc = run_cli(root, "--baseline", base_path, "--json", report_path)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["apk"]["metadataStatus"], "ok")
        self.assertEqual(report["apk"]["versionName"], "7.5.0.32")
        self.assertEqual(report["apk"]["versionCode"], 75032)
        self.assertIn("apktool.yml", report["apk"]["metadataSource"])
        self.assertIn("reading/bookapi/dir_yaml/v1", report["observed"]["endpoints"])

    def test_zip_with_plain_manifest_and_text_assets(self) -> None:
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        apk = make_apk(
            self.tmp / "plain.apk",
            manifest="plain",
            dex_strings=None,
            text_files={
                "assets/config.json": '{"endpoint":"/reading/bookapi/asset_only/v1/","video_data":1}',
            },
        )
        report_path = self.tmp / "report.json"
        proc = run_cli(apk, "--baseline", base_path, "--json", report_path)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["extraction"]["manifest"]["format"], "plain-xml")
        self.assertEqual(report["extraction"]["coverage"], "text-only")
        self.assertEqual(report["apk"]["versionName"], "7.5.0.32")
        self.assertIn("reading/bookapi/asset_only/v1", report["observed"]["endpoints"])
        self.assertIn("video_data", report["observed"]["responseFields"])
        self.assertEqual(report["observed"]["profiles"]["codes"], ["75032"])


# ---------------------------------------------------------------------------
# Update mode
# ---------------------------------------------------------------------------


class UpdateModeTests(TempDirTestCase):
    def _small_target(self, name="target-7.5.0.32.apk", version_code=75032, package="com.phoenix.read"):
        return make_apk(
            self.tmp / name,
            dex_strings=TARGET_DEX_STRINGS,
            version_code=version_code,
            package=package,
            entries={"lib/arm64-v8a/libmetasec_ml.so": b"\x7fELF"},
        )

    def test_update_roundtrip_and_read_only_default(self) -> None:
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        before = base_path.read_bytes()
        target = self._small_target()
        target_sha = hashlib.sha256(target.read_bytes()).hexdigest()
        report_path = self.tmp / "report.json"

        # 1) Compare only: baseline stays byte-identical.
        proc = run_cli(target, "--baseline", base_path, "--json", report_path)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(base_path.read_bytes(), before)

        # 2) Explicit update.
        proc = run_cli(target, "--baseline", base_path, "--json", report_path, "--update-baseline")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("基线已更新", proc.stdout)
        updated_bytes = base_path.read_bytes()
        self.assertNotEqual(updated_bytes, before)
        updated = json.loads(updated_bytes.decode("utf-8"))
        self.assertEqual(updated["officialVersionName"], "7.5.0.32")
        self.assertEqual(updated["versionCode"], 75032)
        self.assertEqual(updated["sha256"], target_sha)
        self.assertEqual(updated["sha256Scope"], "file")
        self.assertEqual(updated["hosts"], ["api5-normal-new.fqnovel.com", "api5-normal-sinfonlinea.fqnovel.com"])
        self.assertEqual(set(updated["endpoints"]), TARGET_ENDPOINTS)
        self.assertEqual(updated["profileWatch"]["codes"], ["75032"])
        self.assertEqual(updated["profileWatch"]["versionNames"], ["7.5.0.32"])
        self.assertEqual(updated["responseFields"], ["book_data", "video_data"])
        self.assertEqual(updated["responseFieldCandidates"], ["new_video_data", "video_data_list"])
        self.assertEqual(updated["classHints"], ["GetVideoModelRequest"])
        self.assertEqual(updated["signature"]["artifacts"], ["libmetasec_ml.so"])
        self.assertEqual(updated["lastUpdate"]["scanKind"], "apk")
        self.assertEqual(updated["lastUpdate"]["dexStringsScanned"], len(TARGET_DEX_STRINGS))
        # Named profile constants are curated; not changed without --set-profile.
        self.assertEqual(
            updated["profiles"],
            {
                "common": {"versionCode": "74532", "versionName": "7.4.5.32"},
                "playback": {"versionCode": "74932", "versionName": "7.4.9.32"},
            },
        )
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["mode"], "update-baseline")
        self.assertTrue(report["update"]["requested"])
        self.assertTrue(report["update"]["applied"])
        self.assertEqual(report["update"]["afterSha256"], hashlib.sha256(updated_bytes).hexdigest())
        self.assertEqual(report["baseline"]["officialVersionName"], "7.4.9.32")  # pre-update
        self.assertEqual(report["baselineAfterUpdate"]["officialVersionName"], "7.5.0.32")

        # 3) Same target now has zero added/removed and no version change.
        proc = run_cli(target, "--baseline", base_path, "--json", report_path, "--fail-on-change")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertFalse(report["diff"]["changed"])
        self.assertEqual(report["diff"]["totalAdded"], 0)
        self.assertEqual(report["diff"]["totalRemoved"], 0)
        self.assertTrue(report["diff"]["version"]["changed"] is False)
        self.assertEqual(base_path.read_bytes(), updated_bytes)

        # 4) Re-running update is an idempotent no-op.
        proc = run_cli(target, "--baseline", base_path, "--json", report_path, "--update-baseline")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertFalse(report["update"]["applied"])
        self.assertIn("无需写入", report["update"]["reason"])
        self.assertEqual(base_path.read_bytes(), updated_bytes)

    def test_set_profile_on_repo_baseline_copy(self) -> None:
        base = json.loads(BASELINE.read_text(encoding="utf-8"))
        base_path = write_baseline(self.tmp / "baseline.json", base)
        target = self._small_target()
        report_path = self.tmp / "report.json"
        proc = run_cli(
            target,
            "--baseline",
            base_path,
            "--json",
            report_path,
            "--update-baseline",
            "--set-profile",
            "playback=7.5.0.32",
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        updated = json.loads(base_path.read_text(encoding="utf-8"))
        self.assertEqual(updated["officialVersionName"], "7.5.0.32")
        self.assertEqual(updated["profiles"]["playback"], {"versionCode": "75032", "versionName": "7.5.0.32"})
        # Other named profile constants are preserved, not guessed.
        for name in ("common", "search", "feed", "comments"):
            self.assertEqual(updated["profiles"][name], base["profiles"][name])
        self.assertEqual(updated["profileWatch"]["codes"], ["75032"])
        self.assertEqual(updated["profileWatch"]["versionNames"], ["7.5.0.32"])
        self.assertEqual(updated["hosts"], ["api5-normal-new.fqnovel.com", "api5-normal-sinfonlinea.fqnovel.com"])

        proc = run_cli(target, "--baseline", base_path, "--json", report_path, "--fail-on-change")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertFalse(report["diff"]["changed"])
        self.assertTrue(report["diff"]["officialVersionInNamedProfiles"])

    def test_update_refuses_downgrade_same_version_and_package_change(self) -> None:
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        before = base_path.read_bytes()
        target = self._small_target()
        report_path = self.tmp / "report.json"

        # Same versionCode but different content (new SHA/inventory): refuse without --force.
        same = make_apk(
            self.tmp / "same-version.apk",
            version_name="7.4.9.32",
            version_code=74932,
            dex_strings=["video_data", "x-gorgon", "7.4.9.32", "74932", "reading/bookapi/search/tab/v"],
        )
        proc = run_cli(same, "--baseline", base_path, "--update-baseline")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("versionCode 与基线相同", proc.stderr)
        self.assertEqual(base_path.read_bytes(), before)

        # Force allows the re-baseline of the same version.
        proc = run_cli(same, "--baseline", base_path, "--update-baseline", "--force", "--json", report_path)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertTrue(report["update"]["applied"])
        base_path.write_bytes(before)  # restore for next guard

        # Older versionCode: refuse without --force.
        old = make_apk(
            self.tmp / "old.apk",
            version_name="7.3.9.32",
            version_code=73932,
            dex_strings=["video_data", "x-gorgon", "7.3.9.32", "73932", "reading/bookapi/search/tab/v"],
        )
        proc = run_cli(old, "--baseline", base_path, "--update-baseline")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("低于基线", proc.stderr)
        self.assertEqual(base_path.read_bytes(), before)

        # Different package: refuse without --force.
        other = make_apk(
            self.tmp / "other-package.apk",
            package="com.example.other",
            dex_strings=TARGET_DEX_STRINGS,
        )
        proc = run_cli(other, "--baseline", base_path, "--update-baseline")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("包名", proc.stderr)
        self.assertEqual(base_path.read_bytes(), before)

    def test_update_requires_metadata_evidence_and_valid_overrides(self) -> None:
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        before = base_path.read_bytes()

        # Plain text target: no metadata -> refuse.
        sample = self.tmp / "sample.txt"
        sample.write_text(
            "https://api5-normal-x.fqnovel.com/reading/bookapi/x/v1\n", encoding="utf-8"
        )
        proc = run_cli(sample, "--baseline", base_path, "--update-baseline")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("缺少完整 APK 元信息", proc.stderr)

        # Manifest-only APK: metadata present but no DEX/text evidence -> refuse.
        metadata_only = make_apk(self.tmp / "metadata-only.apk", dex_strings=None)
        proc = run_cli(metadata_only, "--baseline", base_path, "--update-baseline")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("没有可用的静态扫描内容", proc.stderr)

        # --set-profile requires update mode and must reference an observed profile.
        target = self._small_target()
        proc = run_cli(target, "--baseline", base_path, "--set-profile", "playback=7.5.0.32")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("只能与 --update-baseline", proc.stderr)

        proc = run_cli(
            target, "--baseline", base_path, "--update-baseline", "--set-profile", "playback=9.9.9.32"
        )
        self.assertEqual(proc.returncode, 2)
        self.assertIn("未在目标扫描的 profile 候选中观察到", proc.stderr)

        proc = run_cli(
            target, "--baseline", base_path, "--update-baseline", "--set-profile", "unknown=7.5.0.32"
        )
        self.assertEqual(proc.returncode, 2)
        self.assertIn("profile 名不存在", proc.stderr)

        proc = run_cli(
            target, "--baseline", base_path, "--update-baseline", "--set-profile", "not-a-pair"
        )
        self.assertEqual(proc.returncode, 2)
        self.assertIn("NAME=VERSIONNAME", proc.stderr)

        self.assertEqual(base_path.read_bytes(), before)

    def test_update_no_target_is_usage_error(self) -> None:
        base_path = write_baseline(self.tmp / "baseline.json", small_baseline())
        proc = run_cli("--baseline", base_path, "--update-baseline")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("需要提供待检的 APK", proc.stderr)
        self.assertEqual(base_path.read_bytes(), (json.dumps(small_baseline(), ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8"))


# ---------------------------------------------------------------------------
# Error handling
# ---------------------------------------------------------------------------


class ErrorHandlingTests(TempDirTestCase):
    def test_missing_input_target(self) -> None:
        proc = run_cli(self.tmp / "does-not-exist.apk")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("找不到输入目标", proc.stderr)
        self.assertNotIn("Traceback", proc.stderr)

    def test_corrupt_zip_and_truncated_apk(self) -> None:
        bad = self.tmp / "broken.apk"
        bad.write_bytes(b"PK\x03\x04" + b"\x00" * 40)
        proc = run_cli(bad)
        self.assertEqual(proc.returncode, 2)
        self.assertIn("ZIP/APK", proc.stderr)
        self.assertNotIn("Traceback", proc.stderr)

        truncated = self.tmp / "truncated.apk"
        make_apk(truncated, dex_strings=TARGET_DEX_STRINGS)
        raw = truncated.read_bytes()
        truncated.write_bytes(raw[: len(raw) // 3])
        proc = run_cli(truncated)
        self.assertEqual(proc.returncode, 2)
        self.assertNotIn("Traceback", proc.stderr)

    def test_empty_directory_and_bad_baseline(self) -> None:
        empty = self.tmp / "empty"
        empty.mkdir()
        proc = run_cli(empty)
        self.assertEqual(proc.returncode, 2)
        self.assertIn("目录为空", proc.stderr)

        bad_baseline = self.tmp / "bad-baseline.json"
        bad_baseline.write_text("{not json", encoding="utf-8")
        target = make_apk(self.tmp / "t.apk", dex_strings=TARGET_DEX_STRINGS)
        proc = run_cli(target, "--baseline", bad_baseline)
        self.assertEqual(proc.returncode, 2)
        self.assertIn("不是有效的 UTF-8 JSON", proc.stderr)

        missing_baseline = self.tmp / "nope.json"
        proc = run_cli(target, "--baseline", missing_baseline)
        self.assertEqual(proc.returncode, 2)
        self.assertIn("找不到基线文件", proc.stderr)

    def test_corrupt_dex_errors_but_partial_dex_warns(self) -> None:
        # Valid manifest + only corrupt DEX + no text -> cannot scan -> error.
        all_bad = make_apk(
            self.tmp / "all-bad.apk",
            dex_files=[("classes.dex", b"not a dex file")],
        )
        proc = run_cli(all_bad)
        self.assertEqual(proc.returncode, 2)
        self.assertIn("DEX", proc.stderr)

        # One good DEX plus one corrupt DEX + text: partial scan succeeds with warning.
        partial = make_apk(
            self.tmp / "partial.apk",
            dex_files=[
                ("classes.dex", make_dex(TARGET_DEX_STRINGS)),
                ("classes2.dex", b"corrupt"),
            ],
            text_files={"assets/note.txt": 'x-argus "video_data"'},
        )
        report_path = self.tmp / "partial.json"
        proc = run_cli(partial, "--json", report_path)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        files = [f["name"] for f in report["extraction"]["dex"]["files"]]
        self.assertEqual(files, ["classes.dex"])
        self.assertTrue(any("解析 DEX 失败" in w for w in report["extraction"]["warnings"]))
        self.assertIn("x-argus", report["observed"]["signature"]["headers"])
        self.assertIn("video_data", report["observed"]["responseFields"])

    def test_non_zip_binary_and_usage_switches(self) -> None:
        binary = self.tmp / "junk.bin"
        binary.write_bytes(b"\x00\x01\x02\x03not supported")
        proc = run_cli(binary)
        self.assertEqual(proc.returncode, 2)
        self.assertIn("不支持的文件类型", proc.stderr)

        target = make_apk(self.tmp / "t.apk", dex_strings=TARGET_DEX_STRINGS)
        proc = run_cli(target, "--max-endpoints", "0")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("必须为正整数", proc.stderr)

        proc = run_cli(target, "--set-profile", "playback=7.5.0.32")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("--set-profile 只能与 --update-baseline", proc.stderr)

        proc = run_cli("--help")
        self.assertEqual(proc.returncode, 0)
        self.assertIn("official-apk-watch", proc.stdout)


# ---------------------------------------------------------------------------
# Repo baseline regression (offline)
# ---------------------------------------------------------------------------


class BaselineRegressionTests(TempDirTestCase):
    def setUp(self) -> None:
        super().setUp()
        self.baseline = json.loads(BASELINE.read_text(encoding="utf-8"))
        seed = json.loads((REPO / "docs" / "upstream-server-seed.json").read_text(encoding="utf-8"))
        self.seed = seed
        self.variant = seed["variants"][0]

    def test_baseline_required_metadata_and_profiles(self) -> None:
        b = self.baseline
        self.assertEqual(b["schemaVersion"], 1)
        self.assertEqual(b["kind"], "official-apk-watch-baseline")
        self.assertEqual(b["officialVersionName"], "7.4.9.32")
        self.assertEqual(b["versionCode"], 74932)
        self.assertEqual(b["package"], "com.phoenix.read")
        self.assertEqual(
            b["profiles"],
            {
                "common": {"versionCode": "74532", "versionName": "7.4.5.32"},
                "search": {"versionCode": "72232", "versionName": "7.2.2.32"},
                "feed": {"versionCode": "73532", "versionName": "7.3.5.32"},
                "playback": {"versionCode": "74932", "versionName": "7.4.9.32"},
                "comments": {"versionCode": "74332", "versionName": "7.4.3.32"},
            },
        )
        # Keep the code-side defaults in docs/upstream-server-seed.json in agreement.
        self.assertEqual(b["profiles"], self.variant["profiles"])
        self.assertEqual(b["hostGroups"], self.variant["hosts"])
        self.assertEqual(
            b["profileWatch"],
            {
                "codes": ["72232", "73532", "74332", "74532", "74932"],
                "versionNames": ["7.2.2.32", "7.3.5.32", "7.4.3.32", "7.4.5.32", "7.4.9.32"],
                "pairs": [
                    {"versionCode": "72232", "versionName": "7.2.2.32"},
                    {"versionCode": "73532", "versionName": "7.3.5.32"},
                    {"versionCode": "74332", "versionName": "7.4.3.32"},
                    {"versionCode": "74532", "versionName": "7.4.5.32"},
                    {"versionCode": "74932", "versionName": "7.4.9.32"},
                ],
            },
        )
        # Initial curated baseline: APK hash is intentionally absent (not archived with the repo).
        self.assertIsNone(b["sha256"])
        self.assertEqual(b["sha256Scope"], "unavailable")
        self.assertIsNone(b["lastUpdate"])
        self.assertEqual(b["responseFieldCandidates"], [])

    def test_baseline_matches_code_and_seed_hosts_and_endpoints(self) -> None:
        b = self.baseline
        hosts = set(b["hosts"])
        seed_hosts = {h for group in self.variant["hosts"].values() for h in group}
        self.assertTrue(seed_hosts.issubset(hosts))
        # Hosts hard-coded in the client route layer must all be in the watch pool.
        for rel in (
            "app/src/main/java/com/hongguo/watch/upstream/UpstreamEndpoints.kt",
            "app/src/main/java/com/hongguo/watch/data/AppSourceClient.kt",
        ):
            text = (REPO / rel).read_text(encoding="utf-8")
            for host in MOD.HOST_RE.findall(text.lower()):
                self.assertIn(host, hosts, "%s missing from baseline hosts" % host)
        for host in (
            "api5-normal-sinfonlinea.fqnovel.com",
            "api5-normal-sinfonlineb.fqnovel.com",
            "api5-normal-sinfonlinec.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
            "api5-normal-lq.fqnovel.com",
            "reading.snssdk.com",
            "log5-applog-lf.fqnovel.com",
            "is.snssdk.com",
            "novel.snssdk.com",
            "vas-lf-x.snssdk.com",
        ):
            self.assertIn(host, hosts)

        endpoints = set(b["endpoints"])
        seed_paths = {p.strip("/") for p in self.variant["paths"]}
        self.assertTrue(seed_paths.issubset(endpoints))
        for path in (
            "novel/player/video_model/v1",
            "novel/player/video_detail/v1",
            "novel/player/multi_video_model/v1",
            "reading/bookapi/search/tab/v",
            "reading/bookapi/bookshelf/list/v1",
            "reading/ugc/novel_comment/book/v1",
            "reading/ugc/novel_comment/digg/v1",
            "novel/commentapi/comment/list",
            "service/2/device_register",
            "passport/byteacctimg",
            "reading/user/info",
        ):
            self.assertIn(path, endpoints)
        # Stored paths are normalised (no leading/trailing slash) and deduplicated.
        self.assertEqual(len(b["endpoints"]), len(set(b["endpoints"])))
        for path in b["endpoints"]:
            self.assertEqual(path, MOD.normalize_endpoint(path))
            self.assertFalse(path.startswith("/"))
            self.assertGreaterEqual(len(path.split("/")), 2)

    def test_baseline_signature_classhints_fields_and_sources(self) -> None:
        b = self.baseline
        sig = b["signature"]
        self.assertEqual(
            set(sig["headers"]),
            {"x-argus", "x-gorgon", "x-helios", "x-khronos", "x-ladon", "x-medusa"},
        )
        for token in ("MetaSec", "Signer", "Gorgon", "Argus", "Ladon", "Medusa", "Helios", "Khronos", "Simon"):
            self.assertIn(token, sig["tokens"])
        self.assertIn("libmetasec_ml.so", sig["artifacts"])
        self.assertIn("GetVideoModelRequest", b["classHints"])
        self.assertIn("GetVideoBizParam", b["classHints"])
        self.assertIn("UgcApi_novelCommentDigg", b["classHints"])
        for field in (
            "video_data",
            "video_detail",
            "video_model",
            "video_model_data",
            "video_list",
            "book_data",
            "book_list",
            "series_id",
            "series_id_str",
            "series_title",
            "episode_cnt",
            "followed_cnt",
            "play_url",
            "main_url",
            "backup_url",
            "cursor",
            "has_more",
            "digg_count",
            "comment_id",
            "user_name",
        ):
            self.assertIn(field, b["responseFields"])
        self.assertGreaterEqual(len(b["responseFields"]), 30)
        # Sources referenced by the baseline must exist in this checkout.
        self.assertGreaterEqual(len(b["sources"]), 8)
        for item in b["sources"]:
            ref = item["ref"]
            self.assertTrue((REPO / ref).exists(), "baseline source ref does not exist: %s" % ref)
        # No obvious private material should ever be stored in the baseline.
        text = BASELINE.read_text(encoding="utf-8")
        for forbidden in ("BEGIN PRIVATE KEY", "BEGIN RSA PRIVATE KEY", "Bearer ", "password=", "cookie="):
            self.assertNotIn(forbidden, text)

    def test_isolated_75132_profiles_match_the_candidate_only(self) -> None:
        path = HERE / "official-apk-baseline-75132-qa.json"
        baseline = MOD.validate_baseline(json.loads(path.read_text(encoding="utf-8")), path)
        fixture = REPO / "app/src/test/resources/upstream-75132-isolated-five.json"
        candidate = json.loads(fixture.read_text(encoding="utf-8"))
        self.assertEqual(candidate, json.loads((REPO / "docs/upstream-75132-qa-draft.json").read_text(encoding="utf-8")))
        variants = candidate["variants"]
        self.assertEqual(baseline["versionCode"], 75132)
        self.assertEqual(baseline["officialVersionName"], "7.5.1.32")
        self.assertEqual(baseline["endpoints"], self.baseline["endpoints"])
        self.assertEqual(baseline["hostGroups"], self.baseline["hostGroups"])
        self.assertEqual(baseline["profiles"], variants[1]["profiles"])
        self.assertEqual(set(baseline["profiles"]), {"common", "search", "feed", "playback", "comments"})
        for value in baseline["profiles"].values():
            self.assertEqual(value, {"versionCode": "75132", "versionName": "7.5.1.32"})
        self.assertEqual((variants[1]["minVersionCode"], variants[1]["maxVersionCode"]), (86, 86))
        self.assertEqual(variants[2]["profiles"], self.variant["profiles"])
        self.assertEqual(variants[0]["profiles"], self.variant["profiles"])

    def test_repo_baseline_only_cli(self) -> None:
        report_path = self.tmp / "baseline-only.json"
        proc = run_cli("--baseline", BASELINE, "--json", report_path)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("当前基线", proc.stdout)
        self.assertIn("7.4.9.32", proc.stdout)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        self.assertEqual(report["mode"], "baseline-only")
        self.assertIsNone(report["input"])
        self.assertIsNone(report["diff"])
        self.assertEqual(report["baseline"]["versionCode"], 74932)
        self.assertEqual(report["baseline"]["officialVersionName"], "7.4.9.32")

    def test_repo_baseline_against_synthetic_7_5_0_32(self) -> None:
        base_copy = self.tmp / "baseline.json"
        base_copy.write_bytes(BASELINE.read_bytes())
        base_before = base_copy.read_bytes()
        target = make_apk(
            self.tmp / "official-7.5.0.32.apk",
            dex_strings=[
                "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
                "https://api5-normal-new.fqnovel.com/novel/player/new_pager/v1/",
                "x-argus",
                "x-helios",
                "MetaSec",
                "GetVideoModelRequest",
                "video_data",
                "video_model",
                "new_video_data",
                "7.5.0.32",
                "75032",
            ],
            entries={"lib/arm64-v8a/libmetasec_ml.so": b"\x7fELF"},
        )
        report_path = self.tmp / "report.json"
        proc = run_cli(target, "--baseline", base_copy, "--json", report_path)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(base_copy.read_bytes(), base_before)
        report = json.loads(report_path.read_text(encoding="utf-8"))
        diff = report["diff"]
        self.assertTrue(diff["version"]["changed"])
        self.assertEqual(diff["version"]["level"], "minor")
        self.assertEqual(diff["version"]["direction"], "newer")
        self.assertIn("api5-normal-new.fqnovel.com", diff["added"]["hosts"])
        self.assertIn("novel/player/new_pager/v1", diff["added"]["endpoints"])
        self.assertIn("75032", diff["added"]["profiles"]["codes"])
        self.assertIn("7.5.0.32", diff["added"]["profiles"]["versionNames"])
        self.assertIn("x-helios", report["observed"]["signature"]["headers"])
        # The six signature headers and the common response fields are already in the rich
        # curated baseline, so they must not be reported as newly added.
        self.assertEqual(diff["added"]["signature"]["headers"], [])
        self.assertIn("new_video_data", diff["added"]["responseFieldCandidates"])
        # A handful of removals is expected: that is the curated-baseline drift hint.
        self.assertGreater(diff["totalRemoved"], 0)
        self.assertIn("提示：命名 profiles 尚未包含目标官方版本", proc.stdout.replace("提示: ", "提示："))
        self.assertIn("playback=7.5.0.32", proc.stdout)

    def test_repo_baseline_against_smaller_7_3_9_32_marked_older(self) -> None:
        base_copy = self.tmp / "baseline.json"
        base_copy.write_bytes(BASELINE.read_bytes())
        target = make_apk(
            self.tmp / "official-7.3.9.32.apk",
            version_name="7.3.9.32",
            version_code=73932,
            dex_strings=[
                "https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
                "x-argus",
                "MetaSec",
                "video_data",
                "7.3.9.32",
                "73932",
            ],
        )
        proc = run_cli(target, "--baseline", base_copy)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("较旧", proc.stdout)
        self.assertIn("7.4.9.32 -> 7.3.9.32", proc.stdout)
        # A slightly different target must not be allowed to silently overwrite the baseline.
        proc = run_cli(target, "--baseline", base_copy, "--update-baseline")
        self.assertEqual(proc.returncode, 2)
        self.assertIn("低于基线", proc.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
