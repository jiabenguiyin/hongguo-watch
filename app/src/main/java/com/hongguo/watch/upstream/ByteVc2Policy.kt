// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

/** Shared by model parsing, fallback selection and the Media3 renderer. */
internal enum class ByteVc2Policy(val maxQuality: Int, val fallbackOnly: Boolean) {
    DISABLED(0, false),
    ARM64(720, false),
    TRANSLATED_ARM64(720, true),
    ARM32(480, true);

    // Old cache entries can lack a label. The renderer still validates actual dimensions.
    fun supportsCache(quality: Int): Boolean = this != DISABLED && quality in 0..maxQuality

    // Allow a small alignment margin (e.g. 480p coded as 486 pixels).
    fun supportsSize(width: Int, height: Int): Boolean =
        this != DISABLED && width > 0 && height > 0 &&
            minOf(width, height) <= maxQuality + 16 && maxOf(width, height) <= maxQuality * 2
}
