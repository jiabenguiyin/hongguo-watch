// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.reader

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.GeneralSecurityException
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal interface OfficialNovelTransport {
    suspend fun deviceId(): String
    suspend fun userId(): String
    suspend fun registerKey(body: JSONObject): JSONObject
    suspend fun fetchFullChapter(params: Map<String, String>): JSONObject
}

/** Account-scoped reader key/permission failure that can safely fall back to anonymous official API. */
internal class OfficialReaderAuthException(
    val code: Int,
    message: String,
) : InvalidBook(message)

/**
 * Official Hongguo / Dragon Reader chapter reader (`/reading/crypt/registerkey` +
 * `/reading/reader/full/v`).
 *
 * Uses the active Redfruit account session (cookies + account `user_id`) when signed in,
 * or the registered anonymous device (`user_id = 0`) in guest mode. Chapter text stays in
 * memory only and is never written to disk.
 */
internal class OfficialNovelReader(
    private val transport: OfficialNovelTransport,
) {
    private data class RegisteredKey(
        val keyHex: String,
        val keyVersion: Int,
        val registerTs: Int,
        val noCrypt: Boolean = false,
    )

    private val keyMutex = Mutex()
    private var cachedScope = ""
    private var latestKey: RegisteredKey? = null
    private val keysByVersion = HashMap<Int, RegisteredKey>()

    suspend fun read(bookId: String, itemId: String): PublishedChapter {
        require(Novel.ID.matches(bookId)) { "书籍编号无效" }
        require(Novel.ID.matches(itemId)) { "章节编号无效" }

        var activeKey = ensureKey(forceRefresh = false)
        repeat(2) { attempt ->
            val response = transport.fetchFullChapter(
                linkedMapOf(
                    "book_id" to bookId,
                    "item_id" to itemId,
                    "key_register_ts" to activeKey.registerTs.toString(),
                    "novel_text_type" to "0",
                    "req_type" to "0",
                ),
            )
            val topCode = response.optInt("code", -1)
            if (topCode != 0) {
                throw readerError(topCode, response.optString("message"))
            }
            val data = response.optJSONObject("data")
                ?: throw InvalidBook("本章内容为空，请稍后重试")
            val innerCode = if (data.has("code_i32") && !data.isNull("code_i32")) {
                data.optInt("code_i32", 0)
            } else {
                data.optInt("code", 0)
            }
            if (innerCode != 0) {
                throw readerError(innerCode, response.optString("message"))
            }

            val cryptStatus = data.optInt("crypt_status", 0)
            val keyVersion = data.optInt("key_version", 0)
            val compressStatus = data.optInt("compress_status", 0)
            val rawContent = data.optString("content").orEmpty()

            when (cryptStatus) {
                CRYPT_STATUS_EXPIRED -> {
                    if (attempt == 0) {
                        activeKey = ensureKey(forceRefresh = true)
                        return@repeat
                    }
                    throw InvalidBook("章节密钥已失效，请重新打开本章")
                }

                CRYPT_STATUS_PLAIN -> {
                    if (rawContent.isBlank()) throw InvalidBook("本章暂无可阅读的正文")
                    val paragraphs = OfficialNovelContentParser.extractParagraphs(rawContent)
                    return PublishedChapter(
                        paragraphs = paragraphs,
                        typeface = null,
                        preview = isPartialPreview(data, countParagraphs(paragraphs)),
                    )
                }

                CRYPT_STATUS_ENCRYPTED -> {
                    if (rawContent.isBlank()) throw InvalidBook("本章暂无可阅读的正文")
                    val decoded = if (keyVersion == Int.MIN_VALUE || activeKey.noCrypt) {
                        rawContent
                    } else {
                        var decryptKey = cachedKeyFor(keyVersion)
                        if (decryptKey == null) {
                            if (attempt == 0) {
                                val refreshed = ensureKey(forceRefresh = true)
                                if (refreshed.noCrypt) {
                                    val paragraphs = OfficialNovelContentParser.extractParagraphs(rawContent)
                                    return PublishedChapter(
                                        paragraphs = paragraphs,
                                        typeface = null,
                                        preview = isPartialPreview(data, countParagraphs(paragraphs)),
                                    )
                                }
                                if (refreshed.keyVersion == keyVersion) {
                                    decryptKey = refreshed
                                } else {
                                    activeKey = refreshed
                                    return@repeat
                                }
                            } else {
                                throw InvalidBook("章节密钥版本不匹配，请稍后重试")
                            }
                        }
                        OfficialNovelCrypto.decryptContent(
                            base64Content = rawContent,
                            contentKeyHex = decryptKey.keyHex,
                            compressed = compressStatus > 0,
                        )
                    }
                    val paragraphs = OfficialNovelContentParser.extractParagraphs(decoded)
                    return PublishedChapter(
                        paragraphs = paragraphs,
                        typeface = null,
                        preview = isPartialPreview(data, countParagraphs(paragraphs)),
                    )
                }

                else -> throw InvalidBook("章节内容状态异常，请稍后重试")
            }
        }
        throw InvalidBook("章节加载未完成，请稍后重试")
    }

    private suspend fun cachedKeyFor(version: Int): RegisteredKey? = keyMutex.withLock {
        keysByVersion[version] ?: latestKey?.takeIf { it.noCrypt || it.keyVersion == version }
    }

    private suspend fun ensureKey(forceRefresh: Boolean): RegisteredKey = keyMutex.withLock {
        val deviceId = transport.deviceId().trim()
        val userId = transport.userId().trim().ifBlank { "0" }
        val deviceIdLong = parseUnsigned64(deviceId)?.takeIf { it != 0L }
            ?: throw InvalidBook("设备身份尚未就绪，请稍后重试")
        // Official sv7/i.java:226 uses NumberUtils.parse(userId, 0L): non-numeric IDs
        // (e.g. encode_user_id / biz_user_id) default to 0L instead of failing locally.
        val userIdLong = parseUnsigned64(userId) ?: 0L
        val scope = "$deviceId:$userIdLong"
        if (scope != cachedScope) {
            cachedScope = scope
            latestKey = null
            keysByVersion.clear()
        }
        if (!forceRefresh) {
            latestKey?.let { return@withLock it }
        }
        var response = transport.registerKey(
            OfficialNovelCrypto.buildRegisterKeyRequest(deviceIdLong, userIdLong),
        )
        var code = response.optInt("code", -1)
        // If a stored account cookie was silently downgraded to guest by the server,
        // registerkey returns VERIFY_FAIL (500002) for non-zero userId; retry once with uid=0.
        if (code == CRYPT_ERR_VERIFY_FAIL && userIdLong != 0L) {
            response = transport.registerKey(
                OfficialNovelCrypto.buildRegisterKeyRequest(deviceIdLong, 0L),
            )
            code = response.optInt("code", -1)
        }
        when (code) {
            0 -> {
                val data = response.optJSONObject("data")
                    ?: throw InvalidBook("章节密钥响应为空，请稍后重试")
                val encryptedKey = data.optString("key").orEmpty()
                if (encryptedKey.isBlank()) {
                    throw InvalidBook("章节密钥不可用，请稍后重试")
                }
                val keyHex = OfficialNovelCrypto.decryptRegisterKey(encryptedKey)
                val keyVersion = data.optInt("keyver", 0)
                val registerTs = data.optInt("key_register_ts", 0)
                val registered = RegisteredKey(
                    keyHex = keyHex,
                    keyVersion = keyVersion,
                    registerTs = registerTs,
                    noCrypt = false,
                )
                latestKey = registered
                keysByVersion[keyVersion] = registered
                registered
            }

            CRYPT_ERR_DEGRADE_NO_CRYPT -> {
                val plain = RegisteredKey("", 0, 0, noCrypt = true)
                latestKey = plain
                plain
            }

            CRYPT_ERR_UNSUPPORTED_VERSION -> {
                throw InvalidBook("当前章节协议版本已停止支持，请更新应用")
            }

            else -> {
                throw readerError(code, response.optString("message"))
            }
        }
    }

    internal companion object {
        const val CRYPT_STATUS_ENCRYPTED = 0
        const val CRYPT_STATUS_PLAIN = 1
        const val CRYPT_STATUS_EXPIRED = 2
        const val CRYPT_ERR_VERIFY_FAIL = 500002
        const val CRYPT_ERR_DEGRADE_NO_CRYPT = 500003
        const val CRYPT_ERR_UNSUPPORTED_VERSION = 500006

        internal fun parseUnsigned64(raw: String): Long? {
            val clean = raw.trim()
            if (clean.isEmpty() || !clean.all { it in '0'..'9' }) return null
            return clean.toLongOrNull() ?: clean.toULongOrNull()?.toLong()
        }

        private fun countParagraphs(paragraphs: String): Int =
            paragraphs.lineSequence().count { it.isNotBlank() }

        private fun readerError(code: Int, upstreamMessage: String = ""): InvalidBook {
            val message = readerErrorMessage(code, upstreamMessage)
            return if (code in setOf(CRYPT_ERR_VERIFY_FAIL, 101030, 101009)) {
                OfficialReaderAuthException(code, message)
            } else {
                InvalidBook(message)
            }
        }

        fun isPartialPreview(data: JSONObject, extractedParagraphCount: Int? = null): Boolean {
            val total = data.optInt("paragraphs_num", 0)
            val free = data.optInt("free_para_nums", 0)
            if (total <= 0 || free !in 1 until total) return false
            if (extractedParagraphCount == null) return true
            // Only flag preview when the decrypted body is genuinely truncated near free_para_nums;
            // official ChapterInfo ignores free_para_nums when full chapter text is returned.
            return extractedParagraphCount <= free + 2 && extractedParagraphCount <= total - 2
        }

        fun readerErrorMessage(code: Int, upstreamMessage: String = ""): String = when (code) {
            500002 -> "红果账号会话校验失败，请重新登录"
            101030 -> "请先登录红果账号后阅读本章"
            101009 -> "当前红果账号暂无本章阅读权限"
            101001, 101002, 101004, 101021 -> "本章或本书已下架，暂不可阅读"
            101017 -> "本章正在审核中，请稍后再试"
            101033 -> "请求过于频繁，请稍后再试"
            110, 111, 112 -> "红果安全校验受限，请稍后重试"
            else -> {
                val safeMsg = upstreamMessage.trim().take(60)
                if (safeMsg.isNotBlank() && safeMsg.any { it.code >= 0x4E00 }) safeMsg
                else "红果章节接口暂不可用（$code），请稍后重试"
            }
        }
    }
}

