#!/usr/bin/env python3
"""Extract official 红果 comment emoji shortcodes + images from com.phoenix.read APK.

SoT: APK assets/emoji_config.json + local drawable fallbacks (emoji_dr_* / res/f/d*.webp).
Gecko online pack uses the same ids under {geckoDir}/emoji/{version}/res/images/emoji_dr_{id}.png.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

# id → R.drawable resId for official 7.4.7.32 (from v27.w0.h0). Newer APKs: re-parse with --parse-dex.
RES_IDS_7_4_7_32 = {
    1: 0x7F020F0C,
    2: 0x7F020F17,
    3: 0x7F020F22,
    4: 0x7F020F2D,
    5: 0x7F020F38,
    6: 0x7F020F3D,
    7: 0x7F020F3E,
    8: 0x7F020F3F,
    9: 0x7F020F40,
    10: 0x7F020F0D,
    11: 0x7F020F0E,
    12: 0x7F020F0F,
    13: 0x7F020F10,
    14: 0x7F020F11,
    15: 0x7F020F12,
    16: 0x7F020F13,
    17: 0x7F020F14,
    18: 0x7F020F15,
    19: 0x7F020F16,
    20: 0x7F020F18,
    21: 0x7F020F19,
    22: 0x7F020F1A,
    23: 0x7F020F1B,
    24: 0x7F020F1C,
    25: 0x7F020F1D,
    26: 0x7F020F1E,
    27: 0x7F020F1F,
    28: 0x7F020F20,
    29: 0x7F020F21,
    30: 0x7F020F23,
    31: 0x7F020F24,
    32: 0x7F020F25,
    33: 0x7F020F26,
    34: 0x7F020F27,
    35: 0x7F020F28,
    36: 0x7F020F29,
    37: 0x7F020F2A,
    38: 0x7F020F2B,
    39: 0x7F020F2C,
    40: 0x7F020F2E,
    41: 0x7F020F2F,
    42: 0x7F020F30,
    43: 0x7F020F31,
    44: 0x7F020F32,
    45: 0x7F020F33,
    46: 0x7F020F34,
    47: 0x7F020F35,
    48: 0x7F020F36,
    49: 0x7F020F37,
    50: 0x7F020F39,
    51: 0x7F020F3A,
    52: 0x7F020F3B,
    53: 0x7F020F3C,
}

NOTICE = """Official 红果 (com.phoenix.read) comment emoji assets.

Source: official APK assets/emoji_config.json + local R.drawable fallbacks
(see docs/official-comment-emoji.md). Gecko channel name: emoji
({geckoDir}/emoji/{version}/res/images/emoji_dr_{id}.png).

