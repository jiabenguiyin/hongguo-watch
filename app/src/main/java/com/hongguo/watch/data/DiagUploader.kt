package com.hongguo.watch.data

import com.hongguo.watch.BuildConfig
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 诊断上传：
 * 1. 已配置 [BuildConfig.DIAG_UPLOAD_URL] → 自建 `POST …/terminal/upload/diagnostics`
 *    （`{install_id, events}`，成功 `code==200`；APK 无密钥）
 * 2. 未配置 → 公开粘贴降级（开发/未部署服务时）
 */
object DiagUploader {
    data class Result(
        val url: String,
        val channel: String,
        /** 自建通道成功上传的事件条数；粘贴通道为 0。 */
        val uploadedEventCount: Int = 0,
    )

    /** 公开通道或自建通道失败时抛出，[message] 已是可直接展示的中文。 */
    class UploadFailedException(
        override val message: String = "诊断上传失败，请稍后重试",
        cause: Throwable? = null,
    ) : IllegalStateException(message, cause)

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val plain = "text/plain; charset=utf-8".toMediaType()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    /**
     * 自建诊断 API：分批上传 NDJSON 事件。
     * [onBatchAccepted] 在每批 `code==200` 后回调（用于删除本机已传行）。
     */
    fun uploadEvents(
        installId: String,
        eventLines: List<String>,
        batchSize: Int = DEFAULT_BATCH_SIZE,
        onBatchAccepted: (linesConsumed: Int) -> Unit = {},
    ): Result {
        val endpoint = DiagUploadEndpoint.resolve(BuildConfig.DIAG_UPLOAD_URL)
            ?: throw UploadFailedException("未配置诊断上传地址")
        if (installId.isBlank()) throw UploadFailedException("缺少安装标识")
        if (eventLines.isEmpty()) {
            return Result(url = "", channel = "terminal", uploadedEventCount = 0)
        }

        var uploaded = 0
        var index = 0
        while (index < eventLines.size) {
            val batchLines = eventLines.subList(index, minOf(index + batchSize, eventLines.size))
            val events = JSONArray()
            for (line in batchLines) {
                try {
                    events.put(JSONObject(line))
                } catch (_: Exception) {
                    // 跳过损坏行，仍计入消费以免卡死
                }
            }
            if (events.length() == 0) {
                onBatchAccepted(batchLines.size)
                index += batchLines.size
                continue
            }
            postDiagnosticsBatch(endpoint, installId, events)
            onBatchAccepted(batchLines.size)
            uploaded += events.length()
            index += batchLines.size
        }
        return Result(url = "", channel = "terminal", uploadedEventCount = uploaded)
    }

    /** 未配置自建 URL 时的粘贴降级。 */
    fun uploadPaste(report: String): Result {
        val failures = ArrayList<String>(4)
        val attempts: List<() -> Result> = listOf(
            { postRaw("https://paste.rs", report, channel = "paste.rs") },
            { postPasteGg(report) },
            { postDpaste(report) },
            { postUguu(report) },
            { postTmpfiles(report) },
        )
        for (attempt in attempts) {
            try {
                return attempt()
            } catch (error: Throwable) {
                failures += error.message?.take(80).orEmpty()
            }
        }
        throw UploadFailedException(
            message = "诊断上传失败，请稍后重试",
            cause = IllegalStateException(failures.filter { it.isNotBlank() }.joinToString(" | ")),
        )
    }

    fun hasTerminalEndpoint(): Boolean =
        DiagUploadEndpoint.resolve(BuildConfig.DIAG_UPLOAD_URL) != null

