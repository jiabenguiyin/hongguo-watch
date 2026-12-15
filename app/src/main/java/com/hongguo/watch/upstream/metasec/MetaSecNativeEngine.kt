// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream.metasec

import android.content.Context
import android.util.Log
import com.bytedance.mobsec.metasec.ml.MSB
import java.util.concurrent.atomic.AtomicReference
import ms.bd.c.k3
import org.json.JSONArray

/**
 * Device-side MetaSec signer: load official `libmetasec_ml.so` and drive the same
 * k3 command sequence used by the playback-proxy unidbg engine.
 *
 * Known blockers on a non-official package: package-name / signing-cert checks,
 * device fingerprint collection, and armeabi-v7a (7.4.9.32 APK ships arm64 only).
 */
internal object MetaSecNativeEngine {
    private const val TAG = "MetaSecNative"
    private const val APP_ID = "8662"
    private const val SETTING_CFG =
        "fidhWm1xcXVha3ZaZnF3aSc/cXdwYCknYVp2bGJrczBaZnF3aSc/cXdwYCknYVprZHNsWmZxd2knP2NkaXZgeA=="

    private val loadError = AtomicReference<String?>(null)
    private val initError = AtomicReference<String?>(null)
    @Volatile private var libraryLoaded = false
    @Volatile private var handle: Long = -1L
    @Volatile private var appContext: Context? = null

    fun lastError(): String? = initError.get() ?: loadError.get()

    fun isLibraryPresent(): Boolean {
        // Packaged only under jniLibs/arm64-v8a for the 7.4.9.32 sample.
        return try {
            val abis = android.os.Build.SUPPORTED_ABIS
            android.os.Process.is64Bit() && abis.any { it == "arm64-v8a" }
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun ensureLoaded(context: Context): Boolean {
        if (libraryLoaded) return true
        appContext = context.applicationContext
        MetaSecCallbacks.bind(context.applicationContext, "74932", "7.4.9.32")
        return try {
            // Touch MSB so LIBNAME is on the classpath before JNI_OnLoad.
            check(MSB.LIBNAME == "metasec_ml")
            try {
                System.loadLibrary("c++_shared")
            } catch (_: UnsatisfiedLinkError) {
                // Optional; libmetasec_ml NEEDED list does not require it.
            }
            System.loadLibrary("metasec_ml")
            libraryLoaded = true
            loadError.set(null)
            Log.i(TAG, "libmetasec_ml loaded")
            true
        } catch (t: Throwable) {
            loadError.set(t.message ?: t.javaClass.simpleName)
            Log.w(TAG, "load failed: ${loadError.get()}")
            false
        }
    }

    @Synchronized
    fun ensureInit(context: Context, deviceId: String, installId: String, channel: String): Boolean {
        if (!ensureLoaded(context)) return false
        if (handle != -1L) return true
        val ctx = context.applicationContext
        appContext = ctx
        return try {
            k3.a(16777219, 0, 0L, null, ctx)
            val license = loadLicense(ctx)
                ?: throw IllegalStateException("missing assets/metasec/license.b64")
            val cfg = JSONArray()
                .put(APP_ID)
                .put("")
                .put("")
                .put(license)
                .put("")
                .put(channel.ifBlank { "google" })
                .put(deviceId)
                .put("")
                .put(installId)
                .put("")
                .put("0")
                .put("-1")
                .put("99999")
                .put(deviceId)
                .put("1")
                .put(JSONArray())
                .put(JSONArray().put("kSt").put(SETTING_CFG))
            val ok = k3.a(67108865, 0, 0L, cfg.toString(), null)
            if (ok is Boolean && !ok) {
                throw IllegalStateException("MetaSec init returned false")
            }
            val h = k3.a(67108866, 0, 0L, null, null)
            handle = when (h) {
                is Long -> h
                is Number -> h.toLong()
                else -> -1L
            }
            if (handle == -1L) {
                throw IllegalStateException("MetaSec handle missing")
            }
            initError.set(null)
            Log.i(TAG, "init ok handle=$handle")
            true
        } catch (t: Throwable) {
            handle = -1L
            initError.set(t.message ?: t.javaClass.simpleName)
            Log.w(TAG, "init failed: ${initError.get()}", t)
            false
        }
    }

    @Synchronized
    fun sign(url: String, body: ByteArray?): Map<String, String>? {
        if (handle == -1L || url.isBlank()) return null
        return try {
            val bytes = body ?: ByteArray(0)
            val raw = k3.a(33554438, 0, handle, url, bytes) ?: return null
            val pairs = when (raw) {
                is Array<*> -> raw
                is Collection<*> -> raw.toTypedArray()
                else -> return null
            }
            if (pairs.isEmpty() || pairs.size % 2 != 0) return null
            val out = LinkedHashMap<String, String>()
            var i = 0
            while (i + 1 < pairs.size) {
                val k = pairs[i]?.toString()
                val v = pairs[i + 1]?.toString()
                if (!k.isNullOrEmpty() && v != null) out[k] = v
                i += 2
            }
            if (out.keys.none { it.equals("X-Khronos", ignoreCase = true) }) {
                initError.set("sign missing X-Khronos")
                null
            } else {
                out
            }
        } catch (t: Throwable) {
            initError.set(t.message ?: t.javaClass.simpleName)
            Log.w(TAG, "sign failed: ${initError.get()}", t)
            null
        }
    }

    fun reset() {
        handle = -1L
        initError.set(null)
    }

    private fun loadLicense(context: Context): String? {
        return try {
            context.assets.open("metasec/license.b64").bufferedReader().use { it.readText().trim() }
                .takeIf { it.startsWith("10CS/") }
        } catch (_: Throwable) {
            null
        }
    }
}
