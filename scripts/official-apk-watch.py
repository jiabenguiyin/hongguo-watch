#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""官方红果 Android APK 接口基线巡检（离线、Python 3 标准库）。

用法（在仓库根目录或任意目录均可；脚本会按自身位置寻找基线 JSON）：

    python scripts/official-apk-watch.py <官方APK|zip归档|解包目录|dex|文本>
    python scripts/official-apk-watch.py <目标> --json report.json
    python scripts/official-apk-watch.py <目标> --update-baseline
    python scripts/official-apk-watch.py            # 只打印当前基线摘要

设计边界：
  * 只做静态巡检：不联网、不请求官方业务接口、不安装/运行 APK、不反编译、不修改客户端代码；
  * APK/zip 用 zipfile 读取；DEX 只读字符串表（不执行、不校验字节码）；AndroidManifest.xml
    用内置的轻量二进制 AXML 解析器（或普通 XML）读取 versionName/versionCode/package；
  * 已解包目录（jadx/apktool 输出或任意源码/文本目录）也可扫描，但不会执行任何代码；
  * 静态字符串线索不等于协议可用或 schema 已确认，必须再用实机和契约测试验证；
  * 默认只读比较；只有显式 --update-baseline 才写回基线 JSON。
"""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import os
import re
import struct
import sys
import tempfile
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from typing import Any, Dict, Iterator, List, Optional, Sequence, Set, Tuple

TOOL_NAME = "official-apk-watch"
TOOL_VERSION = "1.1.0"
REPORT_SCHEMA_VERSION = 1
DEFAULT_BASELINE = Path(__file__).resolve().parent / "official-apk-baseline.json"

DISCLAIMER = (
    "本工具只做离线静态巡检：不联网、不请求官方接口、不修改应用代码、不绕过授权；"
    "静态字符串线索不等于协议可用，必须经过实机与契约测试验证。"
)

DEFAULT_PATH_ROOTS = ("novel", "passport", "reading", "service")
HOST_SUFFIXES = ("fqnovel.com", "snssdk.com")

BUILTIN_SIGNATURE_HEADERS = (
    "x-argus",
    "x-gorgon",
    "x-helios",
    "x-khronos",
    "x-ladon",
    "x-medusa",
)
BUILTIN_SIGNATURE_TOKENS = (
    "Argus",
    "Gorgon",
    "Helios",
    "Khronos",
    "Ladon",
    "Medusa",
    "MetaSec",
    "Signer",
    "Simon",
)
# 产物文件名关键字：libmetasec_ml.so 等。此处只用于按文件名收集线索，不判定其安全性/有效性。
SIGNATURE_ARTIFACT_HINTS = (
    "metasec",
    "gorgon",
    "argus",
    "ladon",
    "medusa",
    "helios",
    "khronos",
    "signer",
    "signature",
)
BUILTIN_CLASS_HINTS = (
    "DiggRequest",
    "GetVideoBizParam",
    "GetVideoModelRequest",
    "UgcApi_novelCommentDigg",
)
BUILTIN_RESPONSE_FIELDS = (
    "backup_url",
    "book_data",
    "book_list",
    "book_name",
    "chapter_number",
    "codec_type",
    "comment",
    "comment_id",
    "common_list_info",
    "cover_url",
    "cursor",
    "data_list",
    "definition",
    "digg_count",
    "episode_cnt",
    "final_score_v2",
    "followed_cnt",
    "has_more",
    "main_url",
    "play_url",
    "read_count",
    "score",
    "series_id",
    "series_id_str",
    "series_intro",
    "series_title",
    "user_name",
    "video_data",
    "video_detail",
    "video_duration",
    "video_id",
    "video_list",
    "video_meta",
    "video_model",
    "video_model_data",
    "vid",
    "vid_index",
)

# 响应字段候选启发式：只用于提示“可能的新响应字段”，不等同于确认 schema。
# 候选必须"沿用基线条目前缀 + 基线常见字段后缀"；基线没有的家族（例如 audio_*）不会
# 被自动倒进来。这样能把全量 DEX 里的数万个 snake_case 标识压缩到可人工复核的规模。
CANDIDATE_SUFFIXES = (
    "_data",
    "_detail",
    "_list",
    "_list_info",
    "_model",
    "_model_data",
    "_meta",
    "_cnt",
    "_count",
    "_duration",
    "_intro",
    "_title",
    "_score_v2",
    "_url",
)

# 路径筛选：只保留像 HTTP 接口的路径，过滤 DEX 里的类名/页面路由（如 novel/base/cn/...、
# novel/a、service/AbsImageXCertificateApi）。规则按 7.4.9.32 同族 APK 的字符串形态校准：
# 有版本段（v/v1/v:version/v{version}…）或核心 API 命名空间，且没有大写/单字母噪声段。
ENDPOINT_VERSION_RE = re.compile(r"^v(?:\d+|:[\w-]+|\{[\w-]+\})?$")
ENDPOINT_CORE_SEGMENTS = {
    "bookapi",
    "player",
    "commentapi",
    "reader",
    "crypt",
    "distribution",
    "user",
    "ugc",
}
ENDPOINT_NON_API_SUFFIXES = (".html", ".js", ".css", ".png", ".jpg", ".jpeg", ".gif", ".svg", ".webp")

# 大小与扫描预算（全部保守有界，防止误传大目录/压缩炸弹耗尽内存）。
MAX_DEX_FILE_BYTES = 256 * 1024 * 1024
MAX_DEX_FILES = 128
MAX_MANIFEST_BYTES = 16 * 1024 * 1024
MAX_TEXT_FILE_BYTES = 4 * 1024 * 1024
MAX_TEXT_TOTAL_BYTES = 128 * 1024 * 1024
MAX_TEXT_FILES = 20000
MAX_TEXT_TARGET_BYTES = 64 * 1024 * 1024
MAX_ZIP_ENTRIES = 500000
MAX_WALK_FILES = 200000

DEFAULT_MAX_HOSTS = 500
DEFAULT_MAX_ENDPOINTS = 4000
DEFAULT_MAX_FIELD_CANDIDATES = 600

TEXT_EXTENSIONS = {
    ".json",
    ".xml",
    ".txt",
    ".properties",
    ".js",
    ".mjs",
    ".html",
    ".htm",
    ".css",
    ".md",
    ".yml",
    ".yaml",
    ".smali",
    ".kt",
    ".java",
    ".kts",
    ".gradle",
    ".csv",
    ".tsv",
    ".cfg",
    ".ini",
    ".conf",
    ".sql",
}

HOST_RE = re.compile(
    r"(?i)(?<![a-z0-9.\-])(?:[a-z0-9](?:[a-z0-9\-]{0,61}[a-z0-9])?\.)*"
    r"(?:fqnovel|snssdk)\.com(?![a-z0-9.\-])"
)
PROFILE_CODE_RE = re.compile(r"(?<![0-9])(7[0-9]{2,5}32)(?![0-9])")
PROFILE_VERSION_NAME_RE = re.compile(r"(?<![\d.])(7\.\d{1,3}\.\d{1,3}\.32)(?![\d.])")
SIGNER_WORD_RE = re.compile(r"(?<![a-z])signer(?![a-z])")
FIELD_CANDIDATE_RE = re.compile(r"^[a-z][a-z0-9]*(?:_[a-z0-9]+)+$")
QUOTED_LITERAL_RE = re.compile(
    r'"((?:[^"\\\r\n]|\\.){1,400})"|\'((?:[^\'\\\r\n]|\\.){1,400})\''
)
ANDROID_NS = "http://schemas.android.com/apk/res/android"


class WatchError(Exception):
    """User-facing error: clear message, exit code 2, no traceback."""


# ---------------------------------------------------------------------------
# Small utilities
# ---------------------------------------------------------------------------


def eprint(*args: Any) -> None:
    print(*args, file=sys.stderr)


def canonical_json_bytes(obj: Any) -> bytes:
    return (json.dumps(obj, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def atomic_write_bytes(path: Path, data: bytes) -> None:
    path = Path(path)
    parent = path.parent
    if not parent.exists():
        parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix="." + path.name + ".", suffix=".tmp", dir=str(parent))
    try:
        with os.fdopen(fd, "wb") as fh:
            fh.write(data)
            fh.flush()
            os.fsync(fh.fileno())
        os.replace(tmp_name, str(path))
    except Exception:
        try:
            os.unlink(tmp_name)
        except OSError:
            pass
        raise


def _local_name(value: str) -> str:
    return value.rsplit("}", 1)[-1]


def normalize_endpoint(raw: str) -> str:
    """Normalise a static endpoint literal to ``root/.../leaf`` (no leading/trailing slash)."""
    s = raw.strip().strip("\"'`,;")
    if "://" in s:
        rest = s.split("://", 1)[1]
        if "/" in rest:
            s = rest.split("/", 1)[1]
        else:
            return ""
    s = s.split("?", 1)[0].split("#", 1)[0]
    s = s.strip().strip("\"'`,;")
    s = s.lstrip("/")
    s = re.sub(r"/{2,}", "/", s)
    # Trailing punctuation may follow a trailing slash in prose ("…/v/."). Loop until stable.
    for _ in range(2):
        s = s.rstrip(".,;:")
        s = s.rstrip("/")
    return s


def decode_text_bytes(data: bytes) -> str:
    """Best-effort text decoding for jadx/apktool sources, assets JSON and text samples."""
    if data.startswith(b"\xff\xfe") or data.startswith(b"\xfe\xff"):
        try:
            return data.decode("utf-16")
        except UnicodeDecodeError:
            pass
    if data.startswith(b"\xef\xbb\xbf"):
        try:
            return data.decode("utf-8-sig")
        except UnicodeDecodeError:
            pass
    for enc in ("utf-8", "gb18030"):
        try:
            return data.decode(enc)
        except UnicodeDecodeError:
            pass
    return data.decode("utf-8", "replace")


def _looks_texty(data: bytes) -> bool:
    if data.startswith(b"\xff\xfe") or data.startswith(b"\xfe\xff"):
        return True
    return b"\x00" not in data[:8192]


def _decode_mutf8(raw: bytes) -> str:
    """Decode DEX MUTF-8 (CESU-8 surrogates, C0 80 NUL) to a Python string."""
    if b"\xc0\x80" in raw:
        raw = raw.replace(b"\xc0\x80", b"\x00")
    try:
        return raw.decode("utf-8")
    except UnicodeDecodeError:
        pass
    try:
        # Android encodes supplementary characters as two CESU-8 surrogates.
        s = raw.decode("utf-8", "surrogatepass")
        return s.encode("utf-16-le", "surrogatepass").decode("utf-16-le", "replace")
    except Exception:
        return raw.decode("utf-8", "replace")


# ---------------------------------------------------------------------------
# AndroidManifest.xml: binary AXML (stdlib only) and plain XML
# ---------------------------------------------------------------------------


def _decode_pool_string(data: bytes, pos: int, limit: int, utf8: bool) -> str:
    if pos >= limit:
        return ""
    if utf8:
        b = data[pos]
        pos += 1
        if b & 0x80:
            if pos >= limit:
                return ""
            _len = ((b & 0x7F) << 8) | data[pos]
            pos += 1
        else:
            _len = b
        b = data[pos]
        pos += 1
        if b & 0x80:
            if pos >= limit:
                return ""
            byte_len = ((b & 0x7F) << 8) | data[pos]
            pos += 1
        else:
            byte_len = b
        raw = data[pos : min(pos + byte_len, limit)]
        return _decode_mutf8(raw)
    if pos + 2 > limit:
        return ""
    n = struct.unpack_from("<H", data, pos)[0]
    pos += 2
    if n & 0x8000:
        if pos + 2 > limit:
            return ""
        n = ((n & 0x7FFF) << 16) | struct.unpack_from("<H", data, pos)[0]
        pos += 2
    raw = data[pos : min(pos + n * 2, limit)]
    return raw.decode("utf-16-le", "replace")


def parse_string_pool(data: bytes, chunk_off: int) -> List[str]:
    if chunk_off + 28 > len(data):
        raise ValueError("string pool 头部越界")
    ctype, header_size, chunk_size = struct.unpack_from("<HHI", data, chunk_off)
    if ctype != 0x0001:
        raise ValueError("chunk 不是 string pool")
    if chunk_size < 28 or chunk_off + chunk_size > len(data):
        raise ValueError("string pool 大小非法")
    string_count, _style_count, flags, strings_start, _styles_start = struct.unpack_from(
        "<IIIII", data, chunk_off + 8
    )
    if string_count > 5_000_000:
        raise ValueError("string pool 条目过多")
    offsets_start = chunk_off + header_size
    end = chunk_off + chunk_size
    if header_size < 28 or offsets_start + string_count * 4 > end:
        raise ValueError("string pool 偏移表越界")
    utf8 = bool(flags & 0x100)
    base = chunk_off + strings_start
    out: List[str] = []
    for i in range(string_count):
        rel = struct.unpack_from("<I", data, offsets_start + i * 4)[0]
        pos = base + rel
        if pos < chunk_off or pos >= end:
            out.append("")
            continue
        try:
            out.append(_decode_pool_string(data, pos, end, utf8))
        except Exception:
            out.append("")
    return out


def _axml_attr_value(rawv: int, dtype: int, dv: int, strings: Sequence[str]) -> Optional[str]:
    if dtype == 0x03:  # TYPE_STRING
        if dv < len(strings):
            return strings[dv]
        if rawv != 0xFFFFFFFF and rawv < len(strings):
            return strings[rawv]
        return None
    if dtype in (0x10, 0x11, 0x12):  # INT_DEC / INT_HEX / INT_BOOLEAN
        return str(dv)
    if rawv != 0xFFFFFFFF and rawv < len(strings):
        return strings[rawv]
    if dv < len(strings):
        return strings[dv]
    return None


def parse_binary_manifest(data: bytes) -> Tuple[Dict[str, str], List[str]]:
    """Parse the root <manifest> attributes from Android binary XML (AXML)."""
    if len(data) < 8:
        raise ValueError("AXML 过短")
    ctype, header_size, total_size = struct.unpack_from("<HHI", data, 0)
    if ctype != 0x0003:  # RES_XML_TYPE
        raise ValueError("不是 Android 二进制 XML")
    end = len(data) if total_size == 0 else min(len(data), total_size)
    if header_size < 8 or header_size > end:
        raise ValueError("AXML 文件头非法")
    strings: List[str] = []
    attrs: Dict[str, str] = {}
    found = False
    pos = header_size
    while pos + 8 <= end:
        ct, _hs, cs = struct.unpack_from("<HHI", data, pos)
        if cs < 8 or pos + cs > end:
            raise ValueError("AXML chunk 越界")
        if ct == 0x0001:  # RES_STRING_POOL_TYPE
            strings = parse_string_pool(data, pos)
        elif ct == 0x0102 and not found:  # RES_XML_START_ELEMENT_TYPE
            body = pos + 16
            if body + 20 <= pos + cs:
                _ns_idx, name_idx = struct.unpack_from("<II", data, body)
                attr_start, attr_size, attr_count, _id_idx, _class_idx, _style_idx = struct.unpack_from(
                    "<HHHHHH", data, body + 8
                )
                name = strings[name_idx] if name_idx < len(strings) else ""
                if name == "manifest":
                    if attr_size < 20:
                        attr_size = 20
                    abase = body + attr_start
                    for i in range(attr_count):
                        apos = abase + i * attr_size
                        if apos + 20 > pos + cs:
                            break
                        _ans, aname, rawv, _vsize, _res0, dtype, dv = struct.unpack_from(
                            "<IIIHBBI", data, apos
                        )
                        aname_s = strings[aname] if aname < len(strings) else ""
                        if not aname_s:
                            continue
                        value = _axml_attr_value(rawv, dtype, dv, strings)
                        if value is not None and aname_s not in attrs:
                            attrs[aname_s] = value
                    found = True
                    break
        pos += cs
    if not found:
        raise ValueError("AXML 中未找到 <manifest> 元素")
    return attrs, strings


def parse_plain_manifest(data: bytes) -> Tuple[Dict[str, str], str]:
    text = decode_text_bytes(data).lstrip("\ufeff")
    root = ET.fromstring(text)
    if _local_name(root.tag) != "manifest":
        raise ValueError("XML 根元素不是 <manifest>")
    attrs: Dict[str, str] = {}
    for key, value in root.attrib.items():
        attrs[_local_name(key)] = value
    return attrs, text


def parse_manifest_bytes(data: bytes) -> Tuple[Dict[str, str], Optional[List[str]], str]:
    """Return (attrs, axml_string_pool_or_None, format)."""
    stripped = data.lstrip(b"\xef\xbb\xbf \t\r\n")
    if stripped.startswith(b"<"):
        attrs, _text = parse_plain_manifest(data)
        return attrs, None, "plain-xml"
    try:
        attrs, strings = parse_binary_manifest(data)
        return attrs, strings, "binary-axml"
    except Exception:
        if b"<manifest" in data[: 1024 * 1024]:
            attrs, _text = parse_plain_manifest(data)
            return attrs, None, "plain-xml"
        raise


def metadata_from_attrs(attrs: Dict[str, Any]) -> Dict[str, Any]:
    version_name = attrs.get("versionName")
    version_code_raw = attrs.get("versionCode")
    package = attrs.get("package")
    version_name_s = str(version_name).strip() if version_name is not None else None
    package_s = str(package).strip() if package is not None else None
    version_code: Optional[int] = None
    if version_code_raw is not None:
        try:
            version_code = int(str(version_code_raw).strip(), 0)
        except (TypeError, ValueError):
            version_code = None
    return {
        "versionName": version_name_s or None,
        "versionCode": version_code,
        "package": package_s or None,
    }


def metadata_status(meta: Dict[str, Any]) -> str:
    present = [k for k in ("versionName", "versionCode", "package") if meta.get(k) is not None]
    if len(present) == 3:
        return "ok"
    if present:
        return "partial"
    return "missing"


def parse_apktool_yml(text: str) -> Dict[str, Any]:
    """Extract versionCode/versionName from an apktool.yml without PyYAML."""
    block = text
    m = re.search(r"(?ms)^versionInfo:\s*\n((?:[ \t]+.*(?:\n|$))+)", text)
    if m:
        block = m.group(1)
    out: Dict[str, Any] = {}
    for key in ("versionCode", "versionName"):
        mm = re.search(
            r"^[ \t]*" + re.escape(key) + r":[ \t]*(?:'([^'\r\n]+)'|\"([^\"\r\n]+)\"|([^#\r\n]+))",
            block,
            re.M,
        )
        if mm:
            value = next((g for g in mm.groups() if g is not None), "").strip()
            if value:
                out[key] = value
    if "versionCode" in out:
        try:
            out["versionCode"] = int(str(out["versionCode"]).strip())
        except ValueError:
            pass
    m = re.search(
        r"^[ \t]*package:[ \t]*(?:'([^'\r\n]+)'|\"([^\"\r\n]+)\"|([^#\r\n]+))", text, re.M
    )
    if m:
        package = next((g for g in m.groups() if g is not None), "").strip()
        if package:
            out["package"] = package
    return out


# ---------------------------------------------------------------------------
# DEX string table (no bytecode execution / no disassembly)
# ---------------------------------------------------------------------------


def _read_uleb128(data: bytes, pos: int) -> Tuple[int, int]:
    result = 0
    shift = 0
    for _ in range(5):
        if pos >= len(data):
            raise ValueError("uleb128 越界")
        b = data[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if (b & 0x80) == 0:
            return result, pos
        shift += 7
    raise ValueError("uleb128 过长")


def parse_dex_strings(data: bytes) -> List[str]:
    """Read the DEX string_ids/string_data table only (static strings, no execution)."""
    if len(data) < 0x70 or not data.startswith(b"dex\n") or data[7:8] != b"\x00":
        raise ValueError("不是有效的 DEX 文件（magic/长度不符）")
    string_ids_size = struct.unpack_from("<I", data, 0x38)[0]
    string_ids_off = struct.unpack_from("<I", data, 0x3C)[0]
    if string_ids_size > 20_000_000:
        raise ValueError("DEX string_ids 数量异常")
    if string_ids_size == 0:
        return []
    if string_ids_off < 0x70 or string_ids_off + string_ids_size * 4 > len(data):
        raise ValueError("DEX string_ids 越界")
    out: List[str] = []
    for i in range(string_ids_size):
        off = struct.unpack_from("<I", data, string_ids_off + i * 4)[0]
        if off >= len(data):
            raise ValueError("DEX string_data_off 越界")
        _utf16_len, pos = _read_uleb128(data, off)
        end = data.find(b"\x00", pos)
        if end < 0:
            raise ValueError("DEX 字符串缺少 NUL 终止符")
        out.append(_decode_mutf8(data[pos:end]))
    return out


# ---------------------------------------------------------------------------
# Static extraction
# ---------------------------------------------------------------------------


class ScanAccumulator:
    """Collects only matched candidate strings, never a full copy of DEX strings."""

    def __init__(
        self,
        baseline: Dict[str, Any],
        limits: Dict[str, int],
        path_roots: Sequence[str],
    ) -> None:
        self.limits = limits
        self.path_roots = sorted(set(path_roots) | set(DEFAULT_PATH_ROOTS), key=len, reverse=True)
        path_alt = "|".join(re.escape(r) for r in self.path_roots)
        self.path_re = re.compile(
            r"(?<![A-Za-z0-9_\-])(?:[Hh][Tt][Tt][Pp][Ss]?://[A-Za-z0-9.\-]+(?::\d+)?)?/?"
            r"(?:(?:" + path_alt + r")/)[A-Za-z0-9_\-./:{}]+"
        )
        self.path_probes = tuple(r + "/" for r in self.path_roots)

        sig = baseline.get("signature") if isinstance(baseline.get("signature"), dict) else {}
        baseline_headers = {str(x).strip().lower() for x in sig.get("headers", []) if str(x).strip()}
        self.header_watch = sorted(set(BUILTIN_SIGNATURE_HEADERS) | baseline_headers)
        baseline_tokens = {str(x).strip() for x in sig.get("tokens", []) if str(x).strip()}
        self.token_watch = sorted(set(BUILTIN_SIGNATURE_TOKENS) | baseline_tokens)
        self._token_probe = re.compile(
            "|".join(re.escape(t.lower()) for t in sorted(self.token_watch, key=len, reverse=True))
        )
        baseline_artifacts = {
            str(x).replace("\\", "/").rsplit("/", 1)[-1].strip().lower()
            for x in sig.get("artifacts", [])
            if str(x).strip()
        }
        self.artifact_watch = sorted(baseline_artifacts)
        baseline_classes = {str(x).strip() for x in baseline.get("classHints", []) if str(x).strip()}
        self.class_hints_watch = sorted(set(BUILTIN_CLASS_HINTS) | baseline_classes)
        baseline_fields = {str(x).strip() for x in baseline.get("responseFields", []) if str(x).strip()}
        self.field_watch = sorted(set(BUILTIN_RESPONSE_FIELDS) | baseline_fields)
        self.field_watch_set = set(self.field_watch)
        self.field_re = re.compile(
            r"(?<![A-Za-z0-9_])(?:"
            + "|".join(re.escape(f) for f in sorted(self.field_watch, key=len, reverse=True))
            + r")(?![A-Za-z0-9_])"
        )
        # 候选字段族：沿用基线字段的第一段前缀（video_/book_/...）与常见响应后缀。
        self.candidate_prefixes = tuple(
            sorted({f.split("_", 1)[0] + "_" for f in self.field_watch if "_" in f})
        )
        # 也接纳"基线字段 + 修饰词"的变体（new_video_data、video_detail_v2），
        # 只用足够长的字段，避免 comment/score 这类短词把噪声放大。
        self.candidate_related_fields = tuple(f for f in self.field_watch if len(f) >= 10)

        self.hosts: Set[str] = set()
        self.endpoints: Set[str] = set()
        self.rpc_methods: Dict[str, Set[str]] = {}
        self.rpc_sources: Dict[str, Dict[str, Set[str]]] = {}
        self.profile_codes: Set[str] = set()
        self.profile_names: Set[str] = set()
        self.signature_headers: Set[str] = set()
        self.signature_tokens: Set[str] = set()
        self.signature_artifacts: Set[str] = set()
        self.class_hints: Set[str] = set()
        self.response_fields: Set[str] = set()
        self.field_candidates: Set[str] = set()

    def add_artifact_name(self, name: str) -> None:
        base = name.replace("\\", "/").rsplit("/", 1)[-1].strip().lower()
        if not base:
            return
        if base in self.artifact_watch or any(hint in base for hint in SIGNATURE_ARTIFACT_HINTS):
            self.signature_artifacts.add(base)

    def _maybe_candidate(self, name: str) -> None:
        if not (4 <= len(name) <= 48):
            return
        if name in self.field_watch_set or name in self.field_candidates:
            return
        if not FIELD_CANDIDATE_RE.match(name):
            return
        family_match = name.startswith(self.candidate_prefixes) and name.endswith(
            CANDIDATE_SUFFIXES
        )
        related_match = any(
            name.startswith(f + "_") or name.endswith("_" + f)
            for f in self.candidate_related_fields
        )
        if not (family_match or related_match):
            return
        self.field_candidates.add(name)

    def _accept_endpoint(self, ep: str) -> bool:
        """Reject class names / page routes so endpoint clues stay reviewable."""
        parts = ep.split("/")
        if len(parts) < 2:
            return False
        for part in parts:
            if not part:
                return False
            if part[0].isupper():
                return False
            if len(part) == 1 and part != "v" and not part.isdigit():
                return False
        if parts[-1].lower().endswith(ENDPOINT_NON_API_SUFFIXES):
            return False
        root = parts[0]
        if root == "passport":
            return True
        if root == "service":
            # service/<数字ID>/... 是官方 service 网关形态；其余 service/... 多为类名。
            return len(parts) >= 3 and parts[1].isdigit()
        if len(parts) < 3:
            return False
        if any(ENDPOINT_VERSION_RE.match(part) for part in parts):
            return True
        if parts[1].isdigit() and len(parts[1]) <= 2:
            return True
        return any(part in ENDPOINT_CORE_SEGMENTS for part in parts[1:])

    def _scan_categories(
        self, s: str, *, allow_candidate: bool, exact_fields: bool = False
    ) -> None:
        if not s:
            return
        low = s.lower()

        if "fqnovel" in low or "snssdk" in low:
            # Encoded URL delimiters must not become host prefixes (e.g. 2freading).
            host_text = re.sub(r"%(?:25){0,3}(?:2f|3a)", "/", low)
            for m in HOST_RE.finditer(host_text):
                self.hosts.add(m.group(0))

        if any(probe in s for probe in self.path_probes):
            for m in self.path_re.finditer(s):
                ep = normalize_endpoint(m.group(0))
                if (
                    ep
                    and "/" in ep
                    and len(ep) <= 200
                    and ".." not in ep.split("/")
                    and self._accept_endpoint(ep)
                ):
                    self.endpoints.add(ep)

        if "7" in s and "32" in s:
            for m in PROFILE_VERSION_NAME_RE.finditer(s):
                name = m.group(1)
                code = name.replace(".", "")
                if 5 <= len(code) <= 8:
                    self.profile_names.add(name)
                    self.profile_codes.add(code)
            for m in PROFILE_CODE_RE.finditer(s):
                self.profile_codes.add(m.group(1))

        if "x-" in low:
            for h in self.header_watch:
                if h in low:
                    self.signature_headers.add(h)

        if self._token_probe.search(low):
            for token in self.token_watch:
                low_token = token.lower()
                if token == "Signer":
                    if "Signer" in s or SIGNER_WORD_RE.search(low):
                        self.signature_tokens.add(token)
                elif token in s or low_token in low:
                    self.signature_tokens.add(token)

        for hint in self.class_hints_watch:
            if hint in s:
                self.class_hints.add(hint)

        if exact_fields:
            # DEX string tables hold field names as standalone strings. Requiring an exact
            # match stops endpoint paths like /novel/player/video_model/v1 from looking like
            # an observed response field. Raw text (quoted JSON, docs) still uses the regex.
            stripped = s.strip()
            if stripped in self.field_watch_set:
                self.response_fields.add(stripped)
        else:
            for m in self.field_re.finditer(s):
                self.response_fields.add(m.group(0))

        if allow_candidate:
            self._maybe_candidate(s.strip())

    def add_string(self, s: str, dex: Optional[str] = None) -> None:
        self._scan_categories(s, allow_candidate=True, exact_fields=True)
        if dex and s.startswith(("$", "GET ", "POST ", "PUT ", "PATCH ", "DELETE ")):
            rpc = re.fullmatch(r"[$]?(GET|POST|PUT|PATCH|DELETE) +(/[a-zA-Z0-9_:/{}.,-]{2,512})", s)
            if rpc:
                for part in rpc[2].split(","):
                    path = normalize_endpoint(part)
                    if path in self.endpoints and part.startswith("/"):
                        self.rpc_methods.setdefault(path, set()).add(rpc[1])
                        self.rpc_sources.setdefault(path, {}).setdefault(rpc[1], set()).add(dex)

    def add_text(self, text: str) -> None:
        if not text:
            return
        # Whole text catches literals/comments/docs; quoted literals additionally feed
        # the field-candidate heuristic so arbitrary code identifiers do not flood the report.
        self._scan_categories(text, allow_candidate=False, exact_fields=False)
        for m in QUOTED_LITERAL_RE.finditer(text):
            literal = m.group(1) if m.group(1) is not None else m.group(2)
            if literal:
                literal = literal.replace('\\"', '"').replace("\\'", "'")
                self._scan_categories(literal, allow_candidate=True, exact_fields=True)

    def finalize(self) -> Tuple[Dict[str, Any], Dict[str, int], Dict[str, bool], List[str]]:
        warnings: List[str] = []

        def cap(items: List[str], limit: int, label: str) -> Tuple[List[str], bool]:
            if len(items) > limit:
                warnings.append(
                    "扫描结果 %s 共 %d 项，超过上限 %d，已截断（完整 JSON 只保留前 %d 项）"
                    % (label, len(items), limit, limit)
                )
                return items[:limit], True
            return items, False

        hosts, trunc_hosts = cap(sorted(self.hosts), self.limits["hosts"], "hosts")
        endpoints, trunc_endpoints = cap(
            sorted(self.endpoints), self.limits["endpoints"], "endpoints"
        )
        candidates, trunc_candidates = cap(
            sorted(self.field_candidates),
            self.limits["field_candidates"],
            "responseFieldCandidates",
        )
        pairs = sorted(
            (
                {"versionCode": name.replace(".", ""), "versionName": name}
                for name in self.profile_names
            ),
            key=lambda x: (x["versionCode"], x["versionName"]),
        )
        observed: Dict[str, Any] = {
            "hosts": hosts,
            "endpoints": endpoints,
            "rpcMethods": {p: sorted(self.rpc_methods[p]) for p in endpoints if p in self.rpc_methods},
            "rpcSources": {
                p: {m: sorted(ds) for m, ds in sorted(self.rpc_sources[p].items())}
                for p in endpoints if p in self.rpc_sources
            },
            "profiles": {
                "codes": sorted(self.profile_codes),
                "versionNames": sorted(self.profile_names),
                "pairs": pairs,
            },
            "signature": {
                "headers": sorted(self.signature_headers),
                "tokens": sorted(self.signature_tokens),
                "artifacts": sorted(self.signature_artifacts),
            },
            "classHints": sorted(self.class_hints),
            "responseFields": sorted(self.response_fields),
            "responseFieldCandidates": candidates,
        }
        totals = {
            "hosts": len(self.hosts),
            "endpoints": len(self.endpoints),
            "fieldCandidates": len(self.field_candidates),
        }
        truncated = {
            "hosts": trunc_hosts,
            "endpoints": trunc_endpoints,
            "responseFieldCandidates": trunc_candidates,
        }
        return observed, totals, truncated, warnings


# ---------------------------------------------------------------------------
# Baseline loading / validation
# ---------------------------------------------------------------------------


def _load_json_file(path: Path, label: str) -> Tuple[Dict[str, Any], str]:
    if not path.exists():
        raise WatchError("找不到%s：%s" % (label, path))
    if not path.is_file():
        raise WatchError("%s不是文件：%s" % (label, path))
    try:
        raw_bytes = path.read_bytes()
    except OSError as exc:
        raise WatchError("无法读取%s：%s（%s）" % (label, path, exc))
    try:
        raw = json.loads(raw_bytes.decode("utf-8-sig"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise WatchError("%s不是有效的 UTF-8 JSON：%s（%s）" % (label, path, exc))
    if not isinstance(raw, dict):
        raise WatchError("%s JSON 顶层必须是对象：%s" % (label, path))
    return raw, sha256_bytes(raw_bytes)


def _baseline_profile_watch(baseline: Dict[str, Any]) -> Dict[str, Any]:
    profiles = baseline.get("profiles") or {}
    pairs: List[Dict[str, str]] = []
    codes: Set[str] = set()
    names: Set[str] = set()
    for _key, value in profiles.items():
        if isinstance(value, dict):
            code = value.get("versionCode")
            name = value.get("versionName")
            if code is not None:
                code_s = str(code).strip()
                codes.add(code_s)
            if name is not None:
                names.add(str(name).strip())
            if code is not None and name is not None:
                pairs.append({"versionCode": str(code).strip(), "versionName": str(name).strip()})
    watch = baseline.get("profileWatch")
    if not isinstance(watch, dict):
        watch = {"codes": sorted(codes), "versionNames": sorted(names), "pairs": sorted(pairs, key=lambda x: (x["versionCode"], x["versionName"]))}
    out_codes = sorted({str(x).strip() for x in watch.get("codes", []) if str(x).strip()})
    out_names = sorted({str(x).strip() for x in watch.get("versionNames", []) if str(x).strip()})
    out_pairs_raw = watch.get("pairs", [])
    if not isinstance(out_pairs_raw, list) or not out_pairs_raw:
        out_pairs_raw = pairs
    out_pairs = []
    seen_pairs: Set[Tuple[str, str]] = set()
    for item in out_pairs_raw:
        if isinstance(item, dict):
            c = item.get("versionCode")
            n = item.get("versionName")
            if c is not None and n is not None and (str(c), str(n)) not in seen_pairs:
                seen_pairs.add((str(c), str(n)))
                out_pairs.append({"versionCode": str(c), "versionName": str(n)})
    out_pairs.sort(key=lambda x: (x["versionCode"], x["versionName"]))
    return {"codes": out_codes, "versionNames": out_names, "pairs": out_pairs}


def validate_baseline(raw: Dict[str, Any], path: Optional[Path] = None) -> Dict[str, Any]:
    """Validate + fill optional defaults. The returned dict is a deep copy."""
    b = copy.deepcopy(raw)
    label = str(path) if path is not None else "基线"

    def need_str(key: str) -> str:
        value = b.get(key)
        if not isinstance(value, str) or not value.strip():
            raise WatchError("%s 缺少字符串字段 %s" % (label, key))
        return value.strip()

    def need_int(key: str) -> int:
        value = b.get(key)
        if not isinstance(value, int) or isinstance(value, bool):
            raise WatchError("%s 的 %s 必须是整数" % (label, key))
        return value

    def str_list(key: str) -> List[str]:
        value = b.get(key, [])
        if value is None:
            return []
        if not isinstance(value, list) or not all(isinstance(x, str) for x in value):
            raise WatchError("%s 的 %s 必须是字符串数组" % (label, key))
        return [x for x in value if x.strip()]

    need_str("officialVersionName")
    need_int("versionCode")
    b["officialVersionName"] = str(b["officialVersionName"]).strip()
    b.setdefault("package", None)
    if b["package"] is not None and not isinstance(b["package"], str):
        raise WatchError("%s 的 package 必须是字符串或 null" % label)
    if b.get("sha256") is not None and not isinstance(b["sha256"], str):
        raise WatchError("%s 的 sha256 必须是字符串或 null" % label)
    if not isinstance(b.get("profiles"), dict):
        raise WatchError("%s 缺少 profiles 对象" % label)
    for key, value in b["profiles"].items():
        if not isinstance(value, dict) or not value.get("versionCode") or not value.get("versionName"):
            raise WatchError("%s 的 profiles.%s 必须是含 versionCode/versionName 的对象" % (label, key))
    for key in (
        "hosts",
        "endpoints",
        "responseFields",
        "responseFieldCandidates",
        "classHints",
        "pathRoots",
    ):
        b[key] = str_list(key)
    sig = b.get("signature", {})
    if not isinstance(sig, dict):
        raise WatchError("%s 的 signature 必须是对象" % label)

    def nested_str_list(key: str) -> List[str]:
        value = sig.get(key, [])
        if value is None:
            return []
        if not isinstance(value, list) or not all(isinstance(x, str) for x in value):
            raise WatchError("%s 的 signature.%s 必须是字符串数组" % (label, key))
        return [x.strip() for x in value if x.strip()]

    headers = nested_str_list("headers")
    tokens = nested_str_list("tokens")
    artifacts = nested_str_list("artifacts")
    b["signature"] = {
        "headers": sorted({x.lower() for x in headers}),
        "tokens": sorted(set(tokens)),
        "artifacts": sorted(
            {x.replace("\\", "/").rsplit("/", 1)[-1].lower() for x in artifacts}
        ),
    }
    b["profileWatch"] = _baseline_profile_watch(b)
    b.setdefault("hostGroups", {})
    if not isinstance(b["hostGroups"], dict):
        raise WatchError("%s 的 hostGroups 必须是对象" % label)
    b.setdefault("sources", [])
    b.setdefault("notes", [])
    b.setdefault("lastUpdate", None)
    b.setdefault("kind", "official-apk-watch-baseline")
    b.setdefault("schemaVersion", 1)
    if not b["pathRoots"]:
        b["pathRoots"] = list(DEFAULT_PATH_ROOTS)
    return b


def load_baseline(path: Path) -> Tuple[Dict[str, Any], str]:
    raw, sha = _load_json_file(path, "基线文件")
    return validate_baseline(raw, path), sha


# ---------------------------------------------------------------------------
# Target scanning
# ---------------------------------------------------------------------------


def _read_zip_member(zf: zipfile.ZipFile, info: zipfile.ZipInfo, cap: int) -> bytes:
    with zf.open(info, "r") as fh:
        data = fh.read(cap + 1)
    if len(data) > cap:
        raise ValueError("解压后超过大小上限 (%d bytes)" % cap)
    return data


def _coverage(dex_strings: int, text_files: int, manifest_present: bool) -> str:
    if dex_strings > 0 and text_files > 0:
        return "dex+text"
    if dex_strings > 0:
        return "dex-only"
    if text_files > 0:
        return "text-only"
    if manifest_present:
        return "metadata-only"
    return "none"


def _limits_dict(limits: Dict[str, int]) -> Dict[str, int]:
    out = dict(limits)
    out.update(
        {
            "maxDexFileBytes": MAX_DEX_FILE_BYTES,
            "maxDexFiles": MAX_DEX_FILES,
            "maxTextFileBytes": MAX_TEXT_FILE_BYTES,
            "maxTextTotalBytes": MAX_TEXT_TOTAL_BYTES,
            "maxTextFiles": MAX_TEXT_FILES,
            "maxZipEntries": MAX_ZIP_ENTRIES,
        }
    )
    return out


def _assemble_scan(
    *,
    kind: str,
    input_info: Dict[str, Any],
    meta: Dict[str, Any],
    manifest_source: Optional[str],
    manifest_format: Optional[str],
    manifest_strings: int,
    acc: ScanAccumulator,
    warnings: List[str],
    dex_stats: List[Dict[str, Any]],
    total_dex_bytes: int,
    text_files: int,
    text_bytes: int,
    limits: Dict[str, int],
) -> Dict[str, Any]:
    observed, totals, truncated, finalize_warnings = acc.finalize()
    warnings.extend(finalize_warnings)
    total_dex_strings = sum(int(x["strings"]) for x in dex_stats)
    coverage = _coverage(total_dex_strings, text_files, manifest_format is not None)
    status = metadata_status(meta)
    if coverage == "none":
        raise WatchError("未从目标中识别出可扫描的 DEX/文本内容（空文件、非 APK/ZIP，或归档损坏）")
    if coverage == "metadata-only":
        warnings.append("只读到 AndroidManifest.xml，没有可扫描的 DEX 字符串或文本；无法做接口差异判断")
    if kind in ("apk", "zip") and not manifest_format:
        # Already warned by loader; keep explicit summary note.
        pass
    extraction: Dict[str, Any] = {
        "coverage": coverage,
        "dex": {
            "files": dex_stats,
            "totalBytes": total_dex_bytes,
            "totalStrings": total_dex_strings,
        },
        "text": {"files": text_files, "bytes": text_bytes},
        "manifest": {
            "source": manifest_source,
            "format": manifest_format,
            "stringsScanned": manifest_strings,
        },
        "limits": _limits_dict(limits),
        "totals": totals,
        "truncated": truncated,
        "warnings": warnings,
    }
    apk = {
        "versionName": meta.get("versionName"),
        "versionCode": meta.get("versionCode"),
        "package": meta.get("package"),
        "sha256": input_info.get("sha256"),
        "sha256Scope": input_info.get("sha256Scope"),
        "metadataSource": manifest_source,
        "metadataStatus": status,
    }
    return {
        "kind": kind,
        "input": input_info,
        "apk": apk,
        "extraction": extraction,
        "observed": observed,
    }


def _scan_zip(
    path: Path,
    file_sha: str,
    file_size: int,
    baseline: Dict[str, Any],
    limits: Dict[str, int],
) -> Dict[str, Any]:
    acc = ScanAccumulator(baseline, limits, baseline.get("pathRoots") or DEFAULT_PATH_ROOTS)
    warnings: List[str] = []
    try:
        zf = zipfile.ZipFile(str(path), "r")
    except (zipfile.BadZipFile, OSError, ValueError) as exc:
        raise WatchError("无法打开 ZIP/APK：%s（%s）" % (path.name, exc))
    try:
        with zf:
            infos = zf.infolist()
            if len(infos) > MAX_ZIP_ENTRIES:
                raise WatchError("ZIP 条目过多（%d），拒绝扫描：%s" % (len(infos), path.name))
            infos.sort(key=lambda i: (i.filename, i.header_offset))
            names = [i.filename for i in infos]
            has_root_manifest = "AndroidManifest.xml" in names
            kind = "apk" if (path.suffix.lower() == ".apk" or has_root_manifest) else "zip"

            for info in infos:
                if not info.is_dir():
                    acc.add_artifact_name(info.filename)

            meta: Dict[str, Any] = {"versionName": None, "versionCode": None, "package": None}
            manifest_source: Optional[str] = None
            manifest_format: Optional[str] = None
            manifest_strings = 0
            manifest_info = next(
                (i for i in infos if not i.is_dir() and i.filename == "AndroidManifest.xml"), None
            )
            if manifest_info is None:
                warnings.append("归档中没有 AndroidManifest.xml；APK 元信息（versionName/versionCode/package）不可用")
            elif manifest_info.file_size > MAX_MANIFEST_BYTES:
                warnings.append("AndroidManifest.xml 超过大小上限，未读取元信息")
            else:
                try:
                    data = _read_zip_member(zf, manifest_info, MAX_MANIFEST_BYTES)
                    attrs, strings, fmt = parse_manifest_bytes(data)
                    meta = metadata_from_attrs(attrs)
                    manifest_source = "AndroidManifest.xml"
                    manifest_format = fmt
                    if strings is not None:
                        manifest_strings = len(strings)
                        for s in strings:
                            acc.add_string(s)
                    else:
                        # Plain XML manifests are otherwise skipped by the text loop.
                        acc.add_text(decode_text_bytes(data))
                except Exception as exc:
                    warnings.append("AndroidManifest.xml 解析失败：%s" % exc)
            if manifest_format is not None:
                missing = [k for k in ("versionName", "versionCode", "package") if meta.get(k) is None]
                if missing:
                    warnings.append("AndroidManifest.xml 元信息不完整，缺少：" + "、".join(missing))

            dex_infos = sorted(
                (i for i in infos if not i.is_dir() and i.filename.lower().endswith(".dex")),
                key=lambda i: i.filename,
            )
            dex_stats: List[Dict[str, Any]] = []
            total_dex_bytes = 0
            dex_read_errors = 0
            for info in dex_infos:
                if len(dex_stats) >= MAX_DEX_FILES:
                    warnings.append("DEX 文件超过上限 %d，其余已跳过" % MAX_DEX_FILES)
                    break
                if info.file_size > MAX_DEX_FILE_BYTES:
                    warnings.append("跳过超过大小上限的 DEX：%s" % info.filename)
                    continue
                try:
                    data = _read_zip_member(zf, info, MAX_DEX_FILE_BYTES)
                except Exception as exc:
                    dex_read_errors += 1
                    warnings.append("读取 DEX 失败：%s（%s）" % (info.filename, exc))
                    continue
                try:
                    strings = parse_dex_strings(data)
                except Exception as exc:
                    dex_read_errors += 1
                    warnings.append("解析 DEX 失败：%s（%s）" % (info.filename, exc))
                    continue
                for s in strings:
                    acc.add_string(s, info.filename)
                dex_stats.append(
                    {"name": info.filename, "bytes": len(data), "strings": len(strings)}
                )
                total_dex_bytes += len(data)

            text_infos = sorted(
                (
                    i
                    for i in infos
                    if not i.is_dir()
                    and i.filename != "AndroidManifest.xml"
                    and Path(i.filename).suffix.lower() in TEXT_EXTENSIONS
                ),
                key=lambda i: i.filename,
            )
            text_files = 0
            text_bytes = 0
            skipped_size = 0
            skipped_budget = 0
            skipped_limit = 0
            skipped_binary = 0
            for info in text_infos:
                if text_files >= MAX_TEXT_FILES:
                    skipped_limit += 1
                    continue
                if info.file_size > MAX_TEXT_FILE_BYTES:
                    skipped_size += 1
                    continue
                remaining = MAX_TEXT_TOTAL_BYTES - text_bytes
                if info.file_size > remaining:
                    skipped_budget += 1
                    continue
                try:
                    data = _read_zip_member(zf, info, min(MAX_TEXT_FILE_BYTES, remaining))
                except Exception as exc:
                    warnings.append("读取文本失败：%s（%s）" % (info.filename, exc))
                    continue
                if not _looks_texty(data):
                    skipped_binary += 1
                    continue
                text_bytes += len(data)
                text_files += 1
                acc.add_text(decode_text_bytes(data))
            if skipped_size:
                warnings.append("跳过 %d 个大文本文件（>%d bytes）" % (skipped_size, MAX_TEXT_FILE_BYTES))
            if skipped_budget:
                warnings.append("文本扫描预算（%d bytes）用完，跳过 %d 个文本文件" % (MAX_TEXT_TOTAL_BYTES, skipped_budget))
            if skipped_limit:
                warnings.append("文本文件数超过上限 %d，跳过 %d 个" % (MAX_TEXT_FILES, skipped_limit))
            if skipped_binary:
                warnings.append("跳过 %d 个含 NUL 的二进制型文本扩展名文件" % skipped_binary)

            if dex_infos and not dex_stats and text_files == 0:
                raise WatchError(
                    "DEX 全部解析失败，未获得可扫描字符串：%s%s"
                    % (path.name, ("（" + warnings[-1] + "）") if warnings else "")
                )
    except WatchError:
        raise
    except (zipfile.BadZipFile, OSError, ValueError) as exc:
        raise WatchError("读取 ZIP/APK 失败（文件可能已损坏）：%s（%s）" % (path.name, exc))

    input_info = {
        "kind": kind,
        "name": path.name,
        "sizeBytes": file_size,
        "sha256": file_sha,
        "sha256Scope": "file",
        "memberCount": len(infos),
    }
    return _assemble_scan(
        kind=kind,
        input_info=input_info,
        meta=meta,
        manifest_source=manifest_source,
        manifest_format=manifest_format,
        manifest_strings=manifest_strings,
        acc=acc,
        warnings=warnings,
        dex_stats=dex_stats,
        total_dex_bytes=total_dex_bytes,
        text_files=text_files,
        text_bytes=text_bytes,
        limits=limits,
    )


def _tree_inventory(root: Path) -> Tuple[List[Tuple[str, Path, int]], int, str, List[str]]:
    """Walk a directory deterministically; return files, total bytes, tree SHA-256, warnings."""
    warnings: List[str] = []
    entries: List[Tuple[str, Path, int]] = []

    def onerror(exc: OSError) -> None:
        warnings.append("遍历目录失败：%s" % exc)

    for current, dirnames, filenames in os.walk(str(root), topdown=True, followlinks=False, onerror=onerror):
        dirnames[:] = sorted(
            d for d in dirnames if d != ".git" and not os.path.islink(os.path.join(current, d))
        )
        for name in sorted(filenames):
            full = Path(current) / name
            if full.is_symlink():
                continue
            try:
                size = full.stat().st_size
            except OSError as exc:
                warnings.append("无法读取文件大小：%s（%s）" % (full, exc))
                continue
            rel = full.relative_to(root).as_posix()
            entries.append((rel, full, size))
            if len(entries) > MAX_WALK_FILES:
                warnings.append("目录文件数超过上限 %d，已停止遍历" % MAX_WALK_FILES)
                break
        if len(entries) > MAX_WALK_FILES:
            break
    entries.sort(key=lambda x: x[0])
    h = hashlib.sha256()
    total_bytes = 0
    for rel, full, size in entries:
        total_bytes += size
        try:
            digest = sha256_file(full)
        except OSError as exc:
            warnings.append("无法读取文件内容（树哈希将跳过）：%s（%s）" % (rel, exc))
            digest = ""
        h.update(rel.encode("utf-8"))
        h.update(b"\x00")
        h.update(str(size).encode("ascii"))
        h.update(b"\x00")
        h.update(digest.encode("ascii"))
        h.update(b"\n")
    return entries, total_bytes, h.hexdigest(), warnings


def _scan_directory(
    path: Path, baseline: Dict[str, Any], limits: Dict[str, int]
) -> Dict[str, Any]:
    acc = ScanAccumulator(baseline, limits, baseline.get("pathRoots") or DEFAULT_PATH_ROOTS)
    entries, total_bytes, tree_sha, warnings = _tree_inventory(path)
    if not entries:
        raise WatchError("目录为空或没有可扫描的文件：%s" % path)
    by_rel = {rel: (full, size) for rel, full, size in entries}
    names = sorted(by_rel)
    for rel, full, _size in entries:
        acc.add_artifact_name(rel)

    meta: Dict[str, Any] = {"versionName": None, "versionCode": None, "package": None}
    manifest_source: Optional[str] = None
    manifest_format: Optional[str] = None
    manifest_strings = 0
    manifest_candidates = sorted(
        (rel for rel in names if rel.rsplit("/", 1)[-1] == "AndroidManifest.xml"),
        key=lambda r: (r.count("/"), r),
    )
    parsed_any = False
    for rel in manifest_candidates[:8]:
        full, size = by_rel[rel]
        if size > MAX_MANIFEST_BYTES:
            warnings.append("AndroidManifest.xml 超过大小上限，跳过：%s" % rel)
            continue
        try:
            data = full.read_bytes()
            attrs, strings, fmt = parse_manifest_bytes(data)
            meta = metadata_from_attrs(attrs)
            manifest_source = rel
            manifest_format = fmt
            parsed_any = True
            if strings is not None:
                manifest_strings = len(strings)
                for s in strings:
                    acc.add_string(s)
            else:
                acc.add_text(decode_text_bytes(data))
            break
        except Exception as exc:
            warnings.append("AndroidManifest.xml 解析失败：%s（%s）" % (rel, exc))
    if not parsed_any:
        if not manifest_candidates:
            warnings.append("目录中没有 AndroidManifest.xml；APK 元信息（versionName/versionCode/package）不可用")
        else:
            warnings.append("未从目录中的 AndroidManifest.xml 解析出元信息")

    # apktool.yml fallback (common in decoded APKs).
    yml_candidates = sorted(
        (rel for rel in names if rel.rsplit("/", 1)[-1] in ("apktool.yml", "apktool.yaml")),
        key=lambda r: (r.count("/"), r),
    )
    for rel in yml_candidates[:3]:
        full, size = by_rel[rel]
        if size > MAX_TEXT_FILE_BYTES:
            continue
        try:
            yml = parse_apktool_yml(decode_text_bytes(full.read_bytes()))
        except Exception:
            continue
        filled = False
        for key in ("versionName", "versionCode", "package"):
            if meta.get(key) is None and yml.get(key) is not None:
                meta[key] = yml[key]
                filled = True
        if filled:
            manifest_source = (manifest_source + " + " if manifest_source else "") + rel
        if all(meta.get(k) is not None for k in ("versionName", "versionCode", "package")):
            break
    if parsed_any:
        missing = [k for k in ("versionName", "versionCode", "package") if meta.get(k) is None]
        if missing:
            warnings.append("AndroidManifest.xml 元信息不完整，缺少：" + "、".join(missing))

    dex_files = [rel for rel in names if rel.lower().endswith(".dex")]
    dex_stats: List[Dict[str, Any]] = []
    total_dex_bytes = 0
    dex_errors = 0
    for rel in dex_files:
        if len(dex_stats) >= MAX_DEX_FILES:
            warnings.append("DEX 文件超过上限 %d，其余已跳过" % MAX_DEX_FILES)
            break
        full, size = by_rel[rel]
        if size > MAX_DEX_FILE_BYTES:
            warnings.append("跳过超过大小上限的 DEX：%s" % rel)
            continue
        try:
            data = full.read_bytes()
            strings = parse_dex_strings(data)
        except Exception as exc:
            dex_errors += 1
            warnings.append("解析 DEX 失败：%s（%s）" % (rel, exc))
            continue
        for s in strings:
            acc.add_string(s, rel)
        dex_stats.append({"name": rel, "bytes": len(data), "strings": len(strings)})
        total_dex_bytes += len(data)

    text_files = 0
    text_bytes = 0
    skipped_size = 0
    skipped_budget = 0
    skipped_limit = 0
    skipped_binary = 0
    for rel in names:
        if rel == manifest_source or rel in manifest_candidates:
            continue
        if Path(rel).suffix.lower() not in TEXT_EXTENSIONS:
            continue
        full, size = by_rel[rel]
        if text_files >= MAX_TEXT_FILES:
            skipped_limit += 1
            continue
        if size > MAX_TEXT_FILE_BYTES:
            skipped_size += 1
            continue
        remaining = MAX_TEXT_TOTAL_BYTES - text_bytes
        if size > remaining:
            skipped_budget += 1
            continue
        try:
            data = full.read_bytes()
        except OSError as exc:
            warnings.append("读取文本失败：%s（%s）" % (rel, exc))
            continue
        if len(data) > MAX_TEXT_FILE_BYTES or len(data) > remaining:
            skipped_size += 1
            continue
        if not _looks_texty(data):
            skipped_binary += 1
            continue
        text_files += 1
        text_bytes += len(data)
        acc.add_text(decode_text_bytes(data))
    if skipped_size:
        warnings.append("跳过 %d 个大文本文件（>%d bytes）" % (skipped_size, MAX_TEXT_FILE_BYTES))
    if skipped_budget:
        warnings.append("文本扫描预算（%d bytes）用完，跳过 %d 个文本文件" % (MAX_TEXT_TOTAL_BYTES, skipped_budget))
    if skipped_limit:
        warnings.append("文本文件数超过上限 %d，跳过 %d 个" % (MAX_TEXT_FILES, skipped_limit))
    if skipped_binary:
        warnings.append("跳过 %d 个含 NUL 的二进制型文本扩展名文件" % skipped_binary)

    if dex_files and not dex_stats and text_files == 0:
        raise WatchError("DEX 全部解析失败，未获得可扫描字符串：%s" % path.name)

    input_info = {
        "kind": "directory",
        "name": path.name,
        "sizeBytes": total_bytes,
        "sha256": tree_sha,
        "sha256Scope": "directory-tree",
        "fileCount": len(entries),
    }
    return _assemble_scan(
        kind="directory",
        input_info=input_info,
        meta=meta,
        manifest_source=manifest_source,
        manifest_format=manifest_format,
        manifest_strings=manifest_strings,
        acc=acc,
        warnings=warnings,
        dex_stats=dex_stats,
        total_dex_bytes=total_dex_bytes,
        text_files=text_files,
        text_bytes=text_bytes,
        limits=limits,
    )


def _scan_dex_file(
    path: Path, file_sha: str, file_size: int, baseline: Dict[str, Any], limits: Dict[str, int]
) -> Dict[str, Any]:
    acc = ScanAccumulator(baseline, limits, baseline.get("pathRoots") or DEFAULT_PATH_ROOTS)
    warnings: List[str] = ["输入是原始 DEX 文件；没有 AndroidManifest.xml，APK 元信息不可用"]
    if file_size > MAX_DEX_FILE_BYTES:
        raise WatchError("DEX 文件超过大小上限：%s" % path.name)
    try:
        data = path.read_bytes()
        strings = parse_dex_strings(data)
    except Exception as exc:
        raise WatchError("DEX 解析失败：%s（%s）" % (path.name, exc))
    for s in strings:
        acc.add_string(s, path.name)
    for name in [path.name]:
        acc.add_artifact_name(name)
    input_info = {
        "kind": "dex",
        "name": path.name,
        "sizeBytes": file_size,
        "sha256": file_sha,
        "sha256Scope": "file",
    }
    return _assemble_scan(
        kind="dex",
        input_info=input_info,
        meta={"versionName": None, "versionCode": None, "package": None},
        manifest_source=None,
        manifest_format=None,
        manifest_strings=0,
        acc=acc,
        warnings=warnings,
        dex_stats=[{"name": path.name, "bytes": len(data), "strings": len(strings)}],
        total_dex_bytes=len(data),
        text_files=0,
        text_bytes=0,
        limits=limits,
    )


def _scan_text_file(
    path: Path, file_sha: str, file_size: int, baseline: Dict[str, Any], limits: Dict[str, int]
) -> Dict[str, Any]:
    acc = ScanAccumulator(baseline, limits, baseline.get("pathRoots") or DEFAULT_PATH_ROOTS)
    warnings: List[str] = [
        "输入是纯文本/源码样本，不是 APK；没有 AndroidManifest.xml，APK 元信息不可用"
    ]
    if file_size > MAX_TEXT_TARGET_BYTES:
        raise WatchError("文本输入超过大小上限：%s" % path.name)
    try:
        data = path.read_bytes()
    except OSError as exc:
        raise WatchError("无法读取文本输入：%s（%s）" % (path.name, exc))
    if not _looks_texty(data):
        raise WatchError("输入看似二进制文件，但不支持该格式：%s" % path.name)
    acc.add_text(decode_text_bytes(data))
    acc.add_artifact_name(path.name)
    input_info = {
        "kind": "text",
        "name": path.name,
        "sizeBytes": file_size,
        "sha256": file_sha,
        "sha256Scope": "file",
    }
    return _assemble_scan(
        kind="text",
        input_info=input_info,
        meta={"versionName": None, "versionCode": None, "package": None},
        manifest_source=None,
        manifest_format=None,
        manifest_strings=0,
        acc=acc,
        warnings=warnings,
        dex_stats=[],
        total_dex_bytes=0,
        text_files=1,
        text_bytes=len(data),
        limits=limits,
    )


def scan_target(path: Path, baseline: Dict[str, Any], limits: Dict[str, int]) -> Dict[str, Any]:
    if not path.exists():
        raise WatchError("找不到输入目标：%s" % path)
    if path.is_dir():
        return _scan_directory(path, baseline, limits)
    if not path.is_file():
        raise WatchError("输入目标既不是文件也不是目录：%s" % path)
    try:
        file_size = path.stat().st_size
        file_sha = sha256_file(path)
    except OSError as exc:
        raise WatchError("无法读取输入目标：%s（%s）" % (path, exc))
    ext = path.suffix.lower()
    try:
        is_zip = zipfile.is_zipfile(str(path))
    except OSError as exc:
        raise WatchError("无法读取输入目标：%s（%s）" % (path, exc))
    if is_zip:
        return _scan_zip(path, file_sha, file_size, baseline, limits)
    try:
        with open(path, "rb") as fh:
            head = fh.read(64)
    except OSError as exc:
        raise WatchError("无法读取输入目标：%s（%s）" % (path, exc))
    if head.startswith(b"dex\n"):
        return _scan_dex_file(path, file_sha, file_size, baseline, limits)
    if ext in (".apk", ".apks", ".xapk", ".zip") or head.startswith(b"PK"):
        raise WatchError("不是有效的 ZIP/APK（文件可能已截断或损坏）：%s" % path)
    if b"\x00" in head:
        raise WatchError("不支持的文件类型（非 ZIP/APK、非 DEX、非文本）：%s" % path)
    return _scan_text_file(path, file_sha, file_size, baseline, limits)


# ---------------------------------------------------------------------------
# Diff
# ---------------------------------------------------------------------------

_COUNT_KEYS = (
    "hosts",
    "endpoints",
    "profileCodes",
    "profileVersionNames",
    "profilePairs",
    "signatureHeaders",
    "signatureTokens",
    "signatureArtifacts",
    "classHints",
    "responseFields",
    "responseFieldCandidates",
)


def _empty_changes() -> Dict[str, Any]:
    return {
        "hosts": [],
        "endpoints": [],
        "profiles": {"codes": [], "versionNames": [], "pairs": []},
        "signature": {"headers": [], "tokens": [], "artifacts": []},
        "classHints": [],
        "responseFields": [],
        "responseFieldCandidates": [],
    }


def _count_changes(changes: Dict[str, Any]) -> Dict[str, int]:
    return {
        "hosts": len(changes["hosts"]),
        "endpoints": len(changes["endpoints"]),
        "profileCodes": len(changes["profiles"]["codes"]),
        "profileVersionNames": len(changes["profiles"]["versionNames"]),
        "profilePairs": len(changes["profiles"]["pairs"]),
        "signatureHeaders": len(changes["signature"]["headers"]),
        "signatureTokens": len(changes["signature"]["tokens"]),
        "signatureArtifacts": len(changes["signature"]["artifacts"]),
        "classHints": len(changes["classHints"]),
        "responseFields": len(changes["responseFields"]),
        "responseFieldCandidates": len(changes["responseFieldCandidates"]),
    }


def parse_version_tuple(name: Any) -> Optional[Tuple[int, ...]]:
    if not isinstance(name, str):
        return None
    parts = name.strip().split(".")
    if len(parts) != 4 or not all(p.isdigit() for p in parts):
        return None
    return tuple(int(p) for p in parts)


def build_version_diff(baseline: Dict[str, Any], target_apk: Dict[str, Any]) -> Dict[str, Any]:
    bname = baseline.get("officialVersionName")
    bcode = baseline.get("versionCode")
    tname = target_apk.get("versionName")
    tcode = target_apk.get("versionCode")
    changed = (bname != tname) or (bcode != tcode)
    btuple = parse_version_tuple(bname)
    ttuple = parse_version_tuple(tname)
    if not changed:
        direction = "same"
    elif isinstance(bcode, int) and isinstance(tcode, int) and bcode != tcode:
        direction = "newer" if tcode > bcode else "older"
    elif btuple is not None and ttuple is not None and btuple != ttuple:
        direction = "newer" if ttuple > btuple else "older"
    else:
        direction = "unknown"
    level = "same"
    if changed:
        level = "unknown"
        if btuple is not None and ttuple is not None:
            for i, (x, y) in enumerate(zip(btuple, ttuple)):
                if x != y:
                    level = ("major", "minor", "patch", "build")[i]
                    break
        elif isinstance(bcode, int) and isinstance(tcode, int) and bcode != tcode:
            level = "build"
    return {
        "baselineVersionName": bname,
        "targetVersionName": tname,
        "baselineVersionCode": bcode,
        "targetVersionCode": tcode,
        "changed": changed,
        "direction": direction,
        "level": level,
    }


def _str_set(value: Any) -> Set[str]:
    if not isinstance(value, list):
        return set()
    return {str(x).strip() for x in value if str(x).strip()}


def build_diff(baseline: Dict[str, Any], observed: Dict[str, Any], target_apk: Dict[str, Any]) -> Dict[str, Any]:
    added = _empty_changes()
    removed = _empty_changes()

    b_hosts = {h.lower() for h in _str_set(baseline.get("hosts"))}
    t_hosts = set(observed.get("hosts", []))
    added["hosts"] = sorted(t_hosts - b_hosts)
    removed["hosts"] = sorted(b_hosts - t_hosts)

    b_endpoints = {normalize_endpoint(e) for e in _str_set(baseline.get("endpoints"))}
    b_endpoints.discard("")
    t_endpoints = set(observed.get("endpoints", []))
    added["endpoints"] = sorted(t_endpoints - b_endpoints)
    removed["endpoints"] = sorted(b_endpoints - t_endpoints)

    b_profiles = _baseline_profile_watch(baseline)
    t_profiles = observed.get("profiles") or {}
    b_codes = set(b_profiles["codes"])
    t_codes = set(t_profiles.get("codes", []))
    b_names = set(b_profiles["versionNames"])
    t_names = set(t_profiles.get("versionNames", []))
    b_pairs = {(p["versionCode"], p["versionName"]) for p in b_profiles["pairs"]}
    t_pairs = {(p["versionCode"], p["versionName"]) for p in t_profiles.get("pairs", [])}
    added["profiles"] = {
        "codes": sorted(t_codes - b_codes),
        "versionNames": sorted(t_names - b_names),
        "pairs": [
            {"versionCode": c, "versionName": n} for c, n in sorted(t_pairs - b_pairs)
        ],
    }
    removed["profiles"] = {
        "codes": sorted(b_codes - t_codes),
        "versionNames": sorted(b_names - t_names),
        "pairs": [
            {"versionCode": c, "versionName": n} for c, n in sorted(b_pairs - t_pairs)
        ],
    }

    b_sig = baseline.get("signature") or {}
    t_sig = observed.get("signature") or {}
    for key in ("headers", "tokens", "artifacts"):
        b_set = _str_set(b_sig.get(key))
        t_set = _str_set(t_sig.get(key))
        if key == "headers":
            b_set = {x.lower() for x in b_set}
            t_set = {x.lower() for x in t_set}
        elif key == "artifacts":
            b_set = {x.replace("\\", "/").rsplit("/", 1)[-1].lower() for x in b_set}
            t_set = {x.lower() for x in t_set}
        added["signature"][key] = sorted(t_set - b_set)
        removed["signature"][key] = sorted(b_set - t_set)

    b_classes = _str_set(baseline.get("classHints"))
    t_classes = _str_set(observed.get("classHints"))
    added["classHints"] = sorted(t_classes - b_classes)
    removed["classHints"] = sorted(b_classes - t_classes)

    b_fields = _str_set(baseline.get("responseFields"))
    t_fields = _str_set(observed.get("responseFields"))
    added["responseFields"] = sorted(t_fields - b_fields)
    removed["responseFields"] = sorted(b_fields - t_fields)

    b_candidates = _str_set(baseline.get("responseFieldCandidates"))
    t_candidates = _str_set(observed.get("responseFieldCandidates"))
    added["responseFieldCandidates"] = sorted(t_candidates - b_candidates)
    removed["responseFieldCandidates"] = sorted(b_candidates - t_candidates)

    named_profiles: List[Dict[str, Any]] = []
    stale: List[str] = []
    for name in sorted((baseline.get("profiles") or {}).keys()):
        value = baseline["profiles"][name]
        code = str(value.get("versionCode", ""))
        vname = str(value.get("versionName", ""))
        present = (
            {"versionCode": code, "versionName": vname} in t_profiles.get("pairs", [])
            or (code in t_codes and vname in t_names)
        )
        named_profiles.append(
            {
                "name": name,
                "versionCode": code,
                "versionName": vname,
                "presentInTarget": bool(present),
            }
        )
        if not present:
            stale.append(name)

    added_counts = _count_changes(added)
    removed_counts = _count_changes(removed)
    total_added = sum(added_counts.values())
    total_removed = sum(removed_counts.values())
    package_baseline = baseline.get("package")
    package_target = target_apk.get("package")
    package_changed = (
        package_baseline is not None
        and package_target is not None
        and package_baseline != package_target
    )
    version_diff = build_version_diff(baseline, target_apk)
    changed = bool(total_added or total_removed or version_diff["changed"] or package_changed)
    return {
        "changed": changed,
        "version": version_diff,
        "package": {
            "baseline": package_baseline,
            "target": package_target,
            "changed": package_changed,
        },
        "added": added,
        "removed": removed,
        "counts": {"added": added_counts, "removed": removed_counts},
        "totalAdded": total_added,
        "totalRemoved": total_removed,
        "namedProfiles": named_profiles,
        "staleNamedProfiles": stale,
        "officialVersionInNamedProfiles": any(
            p["versionCode"] == str(target_apk.get("versionCode"))
            and p["versionName"] == target_apk.get("versionName")
            for p in named_profiles
        ),
    }


# ---------------------------------------------------------------------------
# Update baseline
# ---------------------------------------------------------------------------


def _parse_profile_override(value: str) -> Tuple[str, str, str]:
    if "=" not in value:
        raise WatchError("--set-profile 需要 NAME=VERSIONNAME，例如 playback=7.5.0.32")
    name, raw = value.split("=", 1)
    name = name.strip()
    raw = raw.strip()
    if not name or not raw:
        raise WatchError("--set-profile 的 NAME 与版本不能为空：%s" % value)
    if ":" in raw:
        code, vname = raw.split(":", 1)
        code = code.strip()
        vname = vname.strip()
    else:
        vname = raw
        code = vname.replace(".", "")
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+", vname):
        raise WatchError("--set-profile 的 versionName 必须是四段数字：%s" % vname)
    if not re.fullmatch(r"[0-9]{5,8}", code):
        raise WatchError("--set-profile 的 versionCode 必须是 5–8 位数字：%s" % code)
    return name, code, vname


def _prepare_baseline_update(
    baseline: Dict[str, Any],
    scan: Dict[str, Any],
    *,
    profile_overrides: Dict[str, Tuple[str, str]],
    force: bool,
) -> Tuple[Dict[str, Any], Dict[str, Any]]:
    """Return (new_baseline, meta). Raises WatchError when update is unsafe/incomplete."""
    apk = scan["apk"]
    extraction = scan["extraction"]
    observed = scan["observed"]
    missing = [k for k in ("versionName", "versionCode", "package") if apk.get(k) is None]
    if missing:
        raise WatchError("无法更新基线：目标缺少完整 APK 元信息（%s）；请传入含可解析 AndroidManifest.xml 的 APK/解包目录" % "、".join(missing))
    if extraction.get("coverage") not in ("dex+text", "dex-only", "text-only"):
        raise WatchError("无法更新基线：目标没有可用的静态扫描内容（DEX 字符串/文本）；当前覆盖：%s" % extraction.get("coverage"))
    truncated = extraction.get("truncated") or {}
    truncated_categories = [k for k, v in truncated.items() if v]
    if truncated_categories:
        raise WatchError("无法更新基线：扫描结果被上限截断（%s）；请调高 --max-* 参数后重试" % "、".join(truncated_categories))

    b_package = baseline.get("package")
    t_package = apk.get("package")
    if b_package and t_package and b_package != t_package and not force:
        raise WatchError(
            "无法更新基线：目标包名 %s 与基线包名 %s 不一致（如确认要更换观察对象，请加 --force）"
            % (t_package, b_package)
        )

    new = copy.deepcopy(baseline)
    new["officialVersionName"] = apk["versionName"]
    new["versionCode"] = apk["versionCode"]
    new["package"] = apk.get("package")
    new["sha256"] = apk.get("sha256")
    new["sha256Scope"] = apk.get("sha256Scope")
    new["hosts"] = list(observed["hosts"])
    new["endpoints"] = list(observed["endpoints"])
    new["profileWatch"] = copy.deepcopy(observed["profiles"])
    new["signature"] = copy.deepcopy(observed["signature"])
    new["classHints"] = list(observed["classHints"])
    new["responseFields"] = list(observed["responseFields"])
    new["responseFieldCandidates"] = list(observed["responseFieldCandidates"])

    allowed_names = set(baseline.get("profiles", {}).keys())
    for name in sorted(profile_overrides):
        code, vname = profile_overrides[name]
        if name not in allowed_names:
            raise WatchError("--set-profile 的 profile 名不存在：%s（可选：%s）" % (name, "、".join(sorted(allowed_names))))
        target_pairs = {(p["versionCode"], p["versionName"]) for p in observed["profiles"].get("pairs", [])}
        if (code, vname) not in target_pairs and not force:
            raise WatchError(
                "--set-profile %s=%s（%s）未在目标扫描的 profile 候选中观察到；如已人工确认，请加 --force" % (name, vname, code)
            )
        new["profiles"][name] = {"versionCode": code, "versionName": vname}

    new["lastUpdate"] = {
        "officialVersionName": apk["versionName"],
        "versionCode": apk["versionCode"],
        "package": apk.get("package"),
        "sha256": apk.get("sha256"),
        "sha256Scope": apk.get("sha256Scope"),
        "scanKind": scan["kind"],
        "dexFiles": len(extraction.get("dex", {}).get("files", [])),
        "dexStringsScanned": extraction.get("dex", {}).get("totalStrings", 0),
        "textFilesScanned": extraction.get("text", {}).get("files", 0),
    }
    new_meta = {
        "profileOverrides": sorted(profile_overrides),
    }
    return new, new_meta


def _apply_update_guards(
    baseline: Dict[str, Any],
    scan: Dict[str, Any],
    candidate: Dict[str, Any],
    *,
    force: bool,
) -> str:
    """Return 'apply' | 'noop'; raise WatchError on unsafe downgrade/same-version rewrite."""
    apk = scan["apk"]
    b_code = baseline.get("versionCode")
    t_code = apk.get("versionCode")
    if candidate == baseline:
        return "noop"
    if isinstance(b_code, int) and isinstance(t_code, int):
        if t_code < b_code and not force:
            raise WatchError(
                "无法更新基线：目标 versionCode %s 低于基线 %s（回退需 --force）" % (t_code, b_code)
            )
        if t_code == b_code and not force:
            raise WatchError(
                "无法更新基线：目标 versionCode 与基线相同（%s），但内容有差异；如确认要重新设定同版本基线，请加 --force" % t_code
            )
    return "apply"


# ---------------------------------------------------------------------------
# Reports and human output
# ---------------------------------------------------------------------------


def endpoint_coverage(baseline: Dict[str, Any], observed: Dict[str, Any]) -> List[Dict[str, Any]]:
    """Correlate static evidence, never infer an active version or accept a new host."""
    paths = set(observed["endpoints"])
    methods = observed.get("rpcMethods", {})
    rows = []
    for path in sorted(set(baseline["endpoints"])):
        candidates = {path, path.replace("/preload/", "/:dr_scene/")}
        if re.search(r"/v[0-9]*$", path):
            candidates.update(p.rsplit("/", 1)[0] + "/v:version" for p in tuple(candidates))
        if path.endswith("/v"):
            candidates.add(path + "1")
        hits = sorted(candidates & paths)
        status = "unresolved"
        if path in methods:
            status = "declared"
        elif any(hit in methods for hit in hits):
            status = "template" if any(":" in hit and hit in methods for hit in hits) else "version_candidate"
        elif hits:
            status = "string_only"
        rows.append({"path": path, "status": status,
                     "evidence": [{"path": hit, "methods": methods.get(hit, [])} for hit in hits]})
    return rows


def _build_report(
    *,
    mode: str,
    baseline: Dict[str, Any],
    scan: Optional[Dict[str, Any]],
    diff: Optional[Dict[str, Any]],
    update_info: Dict[str, Any],
) -> Dict[str, Any]:
    report: Dict[str, Any] = {
        "schemaVersion": REPORT_SCHEMA_VERSION,
        "tool": TOOL_NAME,
        "toolVersion": TOOL_VERSION,
        "mode": mode,
        "disclaimer": DISCLAIMER,
        "baseline": baseline,
        "input": None,
        "apk": None,
        "extraction": None,
        "observed": None,
        "diff": None,
        "update": update_info,
    }
    if scan is not None:
        report["input"] = scan["input"]
        report["apk"] = scan["apk"]
        report["extraction"] = scan["extraction"]
        report["observed"] = scan["observed"]
        report["endpointCoverage"] = endpoint_coverage(baseline, scan["observed"])
        report["diff"] = diff
    return report


def _short_sha(value: Any) -> str:
    if isinstance(value, str) and value:
        return value[:16] + ("…" if len(value) > 16 else "")
    return "（未归档/未知）"


def _print_list(label: str, items: Sequence[str], indent: str = "  ", limit: int = 20) -> List[str]:
    lines: List[str] = []
    if not items:
        return lines
    shown = list(items[:limit])
    suffix = "" if len(items) <= limit else "，另有 %d 项见 JSON" % (len(items) - limit)
    lines.append("%s%s（%d）: %s%s" % (indent, label, len(items), ", ".join(shown), suffix))
    return lines


def format_human_summary(
    report: Dict[str, Any],
    *,
    baseline_path: Path,
    json_path: Optional[Path],
    update_requested: bool,
) -> str:
    lines: List[str] = []
    b = report.get("baseline") or {}
    mode = report.get("mode")
    if mode == "baseline-only":
        lines.append("官方红果 APK 静态巡检 - 当前基线")
        lines.append(
            "基线: %s  %s（versionCode %s）"
            % (b.get("package") or "?", b.get("officialVersionName") or "?", b.get("versionCode"))
        )
        lines.append("SHA-256: %s（%s）" % (_short_sha(b.get("sha256")), b.get("sha256Scope") or "unavailable"))
        lines.append(
            "清单: hosts %d，endpoints %d，profiles %d，响应字段 %d，签名 token %d，DEX 类线索 %d"
            % (
                len(b.get("hosts") or []),
                len(b.get("endpoints") or []),
                len(b.get("profiles") or {}),
                len(b.get("responseFields") or []),
                len((b.get("signature") or {}).get("tokens") or []),
                len(b.get("classHints") or []),
            )
        )
        lines.append("基线文件: %s" % baseline_path)
        lines.append("")
        lines.append("未提供待检目标。用法:")
        lines.append("  python scripts/official-apk-watch.py <官方APK|zip|已解包目录> [--json report.json]")
        lines.append("  python scripts/official-apk-watch.py <目标> --update-baseline [--set-profile playback=7.5.0.32]")
        if json_path is not None:
            lines.append("JSON 报告: %s" % json_path)
        return "\n".join(lines) + "\n"

    scan_input = report.get("input") or {}
    apk = report.get("apk") or {}
    ext = report.get("extraction") or {}
    diff = report.get("diff") or {}
    version = diff.get("version") or {}
    kind = scan_input.get("kind")
    lines.append("官方红果 APK 静态巡检%s" % ("（更新基线）" if mode == "update-baseline" else "（只读对比）"))
    lines.append(
        "目标: %s（%s，%s bytes，SHA-256 %s）"
        % (
            scan_input.get("name"),
            kind,
            scan_input.get("sizeBytes"),
            _short_sha(scan_input.get("sha256")),
        )
    )
    status = apk.get("metadataStatus")
    if status == "missing" or apk.get("versionName") is None or apk.get("versionCode") is None:
        lines.append(
            "APK: 元信息不可用（未读取到完整 AndroidManifest.xml；不能用于 --update-baseline）[元信息 %s]"
            % status
        )
    else:
        lines.append(
            "APK: %s  %s（versionCode %s）[元信息 %s%s]"
            % (
                apk.get("package") or "?",
                apk.get("versionName") or "?",
                apk.get("versionCode") if apk.get("versionCode") is not None else "?",
                status,
                "，来源 " + str(apk.get("metadataSource")) if apk.get("metadataSource") else "",
            )
        )
    lines.append(
        "基线: %s  %s（versionCode %s）"
        % (b.get("package") or "?", b.get("officialVersionName") or "?", b.get("versionCode"))
    )
    dex = ext.get("dex") or {}
    text = ext.get("text") or {}
    manifest = ext.get("manifest") or {}
    lines.append(
        "提取: coverage=%s；DEX %d 个 / 字符串 %d 条；文本 %d 个 / %d bytes；manifest=%s%s"
        % (
            ext.get("coverage"),
            len(dex.get("files") or []),
            dex.get("totalStrings", 0),
            text.get("files", 0),
            text.get("bytes", 0),
            manifest.get("source") or "未找到",
            "（%s）" % manifest.get("format") if manifest.get("format") else "",
        )
    )
    if version.get("targetVersionName") is None or version.get("targetVersionCode") is None:
        lines.append(
            "版本: 无法比较（目标缺少 APK 元信息；基线 %s / %s）"
            % (version.get("baselineVersionName"), version.get("baselineVersionCode"))
        )
    elif version.get("changed"):
        lines.append(
            "版本: %s -> %s（%s，versionCode %s -> %s，%s）"
            % (
                version.get("baselineVersionName"),
                version.get("targetVersionName"),
                version.get("level"),
                version.get("baselineVersionCode"),
                version.get("targetVersionCode"),
                {"newer": "较新", "older": "较旧", "same": "相同", "unknown": "方向未知"}.get(
                    version.get("direction"), version.get("direction")
                ),
            )
        )
    else:
        lines.append("版本: 未变化（%s / %s）" % (version.get("baselineVersionName"), version.get("baselineVersionCode")))
    if (diff.get("package") or {}).get("changed"):
        lines.append("注意: 包名与基线不一致：%s -> %s" % (diff["package"].get("baseline"), diff["package"].get("target")))

    coverage = report.get("endpointCoverage") or []
    if coverage:
        labels = (("declared", "同路径声明"), ("template", "参数模板"),
                  ("version_candidate", "版本候选"), ("string_only", "仅字符串"), ("unresolved", "未定位"))
        totals = "，".join("%s %d" % (title, sum(row["status"] == key for row in coverage))
                          for key, title in labels)
        lines.append("项目路径 %d 条（静态对照），%s" % (len(coverage), totals))
    counts = diff.get("counts") or {"added": {}, "removed": {}}
    lines.append(
        "差异: 新增 %d 项，消失 %d 项%s"
        % (
            diff.get("totalAdded", 0),
            diff.get("totalRemoved", 0),
            "；相对基线存在变化" if diff.get("changed") else "；未发现相对基线的关键项变化",
        )
    )

    def add_block(title: str, changes: Dict[str, Any], count_map: Dict[str, int], indent: str = "  ") -> None:
        block: List[str] = []
        block += _print_list("host%s" % ("" if len(changes["hosts"]) == 1 else "s"), changes["hosts"], indent)
        block += _print_list("endpoint%s" % ("" if len(changes["endpoints"]) == 1 else "s"), changes["endpoints"], indent)
        prof = changes.get("profiles") or {}
        block += _print_list("profile code", prof.get("codes", []), indent, 30)
        block += _print_list("profile versionName", prof.get("versionNames", []), indent, 30)
        pair_strings = ["%s=%s" % (p.get("versionName"), p.get("versionCode")) for p in prof.get("pairs", [])]
        block += _print_list("profile pair", pair_strings, indent, 30)
        sig = changes.get("signature") or {}
        block += _print_list("签名 header", sig.get("headers", []), indent)
        block += _print_list("签名 token", sig.get("tokens", []), indent)
        block += _print_list("签名产物", sig.get("artifacts", []), indent)
        block += _print_list("DEX 类线索", changes.get("classHints", []), indent)
        block += _print_list("响应字段（基线关注项）", changes.get("responseFields", []), indent)
        block += _print_list("响应字段候选（未确认）", changes.get("responseFieldCandidates", []), indent, 12)
        if block:
            lines.append(title)
            lines.extend(block)

    if diff.get("totalAdded"):
        add_block("  [新增]", diff["added"], counts["added"])
    if diff.get("totalRemoved"):
        add_block("  [消失]", diff["removed"], counts["removed"])

    stale = diff.get("staleNamedProfiles") or []
    if stale:
        lines.append("仍在基线但目标中未观察到的命名 profile: %s" % ", ".join(stale))
    if (
        version.get("targetVersionName") is not None
        and version.get("changed")
        and not diff.get("officialVersionInNamedProfiles")
    ):
        lines.append(
            "提示: 命名 profiles 尚未包含目标官方版本 %s/%s，确认后可用 --update-baseline --set-profile playback=%s 更新"
            % (version.get("targetVersionName"), version.get("targetVersionCode"), version.get("targetVersionName"))
        )

    warnings = ext.get("warnings") or []
    if warnings:
        lines.append("警告（%d）:" % len(warnings))
        for w in warnings[:12]:
            lines.append("  - %s" % w)
        if len(warnings) > 12:
            lines.append("  - …另有 %d 条，见 JSON extraction.warnings" % (len(warnings) - 12))

    update = report.get("update") or {}
    if update_requested:
        if update.get("applied"):
            lines.append("基线已更新: %s（请用 git diff 审核；本工具不会改客户端代码）" % baseline_path)
            lines.append("  更新后 SHA-256: %s" % _short_sha(update.get("afterSha256")))
        elif update.get("reason"):
            lines.append("基线未写入: %s" % update.get("reason"))

    lines.append(
        "提示: 仅静态字符串线索；不等于协议可用或 schema 已确认。必须再做实机与契约测试。"
        "本工具未联网、未改业务代码。"
    )
    if json_path is not None:
        lines.append("JSON 报告: %s" % json_path)
    else:
        lines.append("（加 --json <路径> 可输出完整 JSON 报告；加 --update-baseline 才写回基线）")
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="official-apk-watch.py",
        description="官方红果 APK 接口基线静态巡检/差异工具（离线，只读优先，Python 3 标准库）",
        epilog=(
            "示例: python scripts/official-apk-watch.py official.apk --json report.json\n"
            "      python scripts/official-apk-watch.py official.apk --update-baseline\n"
            "      python scripts/official-apk-watch.py decoded-dir/ --json report.json\n"
            "      python scripts/official-apk-watch.py official.apk --update-baseline --set-profile playback=7.5.0.32"
        ),
    )
    parser.add_argument(
        "target",
        nargs="?",
        help="待检目标：官方 APK、zip 归档、已解包目录（可含 AndroidManifest.xml/classes*.dex 或 jadx/apktool 源码）、原始 DEX 或文本样本；省略则只显示当前基线",
    )
    parser.add_argument(
        "--baseline",
        default=str(DEFAULT_BASELINE),
        metavar="PATH",
        help="基线 JSON 路径（默认：脚本同目录的 official-apk-baseline.json）",
    )
    parser.add_argument(
        "--json",
        dest="json_path",
        metavar="PATH",
        help="把完整 JSON 报告写到该路径（确定性输出，UTF-8，无时间戳）",
    )
    parser.add_argument(
        "--update-baseline",
        action="store_true",
        help="把已确认的新基线写回 --baseline（默认只读比较；写入前要求完整 APK 元信息与静态扫描内容）",
    )
    parser.add_argument(
        "--set-profile",
        action="append",
        default=[],
        metavar="NAME=VERSIONNAME",
        help="与 --update-baseline 连用：显式更新命名 profile（如 playback=7.5.0.32 或 common=75032:7.5.0.32）；不加则保留 profiles 原值",
    )
    parser.add_argument(
        "--force",
        action="store_true",
        help="更新时允许包名变化、同版本/旧版本重写，或未在目标中观察到的 --set-profile（谨慎使用）",
    )
    parser.add_argument(
        "--fail-on-change",
        action="store_true",
        help="只读比较模式下，发现相对基线的差异时以退出码 1 结束（适合 CI）；与 --update-baseline 互斥",
    )
    parser.add_argument(
        "--max-hosts",
        type=int,
        default=DEFAULT_MAX_HOSTS,
        metavar="N",
        help="host 输出上限（默认 %d）" % DEFAULT_MAX_HOSTS,
    )
    parser.add_argument(
        "--max-endpoints",
        type=int,
        default=DEFAULT_MAX_ENDPOINTS,
        metavar="N",
        help="endpoint 输出上限（默认 %d）" % DEFAULT_MAX_ENDPOINTS,
    )
    parser.add_argument(
        "--max-field-candidates",
        type=int,
        default=DEFAULT_MAX_FIELD_CANDIDATES,
        metavar="N",
        help="响应字段候选输出上限（默认 %d）" % DEFAULT_MAX_FIELD_CANDIDATES,
    )
    parser.add_argument("--version", action="version", version="%s %s" % (TOOL_NAME, TOOL_VERSION))
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")  # type: ignore[attr-defined]
        except Exception:
            pass

    parser = build_arg_parser()
    args = parser.parse_args(argv)
    baseline_path = Path(args.baseline).expanduser()
    json_path = Path(args.json_path).expanduser() if args.json_path else None

    for opt_name in ("max_hosts", "max_endpoints", "max_field_candidates"):
        if getattr(args, opt_name) < 1:
            eprint("错误：--%s 必须为正整数" % opt_name.replace("_", "-"))
            return 2
    if args.update_baseline and args.fail_on_change:
        eprint("错误：--update-baseline 不能与 --fail-on-change 同时使用")
        return 2
    if args.set_profile and not args.update_baseline:
        eprint("错误：--set-profile 只能与 --update-baseline 一起使用")
        return 2
    if args.update_baseline and not args.target:
        eprint("错误：--update-baseline 需要提供待检的 APK/zip/解包目录")
        return 2

    try:
        baseline, baseline_sha_before = load_baseline(baseline_path)
    except WatchError as exc:
        eprint("错误：%s" % exc)
        return 2

    limits = {
        "hosts": args.max_hosts,
        "endpoints": args.max_endpoints,
        "field_candidates": args.max_field_candidates,
    }

    update_info: Dict[str, Any] = {"requested": bool(args.update_baseline), "applied": False}

    if not args.target:
        report = _build_report(
            mode="baseline-only",
            baseline=baseline,
            scan=None,
            diff=None,
            update_info=update_info,
        )
        try:
            if json_path is not None:
                atomic_write_bytes(json_path, canonical_json_bytes(report))
        except OSError as exc:
            eprint("错误：无法写入 JSON 报告：%s（%s）" % (json_path, exc))
            return 2
        sys.stdout.write(
            format_human_summary(
                report, baseline_path=baseline_path, json_path=json_path, update_requested=False
            )
        )
        return 0

    target_path = Path(args.target).expanduser()
    try:
        scan = scan_target(target_path, baseline, limits)
    except WatchError as exc:
        eprint("错误：%s" % exc)
        return 2
    except OSError as exc:
        eprint("错误：读取输入目标失败：%s（%s）" % (target_path, exc))
        return 2

    diff = build_diff(baseline, scan["observed"], scan["apk"])

    if args.update_baseline:
        overrides: Dict[str, Tuple[str, str]] = {}
        try:
            for raw_override in args.set_profile:
                name, code, vname = _parse_profile_override(raw_override)
                if name in overrides:
                    raise WatchError("--set-profile 重复指定了 %s" % name)
                overrides[name] = (code, vname)
            candidate, _update_meta = _prepare_baseline_update(
                baseline, scan, profile_overrides=overrides, force=args.force
            )
            action = _apply_update_guards(baseline, scan, candidate, force=args.force)
        except WatchError as exc:
            eprint("错误：%s" % exc)
            return 2

        update_info = {"requested": True, "applied": False, "beforeSha256": baseline_sha_before}
        if action == "noop":
            update_info["reason"] = "目标与基线一致（版本/清单无差异，或未显式 --set-profile）；无需写入"
            update_info["afterSha256"] = baseline_sha_before
            report = _build_report(
                mode="update-baseline",
                baseline=baseline,
                scan=scan,
                diff=diff,
                update_info=update_info,
            )
        else:
            new_bytes = canonical_json_bytes(candidate)
            try:
                atomic_write_bytes(baseline_path, new_bytes)
            except OSError as exc:
                eprint("错误：无法写入基线 %s（%s）" % (baseline_path, exc))
                return 2
            update_info["applied"] = True
            update_info["afterSha256"] = sha256_bytes(new_bytes)
            update_info["baselinePath"] = str(baseline_path)
            update_info["namedProfilesPreserved"] = sorted(baseline.get("profiles", {}).keys())
            update_info["profileOverrides"] = sorted(overrides)
            report = _build_report(
                mode="update-baseline",
                baseline=baseline,  # pre-update baseline for diff readability
                scan=scan,
                diff=diff,
                update_info=update_info,
            )
            report["baselineAfterUpdate"] = candidate
        try:
            if json_path is not None:
                atomic_write_bytes(json_path, canonical_json_bytes(report))
        except OSError as exc:
            eprint("错误：无法写入 JSON 报告：%s（%s）" % (json_path, exc))
            return 2
        sys.stdout.write(
            format_human_summary(
                report, baseline_path=baseline_path, json_path=json_path, update_requested=True
            )
        )
        return 0

    report = _build_report(
        mode="compare",
        baseline=baseline,
        scan=scan,
        diff=diff,
        update_info=update_info,
    )
    try:
        if json_path is not None:
            atomic_write_bytes(json_path, canonical_json_bytes(report))
    except OSError as exc:
        eprint("错误：无法写入 JSON 报告：%s（%s）" % (json_path, exc))
        return 2
    sys.stdout.write(
        format_human_summary(
            report, baseline_path=baseline_path, json_path=json_path, update_requested=False
        )
    )
    if args.fail_on_change and diff.get("changed"):
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
