#!/usr/bin/env bash
# 将 Gradle 产物复制为发行命名（仅 universal，内含 v7a+v8a）：
#   hongguo-watch-<version>-universal.apk
#
# 用法：
#   ./scripts/package-named-apks.sh [debug|release] [输出目录]
# 默认打测试包，发行包显式指定 release。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VARIANT="${1:-debug}"
OUT_DIR="${2:-$ROOT/dist}"

case "$VARIANT" in
  debug|release) ;;
  *)
    echo "usage: $0 [debug|release] [out-dir]" >&2
    exit 2
    ;;
esac

SRC_DIR="$ROOT/app/build/outputs/apk/$VARIANT"
if [[ ! -d "$SRC_DIR" ]]; then
  echo "missing APK outputs: $SRC_DIR (run ./gradlew :app:assembleDebug or :app:assembleRelease first)" >&2
  exit 1
fi

# Gradle 已解析构建类型后缀，直接使用实际 APK 的版本名。
if command -v python >/dev/null; then PYTHON=python; else PYTHON=python3; fi
VERSION="$("$PYTHON" - "$SRC_DIR/output-metadata.json" "$VARIANT" <<'PY'
import json, re, sys
with open(sys.argv[1], encoding="utf-8") as src:
    meta = json.load(src)
element, = meta["elements"]
version = element["versionName"]
if meta["variantName"] != sys.argv[2] or not re.fullmatch(r"[0-9]+(?:\.[0-9]+)+(?:-dev)?", version):
    raise SystemExit("Unexpected APK metadata")
print(version)
PY
)"
VERSION="${VERSION%$'\r'}"

# 无 ABI split 时为 app-<variant>.apk；兼容旧的 app-universal-<variant>.apk。
SRC=""
for candidate in \
  "$SRC_DIR/app-${VARIANT}.apk" \
  "$SRC_DIR/app-universal-${VARIANT}.apk"
do
  if [[ -s "$candidate" ]]; then
    SRC="$candidate"
    break
  fi
done
if [[ -z "$SRC" ]]; then
  echo "missing required APK under $SRC_DIR (expected app-${VARIANT}.apk)" >&2
  ls -la "$SRC_DIR" >&2 || true
  exit 1
fi

mkdir -p "$OUT_DIR"
DEST="$OUT_DIR/hongguo-watch-${VERSION}-universal.apk"
cp -f "$SRC" "$DEST"
echo "$DEST ($(wc -c <"$DEST") bytes) ← $SRC"

(
  cd "$OUT_DIR"
  sha256sum "hongguo-watch-${VERSION}-universal.apk" > SHA256SUMS.txt
)

echo "packed version=$VERSION variant=$VARIANT → $OUT_DIR (universal only)"
