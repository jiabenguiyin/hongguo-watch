# Librempeg ByteVC2 decoder

The optional `libhg_bvc2.so` arm64 library contains the Librempeg ByteVC2
decoder and Librempeg `libavutil` and `libswscale` code. It is built from
upstream commit
[`76dd2b0546beb563fd1db56bc55cb7f0aa925015`](https://github.com/librempeg/librempeg/tree/76dd2b0546beb563fd1db56bc55cb7f0aa925015).

Librempeg code is distributed under GPL-3.0-or-later for this build. The
decoder source itself is GPL-3.0-or-later; the build explicitly enables the
GPL version 3 option and does not enable AGPL code. The application is also
GPL-3.0-or-later. See the repository's `LICENSE` and Librempeg's `LICENSE.md`
and `COPYING.GPLv3`.

The JNI bridge in `app/src/main/cpp/bytevc2_jni.cpp` is new project code. It
links the pinned Librempeg static libraries into `libhg_bvc2.so`, which is
packaged for `arm64-v8a` only. Standard playback and the `armeabi-v7a` ABI
continue to use the existing decoders.

To reproduce the arm64 library, install the Android NDK and run
`scripts/build-bytevc2-android.sh` with `ANDROID_NDK_HOME` set. The script
downloads the pinned source archive, verifies its SHA-256, builds only the
decoder and image conversion libraries, and links the JNI bridge with Android
API 24 and 16 KB ELF page alignment.
