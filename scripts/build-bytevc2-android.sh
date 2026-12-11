#!/usr/bin/env bash
set -euo pipefail

readonly source_revision=76dd2b0546beb563fd1db56bc55cb7f0aa925015
readonly source_sha256=A81D1E2DD4895E78D0F86BC61B4AC770C440F42F5F60D0EA9D365F90511A6116
readonly source_url="https://github.com/librempeg/librempeg/archive/${source_revision}.tar.gz"

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
tmp_root="$(mktemp -d)"
trap 'rm -rf "$tmp_root"' EXIT

if [[ -n "${LIBREMPEG_SOURCE:-}" ]]; then
    source_root="$(cd "$LIBREMPEG_SOURCE" && pwd)"
    if [[ -d "$source_root/.git" ]]; then
        [[ "$(git -C "$source_root" rev-parse HEAD)" == "$source_revision" ]] || {
            echo "LIBREMPEG_SOURCE must be pinned at $source_revision" >&2
            exit 1
        }
    elif [[ ! -f "$source_root/.source-revision" ]] ||
            [[ "$(cat "$source_root/.source-revision")" != "$source_revision" ]]; then
        echo "LIBREMPEG_SOURCE must be a git checkout or extracted pinned source with .source-revision" >&2
        exit 1
    fi
else
    command -v curl >/dev/null
    command -v sha256sum >/dev/null
    curl --fail --location --retry 3 "$source_url" --output "$tmp_root/librempeg.tar.gz"
    echo "$source_sha256  $tmp_root/librempeg.tar.gz" | sha256sum --check --status || {
        echo "Pinned Librempeg source checksum mismatch" >&2
        exit 1
    }
    mkdir "$tmp_root/source"
    tar -xzf "$tmp_root/librempeg.tar.gz" --strip-components=1 -C "$tmp_root/source"
    source_root="$tmp_root/source"
fi

: "${ANDROID_NDK_HOME:=${ANDROID_NDK_ROOT:-}}"
if [[ -z "$ANDROID_NDK_HOME" ]]; then
    echo "Set ANDROID_NDK_HOME to an installed Android NDK" >&2
    exit 1
fi
[[ -d "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" ]] || {
    echo "Invalid Android NDK path: $ANDROID_NDK_HOME" >&2
    exit 1
}

case "$(uname -s)" in
    Linux*) ndk_host=linux-x86_64; exe_suffix="" ;;
    Darwin*) ndk_host=darwin-x86_64; exe_suffix="" ;;
    MINGW*|MSYS*|CYGWIN*) ndk_host=windows-x86_64; exe_suffix=".exe" ;;
    *)
        echo "Unsupported build host: $(uname -s)" >&2
        exit 1
        ;;
esac

ndk_root="$(cd "$ANDROID_NDK_HOME" && pwd)"
toolchain="$ndk_root/toolchains/llvm/prebuilt/$ndk_host/bin"
compiler="$toolchain/aarch64-linux-android24-clang"
archiver="$toolchain/llvm-ar"
ranlib="$toolchain/llvm-ranlib"
strip="$toolchain/llvm-strip"
linker="$toolchain/clang++$exe_suffix"
readelf="$toolchain/llvm-readelf$exe_suffix"
make_cmd="${MAKE:-make}"
configure_host_cc=()
if [[ -n "${HOST_CC:-}" ]]; then
    configure_host_cc+=(--host-cc="$HOST_CC")
fi

cd "$source_root"
./configure \
    --target-os=android \
    --arch=aarch64 \
    --enable-cross-compile \
    --cc="$compiler" \
    --cxx="$toolchain/aarch64-linux-android24-clang++" \
    --ar="$archiver" \
    --nm="$toolchain/llvm-nm" \
    --ranlib="$ranlib" \
    --strip="$strip" \
    "${configure_host_cc[@]}" \
    --extra-cflags='-march=armv8-a -fPIC' \
    --extra-ldflags='-Wl,-z,max-page-size=16384' \
    --enable-gpl \
    --enable-version3 \
    --disable-agpl \
    --disable-autodetect \
    --disable-everything \
    --disable-doc \
    --disable-network \
    --disable-ffmpeg \
    --disable-ffprobe \
    --enable-decoder=bvc2,vvc \
    --enable-swscale \
    --enable-static \
    --disable-shared \
    --enable-pic \
    --disable-debug

"$make_cmd" -j"${JOBS:-2}" libavcodec/libavcodec.a libavutil/libavutil.a libswscale/libswscale.a

headers=(
    "-I$source_root"
)
output="$repo_root/app/src/main/jniLibs/arm64-v8a/libhg_bvc2.so"
mkdir -p "$(dirname "$output")"

"$linker" \
    --target=aarch64-linux-android24 \
    --sysroot="$ndk_root/toolchains/llvm/prebuilt/$ndk_host/sysroot" \
    -std=c++17 \
    -O3 \
    -fPIC \
    -fvisibility=hidden \
    -static-libstdc++ \
    -shared \
    -Wl,-soname,libhg_bvc2.so \
    -Wl,-z,max-page-size=16384 \
    -Wl,--no-undefined \
    -Wl,--gc-sections \
    "${headers[@]}" \
    "$repo_root/app/src/main/cpp/bytevc2_jni.cpp" \
    -Wl,--start-group \
    "$source_root/libavcodec/libavcodec.a" \
    "$source_root/libswscale/libswscale.a" \
    "$source_root/libavutil/libavutil.a" \
    -Wl,--end-group \
    -landroid -llog -lm -ldl -lz \
    -o "$output"

"$strip" --strip-unneeded "$output"
"$readelf" -d "$output" | grep -q 'liblog.so' || {
    echo "Built library is missing expected Android link metadata" >&2
    exit 1
}
echo "Built $output"
