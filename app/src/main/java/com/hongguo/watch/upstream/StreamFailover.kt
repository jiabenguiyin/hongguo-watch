// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream

import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 播放失败时沿清晰度阶梯自动切流：排除已失败档，再走 [StreamLadder.select]。
 * 不改用户清晰度设置；会话内最多 [MAX_ATTEMPTS] 次切流/兼容回退合计。
 */
object StreamFailover {
    /** 单集会话内自动恢复上限（切流 + 解码策略切换合计）。 */
    const val MAX_ATTEMPTS = 4

    /** 首帧后卡缓冲无进度超时（毫秒）。 */
    const val STALL_TIMEOUT_MS = 12_000L

    /** Reserve the shorter wait for an already-known, same-quality backup. */
    internal const val BACKUP_STALL_MS = 8_000L

    internal fun stalled(
        anchor: Long,
        position: Long,
        buffering: Boolean,
        paused: Boolean,
        seeking: Boolean,
    ): Boolean = buffering && !paused && !seeking && anchor >= 0 && position - anchor in 0L until 400L

    /** 会话内 CDN 主机短时降权记录：避免坏节点每集重复卡超时。 */
    val cdnHostCooldown = CdnHostCooldown()

    fun key(rendition: Rendition): String =
        "${rendition.quality}|${CodecLabels.normalize(rendition.codec)}|${rendition.url}"

    fun key(qualityLabel: String, codec: String, url: String): String {
        val q = Regex("(\\d{3,4})").find(qualityLabel)?.value?.toIntOrNull()
            ?: qualityNumber(qualityLabel)
        return "$q|${CodecLabels.normalize(codec)}|$url"
    }

    /** Selects a mirror of the same rendition without changing quality or codec. */
    fun pickBackup(rendition: Rendition, excludeKeys: Set<String>): Rendition? {
        val remaining = rendition.backupUrls.distinct().filter { url ->
            url != rendition.url && key(rendition.copy(url = url)) !in excludeKeys
        }
        val url = remaining.firstOrNull() ?: return null
        return rendition.copy(url = url, backupUrls = remaining.drop(1), isCdnBackup = true)
    }

    /**
     * 若主源主机刚超时/卡死且备用源存在健康主机，优先用健康备用源起播；
     * 若原主源满足官方备用校验则保留在 backupUrls 末尾作兜底。
     */
    fun preferHealthyMirror(
        rendition: Rendition,
        isHostDegraded: (String) -> Boolean,
    ): Rendition {
        val primaryHost = hostOf(rendition.url) ?: return rendition
        if (!isHostDegraded(primaryHost)) return rendition
        val distinctBackups = rendition.backupUrls.distinct().filter { it != rendition.url }
        val healthy = distinctBackups.firstOrNull { candidate ->
            val host = hostOf(candidate)
            host != null && !isHostDegraded(host)
        } ?: return rendition
        val remaining = buildList {
            distinctBackups.filterTo(this) { it != healthy }
            if (PlaybackModels.isOfficialBackup(rendition.url)) {
                add(rendition.url)
            }
        }
        return rendition.copy(
            url = healthy,
            backupUrls = remaining,
            isCdnBackup = true,
        )
    }

    /**
     * 网络/HTTP 分段异常不应降级为解码器回退（否则会误触 avcOnly=true 拒绝 HEVC-only 剧集）。
     */
    fun shouldAttemptDecodeRecovery(reason: String): Boolean =
        reason != "http_or_io_error" && reason != "fetch_or_select_failed"

    /**
     * 主 CDN 偶发单节点 403 时允许切一次同清晰度官方备用 CDN；
     * 若备用源也 403，或为 401/429，则立即停手，不降档也不循环重试。
     */
    fun shouldTryCdnBackupOnRejection(statusCode: Int?, isCdnBackup: Boolean): Boolean =
        statusCode == 403 && !isCdnBackup

    internal fun hostOf(url: String): String? =
        url.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    /**
     * 在排除已失败档后选下一档。preferAvc 时先尽 AVC（含降档），再才 HEVC。
     * @param allowAboveCap 见 [StreamLadder.select]；软解 fragile 路径应传 false。
     * @return null 表示当前策略下已无候选。
     */
    fun pick(
        renditions: List<Rendition>,
        maxQuality: Int,
        excludeKeys: Set<String>,
        preferAvc: Boolean = true,
        avcOnly: Boolean = false,
        allowAboveCap: Boolean = true,
    ): Rendition? {
        if (renditions.isEmpty()) return null
        val pool = renditions.filter { key(it) !in excludeKeys }
        if (pool.isEmpty()) return null
        return StreamLadder(pool).select(
            maxQuality = maxQuality.coerceIn(240, 1080),
            preferAvc = preferAvc,
            avcOnly = avcOnly,
            allowAboveCap = allowAboveCap,
        )
    }

    fun hasCandidate(
        renditions: List<Rendition>,
        maxQuality: Int,
        excludeKeys: Set<String>,
        preferAvc: Boolean = true,
        avcOnly: Boolean = false,
        allowAboveCap: Boolean = true,
    ): Boolean = pick(
        renditions = renditions,
        maxQuality = maxQuality,
        excludeKeys = excludeKeys,
        preferAvc = preferAvc,
        avcOnly = avcOnly,
        allowAboveCap = allowAboveCap,
    ) != null

    /** 分段读取失败与硬解能力无关。只有解码恢复可以改变下一档的解码策略。 */
    fun shouldPreferIjkSoft(next: Rendition, reason: String): Boolean =
        next.isHevc && shouldAttemptDecodeRecovery(reason)

    fun describe(rendition: Rendition): String {
        val q = if (rendition.quality > 0) "${rendition.quality}p" else "auto"
        val codec = rendition.codec.ifBlank { "?" }
        return "$q · $codec"
    }
}

/**
 * 内存级 CDN 主机短时冷却表：记录刚发生超时/卡死的主机，在冷却窗口内优先切到健康备用源。
 * 不落盘，重启清空；不永久封禁任何节点。
 */
class CdnHostCooldown(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val degradedUntil = LinkedHashMap<String, Long>()

    @Synchronized
    fun markDegraded(url: String) {
        val host = StreamFailover.hostOf(url) ?: return
        val now = clockMs()
        pruneLocked(now)
        degradedUntil[host] = now + ttlMs
        while (degradedUntil.size > maxEntries) {
            val oldest = degradedUntil.entries.firstOrNull()?.key ?: break
            degradedUntil.remove(oldest)
        }
    }

    @Synchronized
    fun isDegraded(host: String): Boolean {
        val normalized = host.lowercase(Locale.ROOT)
        val until = degradedUntil[normalized] ?: return false
        val now = clockMs()
        if (now >= until) {
            degradedUntil.remove(normalized)
            return false
        }
        return true
    }

    @Synchronized
    fun clear() {
        degradedUntil.clear()
    }

    private fun pruneLocked(now: Long) {
        val it = degradedUntil.entries.iterator()
        while (it.hasNext()) {
            if (now >= it.next().value) it.remove()
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 10 * 60 * 1_000L
        private const val MAX_ENTRIES = 32
    }
}
