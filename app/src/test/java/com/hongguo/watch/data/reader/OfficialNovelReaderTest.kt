package com.hongguo.watch.data.reader

import com.hongguo.watch.data.ContentRepository
import com.hongguo.watch.data.redfruit.RedfruitCloudException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class OfficialNovelReaderTest {
    @Test fun permissionAndRateLimitsStopBeforeAnySecondRequest() {
        for (error in listOf(
            RedfruitCloudException("HTTP 429", httpStatus = 429),
            RedfruitCloudException("HTTP 403", httpStatus = 403),
            OfficialReaderAuthException(101009, "暂无本章阅读权限"),
            OfficialReaderAuthException(101030, "请登录"),
        )) {
            var calls = 0
            val actual = runCatching {
                runBlocking {
                    ContentRepository.readWithOfficialFallback(
                        primary = { throw error },
                        fallback = { calls++; error("unreachable") },
                    )
                }
            }.exceptionOrNull()
            assertEquals(error, actual)
            assertEquals(0, calls)
        }
    }

    private val bookId = "7143038691944959011"
    private val chapter1 = "7173216089122439711"
    private val chapter200 = "7210342663218790964"
    private val sampleKeyHex = "00112233445566778899AABBCCDDEEFF"
    private val rotatedKeyHex = "FFEEDDCCBBAA99887766554433221100"

    private fun encryptWithIvPrefix(plain: ByteArray, keyHex: String, iv16: ByteArray): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(OfficialNovelCrypto.hexToBytes(keyHex), "AES"),
            IvParameterSpec(iv16),
        )
        val enc = cipher.doFinal(plain)
        return (iv16 + enc).toByteString().base64()
    }

    private fun gzip(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return out.toByteArray()
    }

    private fun registerResponse(keyHex: String, keyVer: Int, ts: Int = 1700000000): JSONObject {
        val iv = "0123456789abcdef".toByteArray(Charsets.UTF_8)
        val encKey = encryptWithIvPrefix(
            OfficialNovelCrypto.hexToBytes(keyHex),
            OfficialNovelCrypto.MASTER_KEY_HEX,
            iv,
        )
        return JSONObject()
            .put("code", 0)
            .put("message", "ok")
            .put(
                "data",
                JSONObject()
                    .put("key", encKey)
                    .put("keyver", keyVer)
                    .put("key_register_ts", ts),
            )
    }

    private fun encryptedChapterResponse(
        html: String,
        keyHex: String,
        keyVer: Int,
        compressed: Boolean = true,
        paragraphsNum: Int = 2,
        freeParaNums: Int = 2,
    ): JSONObject {
        val iv = "fedcba9876543210".toByteArray(Charsets.UTF_8)
        val payload = if (compressed) gzip(html) else html.toByteArray(Charsets.UTF_8)
        val enc = encryptWithIvPrefix(payload, keyHex, iv)
        return JSONObject()
            .put("code", 0)
            .put("message", "SUCCESS")
            .put(
                "data",
                JSONObject()
                    .put("crypt_status", 0)
                    .put("key_version", keyVer)
                    .put("compress_status", if (compressed) 1 else 0)
                    .put("paragraphs_num", paragraphsNum)
                    .put("free_para_nums", freeParaNums)
                    .put("content", enc),
            )
    }

    @Test
    fun registerKeyPayloadUsesLittleEndianDeviceIdAndUserIdWithAesCbc() {
        val deviceId = 1052655807118428L
        val userId = 98765432101234L
        val iv = "1234567890abcdef".toByteArray(Charsets.UTF_8)
        val request = OfficialNovelCrypto.buildRegisterKeyRequest(deviceId, userId, iv)

        assertEquals(1, request.getInt("keyver"))
        val raw = requireNotNull(request.getString("content").decodeBase64()).toByteArray()
        assertEquals(iv.toList(), raw.copyOfRange(0, 16).toList())

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(OfficialNovelCrypto.hexToBytes(OfficialNovelCrypto.MASTER_KEY_HEX), "AES"),
            IvParameterSpec(iv),
        )
        val decrypted = cipher.doFinal(raw.copyOfRange(16, raw.size))
        assertEquals(16, decrypted.size)
        val buf = ByteBuffer.wrap(decrypted).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(deviceId, buf.long)
        assertEquals(userId, buf.long)
    }

    @Test
    fun decryptsGzippedOfficialXhtmlAndStripsHeadStyleAndTitle() = runBlocking {
        var registerCalls = 0
        val sampleHtml = """<?xml version="1.0" encoding="utf-8"?>
            <html><head><style>.pageBg { color: red; }</style></head>
            <body>
            <h1 class="chapterTitle"><span>第二百章</span><br/>​纯粹的恶</h1>
            <div class="pageBg"></div>
            <p idx="0"><blk>第一段 &amp; 测试&hellip;</blk></p>
            <p idx="1"><blk>第二段<br/>换行&#x3002;</blk></p>
            </body></html>"""
        val transport = object : OfficialNovelTransport {
            override suspend fun deviceId() = "4043327435971536"
            override suspend fun userId() = "123456789"
            override suspend fun registerKey(body: JSONObject): JSONObject {
                registerCalls++
                return registerResponse(sampleKeyHex, keyVer = 101, ts = 1712345678)
            }

            override suspend fun fetchFullChapter(params: Map<String, String>): JSONObject {
                assertEquals(bookId, params["book_id"])
                assertEquals(chapter200, params["item_id"])
                assertEquals("1712345678", params["key_register_ts"])
                assertEquals("0", params["novel_text_type"])
                return encryptedChapterResponse(sampleHtml, sampleKeyHex, keyVer = 101, compressed = true)
            }
        }

        val reader = OfficialNovelReader(transport)
        val chapter = reader.read(bookId, chapter200)
        assertEquals(1, registerCalls)
        assertNull(chapter.typeface)
        assertFalse(chapter.preview)
        assertEquals("第一段 & 测试…\n第二段\n换行。", chapter.paragraphs)
    }

    @Test
    fun retriesOnceOnExpiredCryptStatus2AndCachesKeyAcrossChapters() = runBlocking {
        var registerCalls = 0
        var fetchCalls = 0
        val transport = object : OfficialNovelTransport {
            override suspend fun deviceId() = "4043327435971536"
            override suspend fun userId() = "0"
            override suspend fun registerKey(body: JSONObject): JSONObject {
                registerCalls++
                return if (registerCalls == 1) {
                    registerResponse(sampleKeyHex, keyVer = 10, ts = 100)
                } else {
                    registerResponse(rotatedKeyHex, keyVer = 20, ts = 200)
                }
            }

            override suspend fun fetchFullChapter(params: Map<String, String>): JSONObject {
                fetchCalls++
                return when (fetchCalls) {
                    1 -> JSONObject().put("code", 0).put("data", JSONObject().put("crypt_status", 2))
                    else -> encryptedChapterResponse(
                        "<header></header><article><p><blk>章节 ${params["item_id"]}</blk></p></article><footer></footer>",
                        rotatedKeyHex,
                        keyVer = 20,
                    )
                }
            }
        }

        val reader = OfficialNovelReader(transport)
        val first = reader.read(bookId, chapter1)
        val second = reader.read(bookId, chapter200)

        assertEquals("章节 $chapter1", first.paragraphs)
        assertEquals("章节 $chapter200", second.paragraphs)
        assertEquals(2, registerCalls)
        assertEquals(3, fetchCalls)
    }

    @Test
    fun refreshesKeyOnVersionMismatchAndHandlesRotation() = runBlocking {
        var registerCalls = 0
        var fetchCalls = 0
        val transport = object : OfficialNovelTransport {
            override suspend fun deviceId() = "4043327435971536"
            override suspend fun userId() = "777777"
            override suspend fun registerKey(body: JSONObject): JSONObject {
                registerCalls++
                return if (registerCalls == 1) {
                    registerResponse(sampleKeyHex, keyVer = 10, ts = 100)
                } else {
                    registerResponse(rotatedKeyHex, keyVer = 30, ts = 300)
                }
            }

            override suspend fun fetchFullChapter(params: Map<String, String>): JSONObject {
                fetchCalls++
                return if (fetchCalls == 1) {
                    // Server encrypted with an unknown key version 25 -> forces refresh + retry with ts=300
                    encryptedChapterResponse("<p>old</p>", sampleKeyHex, keyVer = 25)
                } else {
                    assertEquals("300", params["key_register_ts"])
                    encryptedChapterResponse("<p>新密钥正文</p>", rotatedKeyHex, keyVer = 30)
                }
            }
        }

        val chapter = OfficialNovelReader(transport).read(bookId, chapter200)
        assertEquals("新密钥正文", chapter.paragraphs)
        assertEquals(2, registerCalls)
        assertEquals(2, fetchCalls)
    }

    @Test
    fun handlesPlaintextCryptStatus1AndServerDegrade500003() = runBlocking {
        val plainTransport = object : OfficialNovelTransport {
            override suspend fun deviceId() = "4043327435971536"
            override suspend fun userId() = "0"
            override suspend fun registerKey(body: JSONObject) = JSONObject().put("code", 500003)
            override suspend fun fetchFullChapter(params: Map<String, String>) = JSONObject()
                .put("code", 0)
                .put(
                    "data",
                    JSONObject()
                        .put("crypt_status", 1)
                        .put("paragraphs_num", 1)
                        .put("free_para_nums", 1)
                        .put("content", "<article><p>明文降级段落</p></article>"),
                )
        }

        val result = OfficialNovelReader(plainTransport).read(bookId, chapter1)
        assertEquals("明文降级段落", result.paragraphs)
        assertFalse(result.preview)
    }

    @Test
    fun detectsPartialPreviewOnlyWhenFreeParaNumsLessThanTotal() {
        assertFalse(OfficialNovelReader.isPartialPreview(JSONObject().put("paragraphs_num", 79).put("free_para_nums", 79)))
        assertFalse(OfficialNovelReader.isPartialPreview(JSONObject().put("paragraphs_num", 79).put("free_para_nums", 0)))
        assertFalse(OfficialNovelReader.isPartialPreview(JSONObject()))
        assertTrue(OfficialNovelReader.isPartialPreview(JSONObject().put("paragraphs_num", 79).put("free_para_nums", 12)))
    }

    @Test
    fun mapsOfficialReaderErrorsAndExtractsPlainFallback() = runBlocking {
        assertTrue(OfficialNovelReader.readerErrorMessage(101030).contains("登录"))
        assertTrue(OfficialNovelReader.readerErrorMessage(101009).contains("权限"))
        assertTrue(OfficialNovelReader.readerErrorMessage(101004).contains("下架"))
        assertTrue(OfficialNovelReader.readerErrorMessage(101017).contains("审核"))
        assertTrue(OfficialNovelReader.readerErrorMessage(101033).contains("频繁"))

        assertEquals(
            "第一行\n第二行“引号”",
            OfficialNovelContentParser.extractParagraphs("<div>\u200B第一行<br/>第二行&ldquo;引号&rdquo;</div>"),
        )

        val failingTransport = object : OfficialNovelTransport {
            override suspend fun deviceId() = "4043327435971536"
            override suspend fun userId() = "0"
            override suspend fun registerKey(body: JSONObject) = registerResponse(sampleKeyHex, keyVer = 1)
            override suspend fun fetchFullChapter(params: Map<String, String>) =
                JSONObject().put("code", 101009).put("message", "no permission")
        }
        val err = assertThrows(InvalidBook::class.java) {
            runBlocking { OfficialNovelReader(failingTransport).read(bookId, chapter200) }
        }
        assertTrue(err.message.orEmpty().contains("权限"))
    }

    @Test
    fun resetsCachedKeyWhenUserOrDeviceScopeChanges() = runBlocking {
        var currentUser = "0"
        var registerCalls = 0
        val transport = object : OfficialNovelTransport {
            override suspend fun deviceId() = "4043327435971536"
            override suspend fun userId() = currentUser
            override suspend fun registerKey(body: JSONObject): JSONObject {
                registerCalls++
                return registerResponse(sampleKeyHex, keyVer = registerCalls)
            }

            override suspend fun fetchFullChapter(params: Map<String, String>) =
                encryptedChapterResponse("<p>用户 $currentUser</p>", sampleKeyHex, keyVer = registerCalls)
        }

        val reader = OfficialNovelReader(transport)
        assertEquals("用户 0", reader.read(bookId, chapter1).paragraphs)
        assertEquals(1, registerCalls)

        currentUser = "88888888"
        assertEquals("用户 88888888", reader.read(bookId, chapter1).paragraphs)
        assertEquals(2, registerCalls)
    }

    @Test
    fun fallsBackToGuestUidZeroOnRegisterKeyVerifyFail500002() = runBlocking {
        val seenUids = mutableListOf<Long>()
        val transport = object : OfficialNovelTransport {
            override suspend fun deviceId() = "4043327435971536"
            override suspend fun userId() = "987654321"
            override suspend fun registerKey(body: JSONObject): JSONObject {
                val raw = requireNotNull(body.getString("content").decodeBase64()).toByteArray()
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(OfficialNovelCrypto.hexToBytes(OfficialNovelCrypto.MASTER_KEY_HEX), "AES"),
                    IvParameterSpec(raw.copyOfRange(0, 16)),
                )
                val plain = ByteBuffer.wrap(cipher.doFinal(raw.copyOfRange(16, raw.size)))
                    .order(ByteOrder.LITTLE_ENDIAN)
                plain.long // deviceId
                val uid = plain.long
                seenUids += uid
                return if (uid != 0L) {
                    JSONObject().put("code", 500002).put("message", "verify fail")
                } else {
                    registerResponse(sampleKeyHex, keyVer = 77, ts = 777)
                }
            }

            override suspend fun fetchFullChapter(params: Map<String, String>) =
                encryptedChapterResponse("<p>回退成功</p>", sampleKeyHex, keyVer = 77)
        }

        val chapter = OfficialNovelReader(transport).read(bookId, chapter200)
        assertEquals(listOf(987654321L, 0L), seenUids)
        assertEquals("回退成功", chapter.paragraphs)
    }

    @Test
    fun nonNumericEncodeUserIdDefaultsToZeroInsteadOfFailing() = runBlocking {
        val seenUids = mutableListOf<Long>()
        val transport = object : OfficialNovelTransport {
            override suspend fun deviceId() = "4043327435971536"
            override suspend fun userId() = "MS4wLjABAAAA_encode_user_id_abc123"
            override suspend fun registerKey(body: JSONObject): JSONObject {
                val raw = requireNotNull(body.getString("content").decodeBase64()).toByteArray()
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(OfficialNovelCrypto.hexToBytes(OfficialNovelCrypto.MASTER_KEY_HEX), "AES"),
                    IvParameterSpec(raw.copyOfRange(0, 16)),
                )
                val plain = ByteBuffer.wrap(cipher.doFinal(raw.copyOfRange(16, raw.size)))
                    .order(ByteOrder.LITTLE_ENDIAN)
                plain.long // deviceId
                seenUids += plain.long
                return registerResponse(sampleKeyHex, keyVer = 12, ts = 1234)
            }

            override suspend fun fetchFullChapter(params: Map<String, String>) =
                encryptedChapterResponse("<p>第一章正文</p>", sampleKeyHex, keyVer = 12)
        }

        val chapter = OfficialNovelReader(transport).read(bookId, chapter1)
        assertEquals(listOf(0L), seenUids)
        assertEquals("第一章正文", chapter.paragraphs)
        assertFalse(chapter.preview)
    }

    @Test
    fun parsesUnsigned64BitUserIdAboveSignedLongMax() {
        val maxU64 = "18446744073709551615"
        val parsed = OfficialNovelReader.parseUnsigned64(maxU64)
        assertEquals(-1L, parsed)
        assertEquals(1234567890123456789L, OfficialNovelReader.parseUnsigned64("1234567890123456789"))
        assertNull(OfficialNovelReader.parseUnsigned64("MS4wLjABAAAA"))
        assertNull(OfficialNovelReader.parseUnsigned64("-1"))
    }

    @Test
    fun ignoresFreeParaNumsMetadataWhenFullBodyIsPresent() = runBlocking {
        val fullHtml = (1..40).joinToString("") { "<p idx=\"$it\">第${it}段正文内容</p>" }
        val transport = object : OfficialNovelTransport {
            override suspend fun deviceId() = "4043327435971536"
            override suspend fun userId() = "0"
            override suspend fun registerKey(body: JSONObject) = registerResponse(sampleKeyHex, keyVer = 5)
            override suspend fun fetchFullChapter(params: Map<String, String>) =
                encryptedChapterResponse(fullHtml, sampleKeyHex, keyVer = 5, paragraphsNum = 40, freeParaNums = 10)
        }

        val full = OfficialNovelReader(transport).read(bookId, chapter200)
        assertFalse(full.preview)
        assertEquals(40, full.paragraphs.lines().size)

        val truncatedHtml = (1..10).joinToString("") { "<p idx=\"$it\">试读第${it}段</p>" }
        val truncatedTransport = object : OfficialNovelTransport {
            override suspend fun deviceId() = "4043327435971536"
            override suspend fun userId() = "0"
            override suspend fun registerKey(body: JSONObject) = registerResponse(sampleKeyHex, keyVer = 6)
            override suspend fun fetchFullChapter(params: Map<String, String>) =
                encryptedChapterResponse(truncatedHtml, sampleKeyHex, keyVer = 6, paragraphsNum = 40, freeParaNums = 10)
        }
        val truncated = OfficialNovelReader(truncatedTransport).read(bookId, chapter200)
        assertTrue(truncated.preview)
    }

    @Test
    fun repositoryFallbackRecoversFromAccountAuthFailureAndPreview(): Unit = runBlocking {
        var fallbackCalls = 0
        val okPrimary = ContentRepository.readWithOfficialFallback(
            primary = { PublishedChapter("完整账号正文", null, preview = false) },
            fallback = {
                fallbackCalls++
                PublishedChapter("游客正文", null, preview = false)
            },
        )
        assertEquals("完整账号正文", okPrimary.paragraphs)
        assertEquals(0, fallbackCalls)

        val recoveredFrom500002 = ContentRepository.readWithOfficialFallback(
            primary = { throw OfficialReaderAuthException(500002, "会话校验失败") },
            fallback = { PublishedChapter("匿名官方完整正文", null, preview = false) },
        )
        assertEquals("匿名官方完整正文", recoveredFrom500002.paragraphs)
        assertFalse(recoveredFrom500002.preview)

        val recoveredFromCloud401 = ContentRepository.readWithOfficialFallback(
            primary = { throw RedfruitCloudException("会话失效", authenticationRejected = true, httpStatus = 401) },
            fallback = { PublishedChapter("匿名官方兜底正文", null, preview = false) },
        )
        assertEquals("匿名官方兜底正文", recoveredFromCloud401.paragraphs)

        val upgradedPreview = ContentRepository.readWithOfficialFallback(
            primary = { PublishedChapter("短试读", null, preview = true) },
            fallback = { PublishedChapter("完整的六十章正文内容，远远长于试读", null, preview = false) },
        )
        assertFalse(upgradedPreview.preview)
        assertTrue(upgradedPreview.paragraphs.contains("完整的六十章"))

        assertThrows(CancellationException::class.java) {
            runBlocking {
                ContentRepository.readWithOfficialFallback(
                    primary = { throw CancellationException("账号已切换") },
                    fallback = { PublishedChapter("不该走到这里", null, preview = false) },
                )
            }
        }
        Unit
    }
}
