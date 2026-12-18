// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.cast

import com.hongguo.watch.cast.DlnaProtocol.childText
import com.hongguo.watch.cast.DlnaProtocol.children
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.w3c.dom.Element

internal data class TvVolume(
    val level: Int,
    val maximum: Int? = null,
    val minimum: Int = 0,
    val step: Int = 1,
    private val validRange: Boolean = true,
) {
    private val upper get() = maximum ?: DEFAULT_MAXIMUM
    val adjustable get() = validRange && minimum <= upper && level in minimum..upper
    val canLower get() = next(-1) < level
    val canRaise get() = next(1) > level

    fun next(direction: Int): Int {
        require(direction == -1 || direction == 1)
        if (!adjustable) return level
        // 与 B 站 Nirvana DLNA 路径一致：每次取声明范围的 10%，向零截断。
        // 不使用 SCPD 的 step，也不再假设 level 落在 step 的整数格上。
        // 极小范围至少走 1，避免 step 为 0 时永远不动。
        val delta = maxOf(1, ((upper - minimum) * 0.1f).toInt())
        return (level + direction * delta).coerceIn(minimum, upper)
    }

    companion object {
        const val LIMIT = 65535
        const val DEFAULT_MAXIMUM = 100
    }
}

internal data class TvVolumeChange(val volume: TvVolume, val outcome: VolumeChangeOutcome)
internal enum class VolumeChangeOutcome { AT_LIMIT, CHANGED, NOT_CONFIRMED }

internal data class TvVolumeTrace(
    val phase: String,
    val outcome: VolumeChangeOutcome?,
    val before: TvVolume?,
    val requested: Int?,
    val after: TvVolume?,
    val readAttempts: Int,
    val failure: Exception?,
)

internal sealed interface CastVolumeState {
    data object Checking : CastVolumeState
    data object Unsupported : CastVolumeState
    data object Retry : CastVolumeState
    data class Available(val volume: TvVolume, val sending: Boolean = false) : CastVolumeState
}

internal class TvVolumeUnsupported : IOException("TV volume control is unsupported")

internal data class VolumeProfile(
    val controls: Boolean? = null,
    val maximum: Int? = null,
    val minimum: Int = 0,
    val step: Int = 1,
    private val valid: Boolean = true,
) {
    fun at(level: Int) = TvVolume(level, maximum ?: TvVolume.DEFAULT_MAXIMUM, minimum, step, valid)
    companion object {
        fun from(xml: Element): VolumeProfile {
            val actions = xml.children("actionList").firstOrNull()?.children("action")?.map {
                it.childText("name")
            }?.toSet()
            val volume = xml.children("serviceStateTable").flatMap { it.children("stateVariable") }
                .firstOrNull { it.childText("name") == "Volume" }
            val range = volume?.children("allowedValueRange")?.firstOrNull()
            var valid = true
            fun limit(name: String, min: Int): Int? {
                // 明确声明但无效不假装是省略；保留电视报回的读数，不擅自写音量。
                val raw = range?.children(name)?.firstOrNull()?.textContent ?: return null
                return raw.trim().toIntOrNull()?.takeIf { it in min..TvVolume.LIMIT }
                    .also { if (it == null) valid = false }
            }
            val minimum = limit("minimum", 0) ?: 0
            val maximum = limit("maximum", 0)
            val step = limit("step", 1) ?: 1
            return VolumeProfile(actions?.let { "GetVolume" in it && "SetVolume" in it },
                maximum, minimum, step, valid && (maximum == null || maximum >= minimum))
        }
    }
}

/** 在 TV 的 RenderingControl 上读取和调整 Master；与发射端的 AudioManager 无关。 */
internal class DlnaVolume(private val tv: Renderer, private val transport: DlnaTransport) {
    private var profile: VolumeProfile? = null
    private var cached: TvVolume? = null

    private suspend fun command(action: String, args: Map<String, String> = emptyMap()): Element {
        val service = tv.rendering ?: throw TvVolumeUnsupported()
        return try {
            transport.call(tv, service, action, mapOf("Channel" to "Master") + args, timeoutMs = 1_800)
        } catch (fault: DlnaFault) {
            if (fault.code in listOf(401, 404, 405, 602, 702, 703)) throw TvVolumeUnsupported()
            throw fault
        }
    }

    suspend fun read(): TvVolume = observe().also(::acceptObserved)

    fun acceptObserved(observed: TvVolume) {
        cached = observed
    }

    suspend fun observe(): TvVolume {
        val service = tv.rendering ?: throw TvVolumeUnsupported()
        val profile = profile ?: (try {
            transport.getServiceXml(tv, service)?.let(VolumeProfile::from)
        } catch (_: Exception) {
            // 部分电视虽不提供动作描述，但仍实现了音量命令。音量是可选项，不影响播放。
            currentCoroutineContext().ensureActive()
            null
        } ?: VolumeProfile()).also { this.profile = it }
        if (profile.controls == false) throw TvVolumeUnsupported()
        val value = command("GetVolume").childText("CurrentVolume").toIntOrNull()
            ?.takeIf { it in 0..TvVolume.LIMIT } ?: throw IOException("Invalid TV volume")
        return profile.at(value)
    }

    suspend fun adjust(direction: Int, trace: (TvVolumeTrace) -> Unit = {}): TvVolumeChange {
        var phase = "read_before"
        var before: TvVolume? = null
        var desired: Int? = null
        var observed: TvVolume? = null
        var attempts = 0
        var fault: Exception? = null
        var result: VolumeChangeOutcome? = null
        try {
            // 与 B 站一致：写入成功后以本地目标值作为下一档的起点，不要求 GetVolume 读回。
            // 有些机顶盒的 RenderingControl 只接受 SetVolume、回读长期停在旧值；
            // 每次从头读旧值会让 ±10% 大步长永远只发同一个目标。
            val initial = cached ?: read().also { cached = it }
            before = initial
            val target = initial.next(direction)
            if (target == initial.level) {
                result = VolumeChangeOutcome.AT_LIMIT
                return TvVolumeChange(initial, VolumeChangeOutcome.AT_LIMIT)
            }
            phase = "set"
            desired = target
            command("SetVolume", mapOf("DesiredVolume" to target.toString()))
            val after = initial.copy(level = target)
            cached = after
            observed = after
            result = VolumeChangeOutcome.CHANGED
            // B 站同在 SetVolume 后提交 SetMute：0 静音，其余解除静音。
            // 静音是尽力而为；设备不接受时不能把已经成功的音量写入判失败。
            try {
                command("SetMute", mapOf("DesiredMute" to if (target == 0) "1" else "0"))
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
            }
            return TvVolumeChange(after, VolumeChangeOutcome.CHANGED)
        } catch (error: Exception) {
            fault = error
            throw error
        } finally {
            runCatching { trace(TvVolumeTrace(phase, result, before, desired, observed, attempts, fault)) }
        }
    }
}
