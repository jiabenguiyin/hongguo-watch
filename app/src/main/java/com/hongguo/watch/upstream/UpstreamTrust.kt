// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import com.hongguo.watch.BuildConfig
import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec

/** APK 内置的可信签名公钥。公钥来自构建配置，私钥永不进入 APK/仓库。 */
internal object UpstreamTrust {
    val keys: Map<String, PublicKey> by lazy {
        keysOf(
            keyId = BuildConfig.UPSTREAM_SIGNING_KEY_ID,
            publicKey = BuildConfig.UPSTREAM_SIGNING_PUBLIC_KEY_B64,
        )
    }

    internal fun keysOf(keyId: String, publicKey: String): Map<String, PublicKey> {
        val id = keyId.trim()
        if (id.isEmpty() || publicKey.isBlank()) return emptyMap()
        val normalized = publicKey
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .filterNot(Char::isWhitespace)
        return runCatching {
            val decoded = decode64(normalized)
            val key = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(decoded))
            mapOf(id to key)
        }.getOrDefault(emptyMap())
    }
}