internal object OfficialNovelCrypto {
    // Official Dragon/Hongguo Reader v1 AES-128-CBC master key (sv7/i.java).
    internal const val MASTER_KEY_HEX = "ac25c67ddd8f38c1b37a2348828e222e"
    private const val MAX_DECOMPRESSED_BYTES = 4 * 1024 * 1024

    fun randomIv16(): ByteArray =
        UUID.randomUUID().toString().substring(0, 16).toByteArray(Charsets.UTF_8)

    fun buildRegisterKeyRequest(
        deviceId: Long,
        userId: Long,
        iv16: ByteArray = randomIv16(),
    ): JSONObject {
        require(iv16.size == 16) { "AES IV must be 16 bytes" }
        val plain = ByteBuffer.allocate(16)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(deviceId)
            .putLong(userId)
            .array()
        val encrypted = aesCbc(Cipher.ENCRYPT_MODE, hexToBytes(MASTER_KEY_HEX), iv16, plain)
        val combined = ByteArray(iv16.size + encrypted.size)
        System.arraycopy(iv16, 0, combined, 0, iv16.size)
        System.arraycopy(encrypted, 0, combined, iv16.size, encrypted.size)
        return JSONObject()
            .put("content", combined.toByteString().base64())
            .put("keyver", 1)
    }

