// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class UpstreamConfigEnvelopeTest {
    private val keyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }
    private val keyId = "test-key-2026-12"
    private val payload = """{"schema":1,"generation":1,"revision":"r1"}"""
    private val keys = mapOf(keyId to keyPair.public)

    private fun sign(payloadBytes: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run {
            initSign(keyPair.private)
            update(payloadBytes)
            sign()
        }

    private fun envelope(
        payload: String = this.payload,
        signature: ByteArray = sign(payload.toByteArray()),
        keyId: String = this.keyId,
    ): String {
        val obj = JSONObject()
            .put("schema", 1)
            .put("keyId", keyId)
            .put("payload", payload.toByteArray().base64())
            .put("signature", signature.base64())
        return obj.toString()
    }

    @Test
    fun verifiesSignedPayloadAndRejectsTampering() {
        val raw = envelope()
        assertEquals(payload, UpstreamConfigVerifier.verify(raw, keys))

        val tamperedPayload = payload.replace("r1", "r2")
        assertNull(
            UpstreamConfigVerifier.verify(
                envelope(payload = tamperedPayload, signature = sign(payload.toByteArray())),
                keys,
            ),
        )

        val tamperedSignature = sign(payload.toByteArray()).also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertNull(UpstreamConfigVerifier.verify(envelope(signature = tamperedSignature), keys))

        assertNull(UpstreamConfigVerifier.verify(raw, emptyMap()))
        assertNull(UpstreamConfigVerifier.verify(envelope(keyId = "unknown-key"), keys))
        assertNull(UpstreamConfigVerifier.verify(envelope().replace("\"schema\":1", "\"schema\":2"), keys))
    }

    @Test
    fun rejectsOversizedEnvelopeAndPayload() {
        assertNull(UpstreamConfigVerifier.verify(" ".repeat(UpstreamConfigVerifier.MAX_ENVELOPE_BYTES + 1), keys))

        val big = "x".repeat(UpstreamManifest.MAX_PAYLOAD_BYTES + 1)
        assertNull(UpstreamConfigVerifier.verify(envelope(payload = big), keys))
    }

    @Test
    fun trustLoadsSpkiPublicKeyAndRejectsMalformedMaterial() {
        val publicB64 = keyPair.public.encoded.base64()
        val loaded = UpstreamTrust.keysOf(keyId, publicB64)
        assertEquals(setOf(keyId), loaded.keys)
        assertEquals(payload, UpstreamConfigVerifier.verify(envelope(), loaded))

        // 也接受带 PEM 头尾/空白的 Base64 SPKI。
        val pem = "-----BEGIN PUBLIC KEY-----\n$publicB64\n-----END PUBLIC KEY-----"
        assertTrue(UpstreamTrust.keysOf(keyId, pem).containsKey(keyId))

        assertTrue(UpstreamTrust.keysOf("", publicB64).isEmpty())
        assertTrue(UpstreamTrust.keysOf(keyId, "not-base64!").isEmpty())
        assertTrue(UpstreamTrust.keysOf(keyId, "AAAA").isEmpty())
    }
}
