// SPDX-License-Identifier: GPL-3.0-only
// Adapted from N3urda/hongguoTV PlaybackModels.kt for watch App-path use.
package com.hongguo.watch.upstream

import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** A classified source failure from the upstream status or playback model. */
class PlaybackSourceException(
    val reason: Reason,
    val upstreamCode: Int? = null,
    val modelIssue: ModelIssue? = null,
    val drops: RenditionDrops? = null,
) : IOException(
    when (reason) {
        Reason.REJECTED -> "上游拒绝播放请求（错误码 $upstreamCode），请稍后手动重试"
        Reason.HTTP_REJECTED -> when (upstreamCode) {
            429 -> "播放请求过于频繁，请稍后重试"
            else -> "播放请求未成功（HTTP $upstreamCode），请稍后重试"
        }
        Reason.TEMPORARY_UNAVAILABLE -> "播放服务暂时不可用（HTTP $upstreamCode），请稍后重试"
        Reason.NO_CONTENT -> "官方接口限流，暂未返回播放信息，请稍后重试"
        Reason.INVALID_RESPONSE -> "播放信息格式异常，请稍后手动重试"
        Reason.NO_PLAYABLE_SOURCE -> if (drops?.onlyByteVc2 == true) {
            "本次返回的 ByteVC2 画质在此设备上不可用，请稍后重试"
        } else "片源服务暂未提供可播放地址，请换一集或稍后再试"
    },
) {
    enum class Reason { REJECTED, HTTP_REJECTED, TEMPORARY_UNAVAILABLE, NO_CONTENT, INVALID_RESPONSE, NO_PLAYABLE_SOURCE }
    enum class ModelIssue { MODEL_MISSING, MODEL_INVALID, NO_RENDITIONS, UNUSABLE_RENDITIONS }
}

/** Pure parsing only: no device registration, requests or entitlement changes. */
internal object PlaybackModels {
    private val mediaHosts = setOf("qznovelvod.com", "fqnovelvod.com", "douyinvod.com")
    private val statusFields = listOf("Code", "code")

    fun checkStatus(vararg values: JSONObject?) {
        if (!statusIsValid(*values)) {
            throw PlaybackSourceException(PlaybackSourceException.Reason.INVALID_RESPONSE)
        }
    }

    fun statusIsValid(vararg values: JSONObject?): Boolean {
        var valid = true
        for (value in values) {
            if (value == null) continue
            for (name in statusFields) {
                if (!value.has(name)) continue
                val code = value.opt(name)?.toString()?.toIntOrNull()
                if (code == null) valid = false
                else if (code != 0) {
                    throw PlaybackSourceException(PlaybackSourceException.Reason.REJECTED, code)
                }
            }
        }
        return valid
    }

    fun objectValue(value: Any?): JSONObject? = when (value) {
        is JSONObject -> value
        is String -> runCatching { JSONObject(value) }.getOrNull()
        else -> null
    }

    fun requireModel(entries: JSONObject, entry: JSONObject?): JSONObject {
        val raw = entry?.opt("video_model")
        val model = objectValue(raw)
        checkStatus(entries, entry, model)
        return model ?: throw PlaybackSourceException(
            PlaybackSourceException.Reason.NO_PLAYABLE_SOURCE,
            modelIssue = if (raw == null || raw == JSONObject.NULL) {
                PlaybackSourceException.ModelIssue.MODEL_MISSING
            } else {
                PlaybackSourceException.ModelIssue.MODEL_INVALID
            },
        )
    }