    private fun postDiagnosticsBatch(endpoint: String, installId: String, events: JSONArray) {
        val payload = JSONObject()
            .put("install_id", installId)
            .put("events", events)
        var lastError: Exception? = null
        repeat(UPLOAD_MAX_ATTEMPTS) { attempt ->
            try {
                val request = Request.Builder()
                    .url(endpoint)
                    .header("User-Agent", userAgent())
                    .header("Accept", "application/json")
                    .post(payload.toString().toRequestBody(jsonMedia))
                    .build()
                http.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code}")
                    }
                    val root = JSONObject(text)
                    val code = root.optInt("code", -1)
                    if (code == 200) return
                    // 服务端明确拒绝：不重试本批
                    throw UploadFailedException("诊断服务器未接受日志")
                }
            } catch (reject: UploadFailedException) {
                throw reject
            } catch (error: Exception) {
                lastError = error
                if (attempt < UPLOAD_MAX_ATTEMPTS - 1) {
                    try {
                        Thread.sleep(if (attempt == 0) 400L else 1200L)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw UploadFailedException(cause = interrupted)
                    }
                }
            }
        }
        throw UploadFailedException(
            message = "诊断上传失败，请稍后重试",
            cause = lastError,
        )
    }

    private fun postRaw(url: String, body: String, channel: String): Result {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent())
            .header("Accept", "text/plain")
            .post(body.toRequestBody(plain))
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string()?.trim().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("$channel HTTP ${response.code}")
            }
            val link = extractUrl(text)
                ?: throw IllegalStateException("$channel 未返回链接")
            return Result(url = link, channel = channel)
        }
    }

    private fun postPasteGg(report: String): Result {
        val payload = JSONObject()
            .put("name", "hongguo-watch-diag")
            .put("description", "HongguoWatch diagnostic")
            .put("visibility", "unlisted")
            .put(
                "files",
                JSONArray().put(
                    JSONObject()
                        .put("name", "hongguo-watch-diag.txt")
                        .put(
                            "content",
                            JSONObject()
                                .put("format", "text")
                                .put("value", report),
                        ),
                ),
            )
        val request = Request.Builder()
            .url("https://api.paste.gg/v1/pastes")
            .header("User-Agent", userAgent())
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("paste.gg HTTP ${response.code}")
            }
            val root = JSONObject(text)
            if (root.optString("status") != "success") {
                throw IllegalStateException("paste.gg 状态异常")
            }
            val id = root.optJSONObject("result")?.optString("id").orEmpty()
            if (id.isBlank()) throw IllegalStateException("paste.gg 未返回链接")
            return Result(url = "https://paste.gg/p/anonymous/$id", channel = "paste.gg")
        }
    }

    private fun postDpaste(report: String): Result {
        val form = okhttp3.FormBody.Builder()
            .add("content", report)
            .add("syntax", "text")
            .add("expiry_days", "7")
            .build()
        val request = Request.Builder()
            .url("https://dpaste.com/api/v2/")
            .header("User-Agent", userAgent())
            .header("Accept", "text/plain")
            .post(form)
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string()?.trim().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("dpaste HTTP ${response.code}")
            }
            val link = extractUrl(text)
                ?: throw IllegalStateException("dpaste 未返回链接")
            return Result(url = link, channel = "dpaste")
        }
    }

    private fun postUguu(report: String): Result {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "files[]",
                "hongguo-watch-diag.txt",
                report.toRequestBody(plain),
            )
            .build()
        val request = Request.Builder()
            .url("https://uguu.se/upload.php")
            .header("User-Agent", userAgent())
            .post(body)
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("uguu.se HTTP ${response.code}")
            }
            val root = JSONObject(text)
            if (!root.optBoolean("success", false)) {
                throw IllegalStateException("uguu.se 上传失败")
            }
            val files = root.optJSONArray("files")
            val url = files?.optJSONObject(0)?.optString("url").orEmpty()
            if (url.isBlank() || !url.startsWith("http")) {
                throw IllegalStateException("uguu.se 未返回链接")
            }
            return Result(url = url, channel = "uguu.se")
        }
    }

    private fun postTmpfiles(report: String): Result {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart(
                "file",
                "hongguo-watch-diag.txt",
                report.toRequestBody(plain),
            )
            .build()
        val request = Request.Builder()
            .url("https://tmpfiles.org/api/v1/upload")
            .header("User-Agent", userAgent())
            .post(body)
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("tmpfiles HTTP ${response.code}")
            }
            val root = JSONObject(text)
            if (root.optString("status") != "success") {
                throw IllegalStateException("tmpfiles 状态异常")
            }
            val pageUrl = root.optJSONObject("data")?.optString("url").orEmpty()
            if (pageUrl.isBlank() || !pageUrl.startsWith("http")) {
                throw IllegalStateException("tmpfiles 未返回链接")
            }
            val direct = pageUrl.replace("://tmpfiles.org/", "://tmpfiles.org/dl/")
            return Result(url = direct, channel = "tmpfiles.org")
        }
    }

    private fun extractUrl(text: String): String? {
        val line = text.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("http") }
        return line?.takeWhile { !it.isWhitespace() }
    }

    private fun userAgent(): String = "HongguoWatch/${BuildConfig.VERSION_NAME}"

    const val DEFAULT_BATCH_SIZE = 12
    private const val UPLOAD_MAX_ATTEMPTS = 3
}