    fun decryptRegisterKey(base64Key: String): String {
        val decrypted = decryptWithIvPrefix(base64Key, MASTER_KEY_HEX)
        if (decrypted.size !in setOf(16, 24, 32)) {
            throw InvalidBook("章节密钥格式异常，请稍后重试")
        }
        return decrypted.joinToString("") { "%02X".format(Locale.ROOT, it.toInt() and 0xFF) }
    }

    fun decryptContent(
        base64Content: String,
        contentKeyHex: String,
        compressed: Boolean,
    ): String {
        val decrypted = decryptWithIvPrefix(base64Content, contentKeyHex)
        val payload = if (compressed) gunzipBounded(decrypted) else decrypted
        return String(payload, Charsets.UTF_8)
    }

    private fun decryptWithIvPrefix(base64: String, keyHex: String): ByteArray {
        val clean = base64.filterNot { it.isWhitespace() }
        val raw = clean.decodeBase64()?.toByteArray()
            ?: throw InvalidBook("章节密文格式无效，请稍后重试")
        if (raw.size <= 16) {
            throw InvalidBook("章节密文不完整，请稍后重试")
        }
        val iv = raw.copyOfRange(0, 16)
        val cipherBody = raw.copyOfRange(16, raw.size)
        return aesCbc(Cipher.DECRYPT_MODE, hexToBytes(keyHex), iv, cipherBody)
    }

