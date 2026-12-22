package com.hongguo.watch.data.redfruit

import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.json.JSONTokener
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal object RedfruitCredentialTransfer {
    const val MAX_SIZE = 65536
    private const val FORMAT = "hongguo-watch-login-v2"
    private val random = SecureRandom()
    private val envelope = Regex("""\s*\{\s*"$FORMAT"\s*:\s*"([A-Za-z0-9_-]+={0,2})"\s*\}\s*""")

    private const val PLAIN_FORMAT = "hongguo-watch-login-plain-v1"
    private val fields = setOf("format", "owner", "cookie", "token", "passportUserId")

    class Import(val credentials: RedfruitCredentials, val owner: String)

    private fun encodePlain(credentials: RedfruitCredentials, owner: String): String {
        val json = JSONObject()
            .put("format", PLAIN_FORMAT)
            .put("owner", owner)
            .put("cookie", credentials.cookie)
            .put("token", credentials.token)
            .put("passportUserId", credentials.passportUserId)
            .toString()
        require(json.toByteArray().size <= MAX_SIZE)
        return json
    }

    private fun decodePlain(json: String): Import {
        require(json.length <= MAX_SIZE && json.toByteArray().size <= MAX_SIZE && '\u0000' !in json)
        // Android 的 JSONObject 会覆盖重复键。逐项读取，拒绝重复键、数组、嵌套对象和尾随内容。
        val input = JSONTokener(json.removePrefix("\uFEFF"))
        val values = mutableMapOf<String, String>()
        require(input.nextClean() == '{')
        repeat(fields.size) { index ->
            if (index > 0) require(input.nextClean() == ',')
            require(input.nextClean() == '"')
            val key = input.nextString('"')
            require(key in fields && key !in values)
            require(input.nextClean() == ':' && input.nextClean() == '"')
            values[key] = input.nextString('"')
        }
        require(input.nextClean() == '}' && input.nextClean() == '\u0000')
        require(values["format"] == PLAIN_FORMAT)
        val owner = values.getValue("owner")
        val cookie = values.getValue("cookie")
        val token = values.getValue("token")
        val uid = values.getValue("passportUserId")
        require(owner.isNotBlank() && cookie.isNotBlank())
        require(cookie.all { it in ' '..'~' } && token.all { it in ' '..'~' })
        require(uid.length <= 30 && uid.all { it in '0'..'9' })
        return Import(RedfruitCredentials(cookie, token, uid), owner)
    }

    fun isEncrypted(json: String): Boolean =
        json.length <= MAX_SIZE && envelope.matches(json.removePrefix("\uFEFF"))

    fun validPassword(password: String): Boolean =
        password.isNotEmpty() && password.all { it in '!'..'~' }

    // 仅在用户明确确认明文导出后传 null，空密码不会降级成明文。
    fun export(credentials: RedfruitCredentials, owner: String, password: String?): String {
        if (password == null) return encodePlain(credentials, owner)
        require(validPassword(password))
        val salt = ByteArray(16).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val plain = encodePlain(credentials, owner).toByteArray()
        val encrypted = try {
            cipher(Cipher.ENCRYPT_MODE, password, salt, nonce).doFinal(plain)
        } finally {
            plain.fill(0)
        }
        val payload = (salt + nonce + encrypted).toByteString().base64Url()
        val json = """{"$FORMAT":"$payload"}"""
        require(json.length <= MAX_SIZE)
        return json
    }

    fun decode(json: String, password: String = ""): Import {
        require(json.length <= MAX_SIZE)
        if (!isEncrypted(json)) return decodePlain(json)
        require(validPassword(password))

        val encoded = requireNotNull(envelope.matchEntire(json.removePrefix("\uFEFF"))).groupValues[1]
        val bytes = requireNotNull(encoded.decodeBase64())
        require(bytes.size > 44 && bytes.base64Url() == encoded)
        val raw = bytes.toByteArray()
        val plain = cipher(Cipher.DECRYPT_MODE, password, raw.copyOfRange(0, 16), raw.copyOfRange(16, 28))
            .doFinal(raw, 28, raw.size - 28)
        return try {
            decodePlain(String(plain, Charsets.UTF_8))
        } finally {
            plain.fill(0)
        }
    }

    private fun cipher(mode: Int, password: String, salt: ByteArray, nonce: ByteArray): Cipher {
        // 兼容 API 24/25，所有设备使用相同的口令派生参数。
        val spec = PBEKeySpec(password.toCharArray(), salt, 1_300_000, 128)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            try {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(FORMAT.toByteArray())
            } finally {
                key.fill(0)
            }
        }
    }
}
