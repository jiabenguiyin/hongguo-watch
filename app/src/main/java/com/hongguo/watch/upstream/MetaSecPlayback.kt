// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import android.content.Context
import com.hongguo.watch.upstream.metasec.MetaSecNativeEngine

/**
 * Optional **experimental** MetaSec path: packages proprietary `libmetasec_ml.so`
 * (official 7.4.9.32 arm64) and drives JNI `k3` init/sign.
 *
 * Default play path remains pure Kotlin Medusa V5. Enable only via Settings → 实验性.
 *
 * ## Risks / blockers
 * 1. **Legal:** closed-source `.so` inside a GPL tree — trial / half-open only; do not ship
 *    as a formal public Release until redistribution policy is settled.
 * 2. **Package / cert:** native SDK expects `com.phoenix.read` identity.
 * 3. **ABI:** sample APK has arm64-v8a only; armeabi-v7a devices stay on V5.
 * 4. **JVM unit tests** cannot load the Android native library.
 */
internal object MetaSecPlayback {
    const val NATIVE_LIB = "metasec_ml"
    const val OFFICIAL_PACKAGE = "com.phoenix.read"
    const val OFFICIAL_VERSION_CODE = "74932"
    const val OFFICIAL_VERSION_NAME = "7.4.9.32"

    @Volatile
    private var experimentalEnabled: Boolean = false

    @Volatile
    private var appContext: Context? = null

    fun bindApp(context: Context) {
        appContext = context.applicationContext
    }

    fun setExperimentalEnabled(enabled: Boolean) {
        // 冷启动默认关闭时不要触碰 MetaSecNativeEngine，避免无谓加载 JNI 桩类。
        val effective = enabled && isNativePresent()
        if (experimentalEnabled == effective) return
        experimentalEnabled = effective
        if (!effective) MetaSecNativeEngine.reset()
    }

    fun isExperimentalEnabled(): Boolean = experimentalEnabled

    /** Native library present for this process ABI (arm64 packaging). */
    fun isNativePresent(): Boolean = MetaSecNativeEngine.isLibraryPresent()

    /**
     * True only when the user turned the experimental switch on **and** the native
     * library can be loaded for this ABI. Still may fail later on package checks.
     */
    fun isAvailable(): Boolean {
        if (!experimentalEnabled) return false
        val ctx = appContext ?: return false
        return MetaSecNativeEngine.ensureLoaded(ctx)
    }

    fun lastError(): String? = MetaSecNativeEngine.lastError()

    /**
     * When experimental MetaSec is on and init succeeds, returns a signer; otherwise null
     * so callers keep [MobilePlayback.signer] (Medusa V5).
     *
     * Note: a non-null signer only means JNI init/sign returned headers. On a non-official
     * package / cert the upstream may still answer HTTP 200 with an empty body — callers
     * must [shouldFallbackToV5OnEmpty] and retry with Medusa V5.
     */
    fun signerOrNull(device: Map<String, String>): MobilePlaybackSigner? {
        if (!experimentalEnabled) return null
        val ctx = appContext ?: return null
        val did = device["device_id"].orEmpty()
        val iid = device["iid"].orEmpty()
        val channel = device["channel"].orEmpty().ifBlank { "google" }
        if (!MetaSecNativeEngine.ensureInit(ctx, did, iid, channel)) return null
        return MobilePlaybackSigner { url, body, _ ->
            val headers = MetaSecNativeEngine.sign(url, body)
            if (headers == null) {
                // Fall back per-request to V5 so one bad sign does not hard-fail playback.
                MobilePlayback.signer.sign(url, body, device)
            } else {
                MobileSignedRequest(url, headers)
            }
        }
    }

    /**
     * MetaSec may emit headers while the server still returns empty bodies (package name /
     * signing-cert mismatch vs `com.phoenix.read`). After a full empty ladder, drop MetaSec
     * for this fetch and use Medusa V5 — do not keep burning retries on the rejected signer.
     */
    fun shouldFallbackToV5OnEmpty(
        usedMetaSecSigner: Boolean,
        empty: EmptyPlaybackResponseException,
    ): Boolean = usedMetaSecSigner && empty.allCompatibilityModelsEmpty
}
