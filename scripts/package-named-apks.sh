#!/usr/bin/env bash
# 将 Gradle ABI split 产物复制为发行命名：
#   hongguo-watch-<version>-universal.apk（主推）
#   hongguo-watch-<version>-arm64-v8a.apk
#   hongguo-watch-<version>-armeabi-v7a.apk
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

mkdir -p "$OUT_DIR"

# 主推 universal；单 ABI 包仍产出，供体积敏感场景可选。
declare -a ORDER=(universal arm64-v8a armeabi-v7a)
for abi in "${ORDER[@]}"; do
  src="$SRC_DIR/app-${abi}-${VARIANT}.apk"
  dest="$OUT_DIR/hongguo-watch-${VERSION}-${abi}.apk"
  if [[ ! -s "$src" ]]; then
    echo "missing required APK: $src" >&2
    exit 1
  fi
  cp -f "$src" "$dest"
  echo "$dest ($(wc -c <"$dest") bytes)"
done

(
  cd "$OUT_DIR"
  sha256sum \
    "hongguo-watch-${VERSION}-universal.apk" \
    "hongguo-watch-${VERSION}-arm64-v8a.apk" \
    "hongguo-watch-${VERSION}-armeabi-v7a.apk" \
    > SHA256SUMS.txt
)

echo "packed version=$VERSION variant=$VARIANT → $OUT_DIR"