    private fun aesCbc(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            cipher.doFinal(data)
        } catch (_: GeneralSecurityException) {
            throw InvalidBook("章节内容解密失败，请重试")
        }
    }

    private fun gunzipBounded(bytes: ByteArray): ByteArray {
        return try {
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                val out = ByteArrayOutputStream(minOf(bytes.size * 3, 65536).coerceAtLeast(1024))
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    if (out.size() + read > MAX_DECOMPRESSED_BYTES) {
                        throw InvalidBook("章节正文过大，暂无法显示")
                    }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (invalid: InvalidBook) {
            throw invalid
        } catch (_: IOException) {
            throw InvalidBook("章节内容解压失败，请重试")
        }
    }

    internal fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Hex key length must be even" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}

internal object OfficialNovelContentParser {
    private val xmlDecl = Regex("""(?is)<\?xml[^>]*\?>|<!DOCTYPE[^>]*>|<!--.*?-->""")
    private val ignoredBlocks = Regex(
        """(?is)<(head|style|script|header|footer)(?:\s[^>]*)?>.*?</\1>""",
    )
    private val headings = Regex("""(?is)<h[1-6](?:\s[^>]*)?>.*?</h[1-6]>""")
    private val paragraphTag = Regex("""(?is)<p(?:\s[^>]*)?>(.*?)</p>""")
    private val lineBreakTag = Regex("""(?i)<br\s*/?>""")
    private val blockCloseTag = Regex("""(?i)</(?:div|blk|li|blockquote|section|article|tr)>""")
    private val htmlTag = Regex("""</?[a-zA-Z][^>]*>""")
    private val entities = Regex(
        """&(#x[\da-fA-F]{1,6}|#\d{1,7}|amp|apos|quot|lt|gt|nbsp|hellip|mdash|ndash|ldquo|rdquo|lsquo|rsquo);""",
    )

    fun extractParagraphs(raw: String): String {
        val cleaned = ignoredBlocks.replace(xmlDecl.replace(raw, ""), "")
        val bodyOnly = headings.replace(cleaned, "")
        val fromParagraphs = extractFromParagraphTags(bodyOnly)
        if (fromParagraphs.isNotEmpty()) return fromParagraphs

        val fallback = extractPlainFallback(bodyOnly)
        if (fallback.isNotEmpty()) return fallback

        // Rare chapters whose only text sits inside heading tags.
        val withHeadings = extractPlainFallback(cleaned)
        if (withHeadings.isNotEmpty()) return withHeadings

        throw InvalidBook("本章暂无可阅读的正文")
    }

    private fun extractFromParagraphTags(html: String): String {
        val lines = ArrayList<String>()
        for (match in paragraphTag.findAll(html)) {
            val withBreaks = lineBreakTag.replace(match.groupValues[1], "\n")
            val stripped = htmlTag.replace(withBreaks, "")
            val decoded = decodeEntities(stripped)
            for (part in decoded.split('\n')) {
                val normalized = trimInvisible(part)
                if (normalized.isNotEmpty()) lines.add(normalized)
            }
        }
        return lines.joinToString("\n")
    }

    private fun extractPlainFallback(raw: String): String {
        val withBreaks = blockCloseTag.replace(lineBreakTag.replace(raw, "\n"), "\n")
        val stripped = htmlTag.replace(withBreaks, "")
        val decoded = decodeEntities(stripped)
        return decoded.lineSequence()
            .map(::trimInvisible)
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun trimInvisible(text: String): String =
        text.replace("\u200B", "").replace("\uFEFF", "").trim()

    private fun decodeEntities(text: String): String {
        if ('&' !in text) return text
        return entities.replace(text) { m ->
            when (val key = m.groupValues[1]) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "nbsp" -> " "
                "hellip" -> "…"
                "mdash" -> "—"
                "ndash" -> "–"
                "ldquo" -> "“"
                "rdquo" -> "”"
                "lsquo" -> "‘"
                "rsquo" -> "’"
                else -> {
                    val codePoint = if (key.startsWith("#x", ignoreCase = true)) {
                        key.drop(2).toIntOrNull(16)
                    } else {
                        key.drop(1).toIntOrNull()
                    }
                    if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                        String(Character.toChars(codePoint))
                    } else {
                        m.value
                    }
                }
            }
        }
    }
}
