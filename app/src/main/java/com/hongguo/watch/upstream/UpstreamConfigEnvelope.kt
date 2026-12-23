// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import java.security.PublicKey
import java.security.Signature
import org.json.JSONObject

/**
 * 服务端签名的远程接口清单信封。
 *
 * `payload` 是 Base64 的 manifest JSON 字节；`signature` 是对「解码后的 payload 字节」生成的
 * ECDSA P-256 / SHA-256 / DER 签名。客户端先验签再解析，避免把被篡改的 JSON 应用到路由。
 */
internal object UpstreamConfigVerifier {
    const val ENVELOPE_SCHEMA = 1
    const val MAX_ENVELOPE_BYTES = 30 * 1024
    private const val MIN_SIGNATURE_BYTES = 8
    private const val MAX_SIGNATURE_BYTES = 128
    private val KEY_ID = Regex("[A-Za-z0-9._-]{1,64}")

    /** 验证成功返回 payload 的 UTF-8 JSON 文本；任何异常都返回 null。 */
    fun verify(raw: String, keys: Map<String, PublicKey>): String? {
        if (raw.isBlank() || raw.toByteArray(Charsets.UTF_8).size > MAX_ENVELOPE_BYTES) return null
        return runCatching {
            val root = JSONObject(raw)
            require(root.optInt("schema", -1) == ENVELOPE_SCHEMA)
            val keyId = root.optString("keyId").trim()
            require(KEY_ID.matches(keyId))
            val key = keys[keyId] ?: error("unknown signing key")
            val payloadB64 = root.optString("payload")
            val signatureB64 = root.optString("signature")
            require(payloadB64.isNotBlank() && signatureB64.isNotBlank())
            val payload = decode64(payloadB64)
            require(payload.isNotEmpty() && payload.size <= UpstreamManifest.MAX_PAYLOAD_BYTES)
            val signature = decode64(signatureB64)
            require(signature.size in MIN_SIGNATURE_BYTES..MAX_SIGNATURE_BYTES)
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(key)
            verifier.update(payload)
            require(verifier.verify(signature))
            payload.toString(Charsets.UTF_8)
        }.getOrNull()
    }
}