    private fun url(raw: String): String? = cleanUrl(raw).trim().toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty()
    }?.toString()

    internal fun isOfficialBackup(raw: String): Boolean {
        val url = raw.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() && url.fragment == null &&
            mediaHosts.any { url.host == it || url.host.endsWith(".$it") }
    }

    fun renditions(model: JSONObject): List<Rendition> = parseLadder(model).accepted

    /** 解析 video_list，同时产出完整候选诊断（含被滤掉的档）。 */
    fun parseLadder(
        model: JSONObject,
        requireOfficialMedia: Boolean = false,
        allowByteVc2: Boolean = false,
    ): LadderParseResult {
        val list = model.opt("video_list")
        val entries = when (list) {
            is JSONObject -> list.keys().asSequence().mapNotNull { key ->
                list.optJSONObject(key)?.let { key to it }
            }.toList()
            is JSONArray -> list.objects().map { "" to it }
            else -> emptyList()
        }
        if (entries.isEmpty()) {
            return LadderParseResult(emptyList(), emptyList())
        }
        val accepted = ArrayList<Rendition>(entries.size)
        val diag = ArrayList<LadderEntryDiag>(entries.size)
        entries.forEachIndexed { index, (name, entry) ->
            val parsed = parseEntry(model, name, entry, index, requireOfficialMedia, allowByteVc2)
            diag += parsed.diag
            parsed.rendition?.let { accepted += it }
        }
        return LadderParseResult(accepted, diag)
    }

    private data class ParsedEntry(
        val rendition: Rendition?,
        val diag: LadderEntryDiag,
    )

    private fun parseEntry(
        model: JSONObject,
        name: String,
        entry: JSONObject,
        index: Int,
        requireOfficialMedia: Boolean,
        allowByteVc2: Boolean,
    ): ParsedEntry {
        val codecType = entry.str("codec_type")
        val gearDesKey = entry.str("gear_des_key")
        val meta = entry.optJSONObject("video_meta")
        val videoMetaCodec = meta?.str("codec_type").orEmpty()
        val videoMetaSummary = summarizeMeta(meta)
        val width = sequenceOf(
            entry.optInt("vwidth", 0),
            entry.optInt("width", 0),
            meta?.optInt("vwidth", 0) ?: 0,
            meta?.optInt("width", 0) ?: 0,
        ).firstOrNull { it > 0 }
        val height = sequenceOf(
            entry.optInt("vheight", 0),
            entry.optInt("height", 0),
            meta?.optInt("vheight", 0) ?: 0,
            meta?.optInt("height", 0) ?: 0,
        ).firstOrNull { it > 0 }
        val dimensions = if (width != null && height != null) {
            minOf(width, height).toString()
        } else {
            ""
        }
        val quality = sequenceOf(
            entry.str("quality_desc"),
            meta?.str("definition").orEmpty(),
            entry.str("definition"),
            meta?.str("quality").orEmpty(),
            entry.str("quality"),
            dimensions,
            entry.str("height"),
            entry.str("vheight"),
            name,
        ).map(::qualityNumber).firstOrNull { it > 0 } ?: 0
        val labelHint = listOf(codecType, videoMetaCodec, gearDesKey)
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
            .lowercase()
        val label = when {
            CodecLabels.isAvc(labelHint) -> CodecLabels.normalize(labelHint).ifBlank { "h264" }
                .let { if (it == "avc") "h264" else it }
            CodecLabels.isHevc(labelHint) -> CodecLabels.normalize(labelHint).ifBlank { "bytevc1" }
            CodecLabels.isByteVc2(labelHint) -> CodecLabels.normalize(labelHint)
                .takeIf { it == "bvc2" || it == "bytevc2" }
                ?: "bytevc2"
            else -> labelHint
        }
        val isAvc = CodecLabels.isAvc(label)
        val isHevc = CodecLabels.isHevc(label)
        fun drop(reason: String, hasUrl: Boolean = false) = ParsedEntry(
            rendition = null,
            diag = LadderEntryDiag(
                index = index,
                listKey = name,
                codecType = codecType,
                gearDesKey = gearDesKey,
                videoMetaCodec = videoMetaCodec,
                videoMetaSummary = videoMetaSummary,
                width = width,
                height = height,
                quality = quality,
                normalizedCodec = label,
                isAvc = isAvc,
                isHevc = isHevc,
                hasUrl = hasUrl,
                accepted = false,
                filterReason = reason,
            ),
        )

        return try {
            val codecBlob = listOf(codecType, gearDesKey, videoMetaCodec)
                .joinToString(" ")
                .lowercase()
            val isByteVc2 = CodecLabels.isByteVc2(codecBlob)
            if (isByteVc2 && (!allowByteVc2 || quality !in 1..720)) {
                return drop("unsupported_bytevc2")
            }
            val seed = model.str("key_seed").takeIf { it.isNotEmpty() }?.let(::decode64)
            val encryption = entry.optJSONObject("encrypt_info")
            val key = encryption?.str("spade_a").orEmpty().ifEmpty { entry.str("spade_a") }
                .takeIf { it.isNotEmpty() }?.let(MediaCrypto::deriveKey)
            if (encryption != null && key == null &&
                encryption.opt("encrypt") !in listOf(false, 0, "0", "false")
            ) {
                return drop("encrypt_key_missing")
            }
            fun resolveUrl(value: String): String? =
                runCatching {
                    val raw = cleanUrl(value)
                    if (raw.isEmpty()) {
                        null
                    } else {
                        url(raw) ?: url(
                            if (seed != null) MediaCrypto.decryptUrl(raw, seed)
                            else String(decode64(raw), Charsets.UTF_8),
                        )
                    }
                }.getOrNull()
            val backups = buildList {
                add(entry.str("backup_url_1"))
                add(entry.str("backup_url_2"))
                add(entry.str("backup_url"))
                entry.optJSONArray("backup_url_list")?.let { rows ->
                    for (row in 0 until minOf(rows.length(), 8)) add(rows.opt(row) as? String ?: "")
                }
            }.mapNotNull(::resolveUrl).filter(::isOfficialBackup).distinct()
            val main = listOf("main_url", "play_url").firstNotNullOfOrNull {
                resolveUrl(entry.str(it))?.takeIf { url -> !requireOfficialMedia || isOfficialBackup(url) }
            }
            val resolved = main ?: backups.firstOrNull() ?: return drop("no_playable_url")
            // Mirrors belong to this rendition; keep them out of the quality and codec ladder.
            // Decode the mirror fields using the same model and require HTTPS on new retries.
            val backupUrls = backups.filter { it != resolved }
            val rendition = Rendition(
                quality,
                label,
                width,
                height,
                resolved,
                key,
                backupUrls,
                isCdnBackup = main == null || requireOfficialMedia,
            )
            ParsedEntry(
                rendition = rendition,
                diag = LadderEntryDiag(
                    index = index,
                    listKey = name,
                    codecType = codecType,
                    gearDesKey = gearDesKey,
                    videoMetaCodec = videoMetaCodec,
                    videoMetaSummary = videoMetaSummary,
                    width = width,
                    height = height,
                    quality = quality,
                    normalizedCodec = label,
                    isAvc = rendition.isAvc,
                    isHevc = rendition.isHevc,
                    hasUrl = true,
                    accepted = true,
                    filterReason = "accepted",
                ),
            )
        } catch (err: Exception) {
            drop("parse_exception:${err.javaClass.simpleName}")
        }
    }

    private fun summarizeMeta(meta: JSONObject?): String {
        if (meta == null) return "-"
        val keys = listOf(
            "codec_type",
            "definition",
            "quality",
            "vwidth",
            "vheight",
            "bitrate",
            "fps",
            "format",
        )
        return keys.mapNotNull { key ->
            val value = when {
                meta.isNull(key) -> null
                else -> meta.opt(key)?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
            }
            value?.let { "$key=$it" }
        }.joinToString(",").ifBlank { "-" }
    }
}