Copyright: Beijing ByteDance / 红果短剧. Bundled only for display parity
in this non-commercial client; not a redistributable sticker pack.
Do not substitute Douyin / Fluent / third-party packs as source of truth.
"""


def find_aapt() -> str:
    env = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    candidates = []
    if env:
        bt = Path(env) / "build-tools"
        if bt.is_dir():
            candidates.extend(sorted(bt.glob("*/aapt"), reverse=True))
    which = shutil.which("aapt")
    if which:
        candidates.append(Path(which))
    for c in candidates:
        if c.is_file():
            return str(c)
    raise SystemExit("aapt not found; set ANDROID_HOME or install build-tools")


def load_config(z: zipfile.ZipFile) -> dict:
    raw = z.read("assets/emoji_config.json")
    return json.loads(raw.decode("utf-8-sig"))


def resid_paths(apk: Path, aapt: str) -> dict[str, tuple[str, str]]:
    dump = subprocess.check_output(
        [aapt, "dump", "--values", "resources", str(apk)],
        text=True,
        errors="ignore",
    )
    out: dict[str, tuple[str, str]] = {}
    cur = None
    for line in dump.splitlines():
        m = re.search(
            r"resource (0x7f02[0-9a-f]+) com\.phoenix\.read:drawable/([^:\s]+):",
            line,
        )
        if m:
            cur = (m.group(1).lower(), m.group(2))
            continue
        if cur:
            m2 = re.search(r'\(string8\) "(res/[^"]+)"', line)
            if m2:
                out[cur[0]] = (cur[1], m2.group(1))
                cur = None
    return out


def parse_dex_map(apk: Path) -> dict[int, int] | None:
    """Best-effort: dexdump h0 and recover id→resId pairs (needs dexdump on PATH/SDK)."""
    dexdump = shutil.which("dexdump")
    if not dexdump:
        env = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        if env:
            hits = sorted(Path(env).glob("build-tools/*/dexdump"), reverse=True)
            if hits:
                dexdump = str(hits[0])
    if not dexdump:
        return None
    with zipfile.ZipFile(apk) as z:
        # Prefer the dex that contains emoji_config.json
        target = None
        for name in z.namelist():
            if name.endswith(".dex") and b"emoji_config.json" in z.read(name):
                target = name
                break
        if not target:
            return None
        tmp = Path("/tmp/hongguo-emoji-parse.dex")
        tmp.write_bytes(z.read(target))
    dump = subprocess.check_output([dexdump, "-d", str(tmp)], text=True, errors="ignore")
    # Narrow to h0 method body if present
    idx = dump.find('name          : \'h0\'')
    if idx < 0:
        idx = dump.find("emoji_config.json")
    chunk = dump[idx : idx + 200000] if idx >= 0 else dump
    mapping: dict[int, int] = {}
    lines = chunk.splitlines()
    for i, line in enumerate(lines):
        m = re.search(r'const-string v7, "(\d+)"', line)
        if not m:
            continue
        key = int(m.group(1))
        for j in range(i + 1, min(i + 12, len(lines))):
            m2 = re.search(r"const v5,.*// #(7f02[0-9a-fA-F]{4})", lines[j])
            if m2:
                mapping[key] = int(m2.group(1), 16)
                break
            if "const-string v7" in lines[j]:
                break
    return mapping if len(mapping) >= 40 else None


def extract(apk: Path, out_dir: Path, parse_dex: bool) -> None:
    aapt = find_aapt()
    with zipfile.ZipFile(apk) as z:
        cfg = load_config(z)
        datas = cfg.get("datas") or {}
        paths = resid_paths(apk, aapt)
        id_map = parse_dex_map(apk) if parse_dex else None
        if not id_map:
            id_map = dict(RES_IDS_7_4_7_32)
            print("using embedded resId table for 7.4.7.32", file=sys.stderr)
        else:
            print(f"parsed {len(id_map)} id→resId pairs from dex", file=sys.stderr)

        if out_dir.exists():
            for p in out_dir.iterdir():
                if p.is_file():
                    p.unlink()
        out_dir.mkdir(parents=True, exist_ok=True)

        name_to_file: dict[str, str] = {}
        for id_str, tag in sorted(datas.items(), key=lambda kv: int(kv[0])):
            eid = int(id_str)
            resid = id_map.get(eid)
            if resid is None:
                raise SystemExit(f"missing resId for emoji id {eid}")
            key = f"0x{resid:08x}"
            hit = paths.get(key)
            if not hit:
                raise SystemExit(f"aapt path missing for {key} (id {eid})")
            _drawable, apk_path = hit
            data = z.read(apk_path)
            ext = Path(apk_path).suffix or ".webp"
            fname = f"emoji_dr_{eid}{ext}"
            (out_dir / fname).write_bytes(data)
            name_to_file[tag.strip("[]")] = fname
            print(f"{eid:>2} {tag} -> {fname} ({apk_path})")

        (out_dir / "map.json").write_text(
            json.dumps(name_to_file, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
        (out_dir / "emoji_config.json").write_bytes(z.read("assets/emoji_config.json"))
        (out_dir / "NOTICE.txt").write_text(NOTICE, encoding="utf-8")
        print(f"wrote {len(name_to_file)} emoji files to {out_dir}")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("apk", type=Path, help="Official com.phoenix.read APK")
    ap.add_argument(
        "--out-assets",
        type=Path,
        default=Path("app/src/main/assets/comment_emoji"),
        help="Destination assets/comment_emoji directory",
    )
    ap.add_argument(
        "--parse-dex",
        action="store_true",
        help="Re-parse id→resId from dexdump instead of the 7.4.7.32 table",
    )
    args = ap.parse_args()
    if not args.apk.is_file():
        raise SystemExit(f"APK not found: {args.apk}")
    extract(args.apk, args.out_assets, args.parse_dex)


if __name__ == "__main__":
    main()
