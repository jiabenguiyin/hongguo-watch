// SPDX-License-Identifier: GPL-3.0-only
// Types extracted from N3urda/hongguoTV ContentRepository.kt for watch App-path use.
package com.hongguo.watch.upstream

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

internal fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key, "").trim()

internal fun cleanUrl(s: String) =
    s.replace("\\/", "/")
        .replace("\\u002F", "/", ignoreCase = true)
        .replace("\\u0026", "&", ignoreCase = true)
        .replace("&amp;", "&")
        .trim()

data class StreamInfo(
    val url: String,
    val key: ByteArray?,
    val quality: String,
    val isCdnBackup: Boolean = false,
)

data class Rendition(
    val quality: Int,
    val codec: String,
    val width: Int?,
    val height: Int?,
    val url: String,
    val key: ByteArray?,
    /** Alternate URLs from this exact rendition, in upstream order. */
    val backupUrls: List<String> = emptyList(),
    val isCdnBackup: Boolean = false,
) {
    val isAvc: Boolean get() = CodecLabels.isAvc(codec)
    val isHevc: Boolean get() = CodecLabels.isHevc(codec)

    fun toStreamInfo() = StreamInfo(url, key, if (quality > 0) "${quality}P" else "自动", isCdnBackup)
}

class StreamLadder(
    val renditions: List<Rendition>,
    val diag: List<LadderEntryDiag> = emptyList(),
    /** 多线路换源时合并的其它源声明 definition（含 DROP）。 */
    private val extraOffered: Set<Int> = emptySet(),
) {
    fun parseResult(): LadderParseResult = LadderParseResult(renditions, diag)

    /** 是否有 ≤maxQuality 的可播档（含 quality≤0 的未标清晰度档）。 */
    fun hasPlayableAtOrBelow(maxQuality: Int): Boolean {
        if (maxQuality <= 0) return renditions.isNotEmpty()
        return renditions.any { it.quality <= 0 || it.quality in 1..maxQuality }
    }

    /** 上限内最高可播清晰度；没有则 0。 */
    fun bestSelectableQuality(maxQuality: Int): Int =
        renditions.asSequence()
            .map { it.quality }
            .filter { it in 1..maxQuality }
            .maxOrNull()
            ?: 0

    /**
     * 是否已拿到目标 definition 可播源（官方按 definition 切档）。
     * 用户点 480/720/1080 时要求精确命中该档；仅有更低档算 partial，继续换源。
     */
    fun hasPreferredPlayable(preferMaxQuality: Int): Boolean {
        if (preferMaxQuality <= 0) return renditions.isNotEmpty()
        val band = preferredQualityBand(preferMaxQuality)
        return renditions.any { it.quality in band }
    }

    /** 上游模型声明过的清晰度（KEEP+DROP+多线路合并），用于画质面板「有档才显示」。 */
    fun offeredQualities(): Set<Int> {
        val fromDiag = diag.asSequence().map { it.quality }.filter { it > 0 }
        val fromKeep = renditions.asSequence().map { it.quality }.filter { it > 0 }
        return (fromDiag + fromKeep + extraOffered.asSequence()).toSet()
    }

    /** 合并其它线路声明过的 definition，不改可播 KEEP 列表。 */
    fun withExtraOffered(extra: Collection<Int>): StreamLadder {
        val add = extra.asSequence().filter { it > 0 }.toSet()
        if (add.isEmpty()) return this
        val known = offeredQualities()
        if (add.all { it in known }) return this
        return StreamLadder(renditions, diag, extraOffered + add)
    }

    companion object {
        /** 同池内：清晰度优先，其次 AVC、已启用的 ByteVC2，再到其它编码。 */
        private val byQualityThenAvc =
            compareBy<Rendition> { it.quality }.thenBy {
                when {
                    it.isAvc -> 2
                    CodecLabels.isByteVc2(it.codec) -> 1
                    else -> 0
                }
            }

        fun preferredQualityBand(preferMaxQuality: Int): IntRange = when {
            preferMaxQuality >= 1080 -> 1080..1080
            preferMaxQuality >= 720 -> 720..720
            preferMaxQuality >= 540 -> 540..540
            preferMaxQuality >= 480 -> 480..480
            else -> 1..preferMaxQuality.coerceAtLeast(1)
        }
    }

    /**
     * @param preferAvc 默认 true：上限内只要有 AVC 就选 AVC（手表 SoC 上 HEVC 硬解常有声无画）。
     * @param avcOnly 硬性只选 AVC/H.264；无 AVC 时返回 null，**绝不**回落 bytevc1/HEVC。
     *   上限内无 AVC 时会降清晰度（或在全阶梯中取最接近上限的 AVC 档）。
     * @param allowAboveCap 上限内无可用档时是否允许越级选更高 rung。
     *   自动路径须为 false（用户上限硬顶）；禁止「低档全 DROP 后默默 1080（兼容）」。
     */
    fun select(
        maxQuality: Int,
        preferAvc: Boolean = true,
        avcOnly: Boolean = false,
        allowAboveCap: Boolean = true,
        supported: (Rendition) -> Boolean = { true },
    ): Rendition? {
        val pool = renditions.filter(supported)
        if (pool.isEmpty()) return null
        if (avcOnly) {
            return pickAvc(pool, maxQuality, allowAboveCap)
        }
        if (preferAvc) {
            val avc = pickAvc(pool, maxQuality, allowAboveCap)
            // A tested, exact-target ByteVC2 rung beats a lower AVC rung. Keep AVC when
            // it exists at the same target; this opens watch 480p without preferring BVC2 broadly.
            val exactByteVc2 = pool.asSequence()
                .filter { CodecLabels.isByteVc2(it.codec) }
                .filter { it.quality in preferredQualityBand(maxQuality) }
                .maxWithOrNull(byQualityThenAvc)
            if (exactByteVc2 != null && (avc == null || avc.quality < exactByteVc2.quality)) {
                return exactByteVc2
            }
            avc?.let { return it }
        }
        return pick(pool, maxQuality, allowAboveCap)
    }

    /** 仅 AVC：先上限内最高，再降档；没有 AVC 则 null。 */
    private fun pickAvc(
        pool: List<Rendition>,
        maxQuality: Int,
        allowAboveCap: Boolean,
    ): Rendition? {
        val avc = pool.filter { it.isAvc }
        if (avc.isEmpty()) return null
        return pick(avc, maxQuality, allowAboveCap)
    }

    private fun pick(
        candidates: List<Rendition>,
        maxQuality: Int,
        allowAboveCap: Boolean,
    ): Rendition? {
        if (candidates.isEmpty()) return null
        // 1) 上限内最高档
        candidates.filter { it.quality in 1..maxQuality }.maxWithOrNull(byQualityThenAvc)
            ?.let { return it }
        // 2) 无明确清晰度的兼容档
        candidates.filter { it.quality <= 0 }.maxWithOrNull(byQualityThenAvc)
            ?.let { return it }
        // 3) 上限内没有 → 仅在允许越级时取超过上限中最接近的一档
        if (!allowAboveCap) return null
        candidates.filter { it.quality > maxQuality }.minWithOrNull(compareBy { it.quality })
            ?.let { return it }
        return candidates.maxWithOrNull(byQualityThenAvc)
    }
}

class ContentHttpException(val statusCode: Int) : IOException("内容请求失败（HTTP $statusCode）")

class EmptyPlaybackResponseException(
    val detail: String? = null,
    internal val allCompatibilityModelsEmpty: Boolean = false,
) : IOException(detail?.let { "官方接口限流（$it）" } ?: "官方接口限流")

internal fun qualityNumber(value: String): Int =
    Regex("2160|1440|1080|720|576|540|480|360").find(value)?.value?.toInt()
        ?: mapOf("1920" to 1080, "1280" to 720, "1024" to 576, "854" to 480, "640" to 360)[value]
        ?: value.toIntOrNull()
        ?: 0
