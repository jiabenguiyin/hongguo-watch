package com.hongguo.watch.diag

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal object DiagUploader {
    data class Result(val uploadedEventCount: Int)

    class UploadFailedException(
        override val message: String = "诊断上传失败，请稍后重试",
        cause: Throwable? = null,
    ) : IllegalStateException(message, cause)

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    fun uploadEvents(
        installId: String,
        eventLines: List<String>,
        batchSize: Int = 8,
    ): Result {
        val endpoint = DiagUploadEndpoint.resolve(BuildConfig.DIAG_UPLOAD_URL)
            ?: throw UploadFailedException("未配置诊断上传地址")
        if (installId.isBlank()) throw UploadFailedException("缺少安装标识")
        if (eventLines.isEmpty()) return Result(0)

        var uploaded = 0
        var index = 0
        while (index < eventLines.size) {
            val batchLines = eventLines.subList(index, minOf(index + batchSize, eventLines.size))
            val events = JSONArray()
            for (line in batchLines) {
                runCatching { events.put(JSONObject(line)) }
            }
            if (events.length() > 0) {
                postBatch(endpoint, installId, events)
                uploaded += events.length()
            }
            index += batchLines.size
        }
        return Result(uploaded)
    }

    private fun postBatch(endpoint: String, installId: String, events: JSONArray) {
        val payload = JSONObject()
            .put("install_id", installId)
            .put("events", events)
        var last: Exception? = null
        repeat(3) { attempt ->
            try {
                val request = Request.Builder()
                    .url(endpoint)
                    .header("User-Agent", "HongguoDiagTool/${BuildConfig.VERSION_NAME}")
                    .header("Accept", "application/json")
                    .post(payload.toString().toRequestBody(jsonMedia))
                    .build()
                http.newCall(request).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
                    val code = JSONObject(text).optInt("code", -1)
                    if (code == 200) return
                    throw UploadFailedException("诊断服务器未接受日志")
                }
            } catch (reject: UploadFailedException) {
                throw reject
            } catch (error: Exception) {
                last = error
                if (attempt < 2) Thread.sleep(if (attempt == 0) 400L else 1200L)
            }
        }
        throw UploadFailedException(cause = last)
    }
}
