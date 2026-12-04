#!/usr/bin/env bash
# 将 Gradle 产物复制为发行命名（仅 universal，内含 v7a+v8a）：
#   hongguo-watch-<version>-universal.apk
#
# 用法：
#   ./scripts/package-named-apks.sh [debug|release] [输出目录]
# 默认：debug → dist/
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

VERSION="$(
  awk -F'"' '/versionName[[:space:]]*=/ { print $2; exit }' "$ROOT/app/build.gradle.kts"
)"
if [[ -z "$VERSION" ]]; then
  echo "failed to read versionName from app/build.gradle.kts" >&2
  exit 1
fi

SRC_DIR="$ROOT/app/build/outputs/apk/$VARIANT"
if [[ ! -d "$SRC_DIR" ]]; then
  echo "missing APK outputs: $SRC_DIR (run ./gradlew :app:assembleDebug or :app:assembleRelease first)" >&2
  exit 1
fi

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
