// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

/** 全部档位被拒绝时只记录固定分类的数量，不记录媒体地址、原始响应或密钥。 */
data class RenditionDrops(
    val total: Int,
    val unsupportedByteVc2: Int,
    val noUrl: Int,
    val noKey: Int,
) {
    val onlyByteVc2 get() = total > 0 && unsupportedByteVc2 == total

    fun summary() = "dropped=$total bvc2=$unsupportedByteVc2 noUrl=$noUrl noKey=$noKey " +
        "other=${total - unsupportedByteVc2 - noUrl - noKey}"

    companion object {
        fun from(rows: List<LadderEntryDiag>): RenditionDrops? {
            if (rows.isEmpty() || rows.any { it.accepted }) return null
            return RenditionDrops(
                rows.size,
                rows.count { it.filterReason == "unsupported_bytevc2" },
                rows.count { it.filterReason == "no_playable_url" },
                rows.count { it.filterReason == "encrypt_key_missing" },
            )
        }
    }
}

/**
 * 上游 video_list 候选档位诊断行：仅保留编码提示和数值字段，说明为何入选/被滤掉。
 * 用于证明「真没有 AVC」还是「有但被误解析/误分类」。
 */
data class LadderEntryDiag(
    val index: Int,
    val codecType: String,
    val gearDesKey: String,
    val videoMetaCodec: String,
    val width: Int?,
    val height: Int?,
    val quality: Int,
    val normalizedCodec: String,
    val isAvc: Boolean,
    val isHevc: Boolean,
    val hasUrl: Boolean,
    val accepted: Boolean,
    val filterReason: String,
) {
    private fun hint(value: String): String = value.take(18)
        .takeWhile { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
        .ifBlank { "-" }

    fun toLogLine(): String {
        val res = when {
            width != null && height != null -> "${width}x${height}"
            height != null -> "?x$height"
            width != null -> "${width}x?"
            else -> "-"
        }
        val status = if (accepted) "KEEP" else "DROP"
        return buildString {
            append("ladder[$index] $status")
            append(" q=${if (quality > 0) quality else "?"}")
            append(" res=$res")
            // The uploader caps messages at 240 characters. Keep every decision before optional hints.
            append(" reason=${filterReason.take(40)}")
            append(" norm=${hint(normalizedCodec)} url=$hasUrl")
            append(" avc=$isAvc hevc=$isHevc")
            append(" codec_type=${hint(codecType)}")
            append(" gear_des_key=${hint(gearDesKey)}")
            append(" video_meta.codec=${hint(videoMetaCodec)}")
        }.take(240)
    }
}

data class LadderParseResult(
    val accepted: List<Rendition>,
    val diag: List<LadderEntryDiag>,
) {
    val avcAccepted: Int get() = accepted.count { it.isAvc }
    val hevcAccepted: Int get() = accepted.count { it.isHevc }
    val dropped: Int get() = diag.count { !it.accepted }

    fun summaryLine(
        maxQuality: Int,
        preferAvc: Boolean,
        avcOnly: Boolean,
    ): String {
        val rawAvcHints = diag.count {
            CodecLabels.isAvc(it.codecType) ||
                CodecLabels.isAvc(it.gearDesKey) ||
                CodecLabels.isAvc(it.videoMetaCodec)
        }
        val verdict = when {
            avcAccepted > 0 -> "AVC_PRESENT"
            rawAvcHints > 0 -> "AVC_HINT_BUT_DROPPED_OR_MISCLASSIFIED"
            diag.any { it.isHevc || CodecLabels.isHevc(it.codecType) || CodecLabels.isHevc(it.gearDesKey) } ->
                "AVC_MISSING_HEVC_ONLY"
            diag.isEmpty() -> "EMPTY_VIDEO_LIST"
            else -> "NO_AVC_NO_CLEAR_HEVC"
        }
        val filtered = diag.count { it.accepted } - accepted.size
        val policy = if (filtered > 0) "policyFiltered=$filtered " else ""
        return "ladder summary total=${diag.size} keep=${accepted.size} drop=$dropped " + policy +
            "avcKeep=$avcAccepted hevcKeep=$hevcAccepted rawAvcHints=$rawAvcHints " +
            "cap=${maxQuality}p preferAvc=$preferAvc avcOnly=$avcOnly verdict=$verdict"
    }
}
