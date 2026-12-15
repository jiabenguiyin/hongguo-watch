// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data.cache

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

internal enum class DownloadStatus {
    QUEUED, PAUSED, QUALITY, SOURCE_FAILED, TRANSFER_FAILED, NO_SPACE;

    val failed get() = this == SOURCE_FAILED || this == TRANSFER_FAILED || this == NO_SPACE
}

internal data class DownloadTask(
    val request: VideoCacheRequest,
    val batch: String,
    val quality: Int,
    val withDanmaku: Boolean,
    val multiple: Boolean,
    val allowHigher: Boolean? = null,
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val offered: Int = 0,
) {
    val id = VideoCacheEntry.cacheId(request.seriesId, request.episodeId)
}

/** 仅记录用户的选集和画质决定。按批次共享元数据，不保存取流地址、密钥、凭据或逐块进度。 */
internal class DownloadQueueStore(private val file: File) {
    private val backup = File(file.parentFile, file.name + ".bak")

    fun read(): List<DownloadTask> {
        val source = when {
            file.isFile -> file
            backup.isFile -> backup
            else -> return emptyList()
        }
        val batches = JSONArray(source.readText())
        return buildList {
            for (i in 0 until batches.length()) {
                val batch = batches.optJSONObject(i) ?: continue
                val key = batch.optString("batch")
                val series = batch.optString("series")
                if (key.isBlank() || series.isBlank()) continue
                val items = batch.optJSONArray("items") ?: continue
                val allowHigher = if (batch.has("allowHigher")) batch.optBoolean("allowHigher") else null
                for (j in 0 until items.length()) {
                    val ep = items.optJSONObject(j) ?: continue
                    val episodeId = ep.optString("id")
                    if (episodeId.isBlank()) continue
                    val status = DownloadStatus.entries.firstOrNull { it.name == ep.optString("state") }
                        ?: DownloadStatus.PAUSED
                    add(DownloadTask(
                        request = VideoCacheRequest(
                            series, episodeId, batch.optString("title"), ep.optInt("number"), batch.optString("cover"),
                        ),
                        batch = key,
                        quality = batch.optInt("quality", 480).coerceIn(240, 1080),
                        withDanmaku = batch.optBoolean("danmaku"),
                        multiple = batch.optBoolean("multiple"),
                        allowHigher = allowHigher,
                        status = status,
                        offered = ep.optInt("offered"),
                    ))
                }
            }
        }.distinctBy { it.id }
    }

    fun write(tasks: List<DownloadTask>) {
        val batches = JSONArray()
        for ((key, group) in tasks.groupBy { it.batch }) {
            val first = group.first()
            val items = JSONArray()
            for (task in group) {
                items.put(JSONObject()
                    .put("id", task.request.episodeId)
                    .put("number", task.request.episodeNumber)
                    .put("state", task.status.name)
                    .put("offered", task.offered))
            }
            batches.put(JSONObject()
                .put("batch", key)
                .put("series", first.request.seriesId)
                .put("title", first.request.seriesTitle)
                .put("cover", first.request.cover)
                .put("quality", first.quality)
                .put("danmaku", first.withDanmaku)
                .put("multiple", first.multiple)
                .apply { first.allowHigher?.let { put("allowHigher", it) } }
                .put("items", items))
        }
        val temp = File(file.parentFile, file.name + ".tmp")
        try {
            temp.outputStream().use {
                it.write(batches.toString().toByteArray())
                it.fd.sync()
            }
            if (!temp.renameTo(file)) {
                // 部分文件系统不允许覆盖已有文件。换名过程中退出时，read 会回退到上一次的完整快照。
                if (!file.isFile || (backup.exists() && !backup.delete()) || !file.renameTo(backup)) {
                    throw IOException("无法保存下载列表")
                }
                if (!temp.renameTo(file)) {
                    backup.renameTo(file)
                    throw IOException("无法提交下载列表")
                }
            }
            backup.delete()
        } finally {
            temp.delete()
        }
    }
}
