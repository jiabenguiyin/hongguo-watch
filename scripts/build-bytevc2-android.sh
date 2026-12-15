#!/usr/bin/env bash
set -euo pipefail

readonly source_revision=76dd2b0546beb563fd1db56bc55cb7f0aa925015
readonly source_sha256=A81D1E2DD4895E78D0F86BC61B4AC770C440F42F5F60D0EA9D365F90511A6116
readonly source_url="https://github.com/librempeg/librempeg/archive/${source_revision}.tar.gz"

case "${1:-all}" in
    all) targets=(arm64-v8a armeabi-v7a) ;;
    arm64-v8a|armeabi-v7a) targets=("$1") ;;
    *) echo "Usage: $0 [all|arm64-v8a|armeabi-v7a]" >&2; exit 2 ;;
esac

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
    command -v sha256sum >/dev/null
    archive="${LIBREMPEG_ARCHIVE:-}"
    if [[ -z "$archive" ]]; then
        archive="$tmp_root/librempeg.tar.gz"
        curl --fail --location --retry 3 "$source_url" --output "$archive"
    fi
    echo "$source_sha256  $archive" | sha256sum --check --status || {
        echo "Pinned Librempeg source checksum mismatch" >&2
        exit 1
    }
    mkdir "$tmp_root/source"
    tar -xzf "$archive" --strip-components=1 -C "$tmp_root/source"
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
archiver="$toolchain/llvm-ar"
ranlib="$toolchain/llvm-ranlib"
strip="$toolchain/llvm-strip"
linker="$toolchain/clang++$exe_suffix"
readelf="$toolchain/llvm-readelf$exe_suffix"
strings="$toolchain/llvm-strings$exe_suffix"
make_cmd="${MAKE:-make}"
configure_host_cc=()
if [[ -n "${HOST_CC:-}" ]]; then
    configure_host_cc+=(--host-cc="$HOST_CC")
fi

build_decoder() (
    abi="$1"
    case "$abi" in
        arm64-v8a)
            arch=aarch64
            triple=aarch64-linux-android24
            machine=AArch64
            arch_flags='-march=armv8-a'
            ;;
        armeabi-v7a)
            arch=arm
            triple=armv7a-linux-androideabi24
            machine=ARM
            arch_flags='-march=armv7-a -mfloat-abi=softfp -mfpu=vfpv3-d16'
            ;;
    esac
    build_root="$tmp_root/$abi"
    mkdir "$build_root"
    cd "$build_root"
    echo "Building ByteVC2 for $abi"
    "$source_root/configure" \
        --target-os=android \
        --arch="$arch" \
        --enable-cross-compile \
        --cc="$toolchain/$triple-clang" \
        --cxx="$toolchain/$triple-clang++" \
        --ar="$archiver" \
        --nm="$toolchain/llvm-nm" \
        --ranlib="$ranlib" \
        --strip="$strip" \
        "${configure_host_cc[@]}" \
        --extra-cflags="$arch_flags -fPIC" \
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

    # Out-of-tree builds otherwise embed absolute paths (including the local
    # account name) in assertion strings. Keep paths out of the configure line too.
    source_prefix="$source_root"
    build_prefix="$build_root"
    if [[ "$ndk_host" == windows-x86_64 ]]; then
        source_prefix="$(cygpath -m "$source_root")"
        build_prefix="$(cygpath -m "$build_root")"
    fi
    printf '\nCFLAGS += -ffile-prefix-map="%s"=. -ffile-prefix-map="%s"=.\n' \
        "$source_prefix" "$build_prefix" >> ffbuild/config.mak
    "$make_cmd" -j"${JOBS:-2}" libavcodec/libavcodec.a libavutil/libavutil.a libswscale/libswscale.a

    output="$build_root/libhg_bvc2.so"

    "$linker" \
        --target="$triple" \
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
        "-I$build_root" "-I$source_root" \
        "$repo_root/app/src/main/cpp/bytevc2_jni.cpp" \
        -Wl,--start-group \
        "$build_root/libavcodec/libavcodec.a" \
        "$build_root/libswscale/libswscale.a" \
        "$build_root/libavutil/libavutil.a" \
        -Wl,--end-group \
        -landroid -llog -lm -ldl -lz \
        -o "$output"

    "$strip" --strip-unneeded "$output"
    if "$strings" "$output" | grep -F -e "$source_prefix/" -e "$build_prefix/" >/dev/null; then
        echo "Local build path found in $abi decoder" >&2
        exit 1
    fi
    "$readelf" -d "$output" | grep -q 'liblog.so' || {
        echo "Built library is missing expected Android link metadata" >&2
        exit 1
    }
    "$readelf" -h "$output" | grep -Eq "Machine: +$machine$" || {
        echo "Unexpected machine type for $abi" >&2
        exit 1
    }
    "$readelf" -lW "$output" | awk '$1 == "LOAD" { n++; if ($NF != "0x4000") bad=1 } END { exit (!n || bad) }' || {
        echo "Invalid LOAD segment alignment for $abi" >&2
        exit 1
    }
    dest="$repo_root/app/src/main/jniLibs/$abi"
    mkdir -p "$dest"
    cp "$output" "$dest/libhg_bvc2.so"
    echo "Built $dest/libhg_bvc2.so"
)

for target in "${targets[@]}"; do
    build_decoder "$target"
done
