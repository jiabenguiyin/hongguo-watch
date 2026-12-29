package com.hongguo.watch.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hongguo.watch.player.DanmakuArea
import com.hongguo.watch.player.DecodePath
import com.hongguo.watch.player.DefaultSpeedMode
import com.hongguo.watch.player.SpeedHabit
import com.hongguo.watch.player.SpeedSession
import com.hongguo.watch.player.VideoSpeedDefaults
import com.hongguo.watch.player.NextEpisodeMode
import com.hongguo.watch.player.NextEpisodePolicy
import com.hongguo.watch.player.PlaybackQualityConsent
import com.hongguo.watch.player.PlayerKernel
import com.hongguo.watch.player.ScreenOffPlaybackPolicy
import com.hongguo.watch.player.VideoResizeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore("settings")

/** 只影响常用入口的显示，播放状态、预约、下载和书架各自独立。 */
internal enum class BookShortcuts(val audio: Boolean, val novels: Boolean) {
    ALL(true, true), AUDIO(true, false), NOVELS(false, true), HIDDEN(false, false);

    fun showSecondaryRow(reservations: Boolean) = audio || novels || reservations

    companion object {
        fun fromStorage(value: String?): BookShortcuts = entries.firstOrNull { it.name == value } ?: ALL
    }
}

class SettingsStore(private val context: Context) {
    internal val playbackQualityConsent = PlaybackQualityConsent()
    private val wifiOnlyKey = booleanPreferencesKey("wifi_only")
    private val nextEpisodeModeKey = stringPreferencesKey("next_episode_preload")
    private val analyticsEnabledKey = booleanPreferencesKey("analytics_enabled")
    private val maxQualityKey = intPreferencesKey("max_quality")
    private val defaultResizeModeKey = stringPreferencesKey("default_video_resize_mode")
    private val playbackSpeedKey = floatPreferencesKey("playback_speed")
    private val defaultSpeedModeKey = stringPreferencesKey("video_speed_mode")
    private val fixedSpeedKey = floatPreferencesKey("video_speed_fixed")
    private val usageKeys = SPEED_OPTIONS.map { longPreferencesKey("video_speed_ms_${(it * 100).toInt()}") }
    internal val speedSession = SpeedSession()
    /** 0=跟随检测 · 1=强制开 · 2=强制关 */
    private val roundAdaptModeKey = intPreferencesKey("round_adapt_mode")
    private val playerKernelKey = stringPreferencesKey("player_kernel")
    private val decodePathKey = stringPreferencesKey("decode_path")
    private val playbackRouteKey = stringPreferencesKey("playback_route")
    /** Playback signing proxy base URL; blank = off (local Medusa V5 ladder). Experimental. */
    private val playbackProxyUrlKey = stringPreferencesKey("playback_proxy_url")
    private val playbackProxyTokenKey = stringPreferencesKey("playback_proxy_token")
    /**
     * Experimental: try device-side MetaSec (`libmetasec_ml.so`) for play signing.
     * Default **off** — Medusa V5 remains the production path.
     */
    private val metasecExperimentalKey = booleanPreferencesKey("metasec_experimental")
    /** 息屏/退后台续听；默认关（省电）。 */
    private val screenOffContinueKey = booleanPreferencesKey("screen_off_continue")
    private val episodeWheelEnabledKey = booleanPreferencesKey("episode_wheel_enabled")
    /**
     * 首页与库共用布局模式（推荐/榜单/分类 + 收藏/历史/离线）：
     * false=三列海报（默认）；true=列表（原列表 UI）。
     * 偏好键沿用 library_layout_classic，避免已有设置丢失。
     */
    private val libraryLayoutListKey = booleanPreferencesKey("library_layout_classic")
    /** 更新检查与 APK 下载模式（默认 AUTO）。 */
    private val updateMirrorModeKey = stringPreferencesKey("update_mirror_mode")
    /** 选中的官方源或镜像前缀。 */
    private val updateMirrorBaseKey = stringPreferencesKey("update_mirror_base")
    private val danmakuEnabledKey = booleanPreferencesKey("danmaku_enabled")
    private val danmakuAreaKey = stringPreferencesKey("danmaku_area")
    private val danmakuOpacityKey = floatPreferencesKey("danmaku_opacity")
    private val danmakuTextScaleKey = floatPreferencesKey("danmaku_text_scale")
    private val danmakuSpeedKey = stringPreferencesKey("danmaku_speed")
    private val danmakuMergeKey = booleanPreferencesKey("danmaku_merge")
    /** 详情页下载分集时是否同步下载离线弹幕（默认开）。 */
    private val downloadWithDanmakuKey = booleanPreferencesKey("download_with_danmaku")
    /** 预约新剧上线手表通知开关（默认开，按需授权）。 */
    private val reservationNotifyEnabledKey = booleanPreferencesKey("reservation_notify_enabled")
    private val reservationCardVisibleKey = booleanPreferencesKey("reservation_card_visible")
    private val bookShortcutsKey = stringPreferencesKey("book_shortcuts")

    /** 整页只取一次 DataStore 快照。单项订阅使用相同的默认值和校验逻辑。 */
    internal inner class ScreenValues(private val prefs: Preferences) {
        val wifiOnly: Boolean get() = prefs[wifiOnlyKey] ?: false
        val nextEpisodePolicy: NextEpisodePolicy
            get() = NextEpisodePolicy(NextEpisodeMode.fromStorage(prefs[nextEpisodeModeKey]), wifiOnly)
        val reservationNotifyEnabled: Boolean get() = prefs[reservationNotifyEnabledKey] ?: true
        val reservationCardVisible: Boolean get() = prefs[reservationCardVisibleKey] ?: true
        val bookShortcuts: BookShortcuts get() = BookShortcuts.fromStorage(prefs[bookShortcutsKey])
        val libraryLayoutList: Boolean get() = prefs[libraryLayoutListKey] ?: false
        val screenOffContinue: Boolean
            get() = prefs[screenOffContinueKey] ?: ScreenOffPlaybackPolicy.DEFAULT_CONTINUE_ENABLED
        val episodeWheelEnabled: Boolean get() = prefs[episodeWheelEnabledKey] ?: false
        val maxQuality: Int get() = normalizeQuality(prefs[maxQualityKey] ?: 480)
        val defaultResizeMode: VideoResizeMode get() = VideoResizeMode.fromStorage(prefs[defaultResizeModeKey])
        val videoSpeed: VideoSpeedDefaults get() = videoSpeedDefaults(prefs)
        val playerKernel: PlayerKernel get() = PlayerKernel.fromStorage(prefs[playerKernelKey])
        val decodePath: DecodePath get() = DecodePath.fromStorage(prefs[decodePathKey])
        val playbackRoute: PlaybackRoutePreference get() = PlaybackRoutePreference.fromStorage(prefs[playbackRouteKey])
        val playbackProxyUrl: String get() = normalizeProxyUrl(prefs[playbackProxyUrlKey].orEmpty())
        val playbackProxyToken: String get() = prefs[playbackProxyTokenKey].orEmpty().trim()
        val metasecExperimental: Boolean get() = prefs[metasecExperimentalKey] ?: false
        val danmakuEnabled: Boolean get() = prefs[danmakuEnabledKey] ?: true
        val danmakuArea: DanmakuArea get() = DanmakuArea.fromPreference(prefs[danmakuAreaKey])
        val danmakuOpacity: Float get() = normalizeDanmakuOpacity(prefs[danmakuOpacityKey] ?: 0.85f)
        val danmakuTextScale: Float get() = normalizeDanmakuTextScale(prefs[danmakuTextScaleKey] ?: 0.85f)
        val danmakuSpeed: String get() = normalizeDanmakuSpeed(prefs[danmakuSpeedKey])
        val danmakuMerge: Boolean get() = prefs[danmakuMergeKey] ?: true
    }

    private val snapshots = context.dataStore.data.map { ScreenValues(it) }
    internal suspend fun screenValues(): ScreenValues = snapshots.first()

    val wifiOnly: Flow<Boolean> = snapshots.map { it.wifiOnly }
    internal val nextEpisodePolicy: Flow<NextEpisodePolicy> = snapshots.map { it.nextEpisodePolicy }
    // 只读兼容早期测试包里明确关闭统计的安装。正式版沿用原有前台心跳。
    internal val analyticsEnabled: Flow<Boolean> = context.dataStore.data.map { it[analyticsEnabledKey] ?: true }
    val downloadWithDanmaku: Flow<Boolean> = context.dataStore.data.map {
        it[downloadWithDanmakuKey] ?: true
    }
    /** 预约新剧上线通知：默认开（可随时关闭）。 */
    val reservationNotifyEnabled: Flow<Boolean> = snapshots.map { it.reservationNotifyEnabled }
    /** 从同一次快照决定整行布局，避免先露出一行空白再收起。 */
    internal val shortcuts = snapshots.map { it.bookShortcuts to it.reservationCardVisible }
    /** 首页+库共用：true = 列表模式；false = 三列模式（默认）。 */
    val libraryLayoutList: Flow<Boolean> = snapshots.map { it.libraryLayoutList }
    /** 熄屏续听：关=熄屏暂停（默认）；开=熄屏继续出声。 */
    val screenOffContinue: Flow<Boolean> = snapshots.map { it.screenOffContinue }
    val episodeWheelEnabled: Flow<Boolean> = snapshots.map { it.episodeWheelEnabled }
    /** 默认 480；可选 720 / 1080（手动高清，低配表可能发热/卡顿）。 */
    val maxQuality: Flow<Int> = snapshots.map { it.maxQuality }
    val defaultResizeMode: Flow<VideoResizeMode> = snapshots.map { it.defaultResizeMode }
    /** 默认 1.0x；可选 0.75 / 1.0 / 1.25 / 1.5 / 2.0 / 3.0。 */
    val playbackSpeed: Flow<Float> = context.dataStore.data.map {
        normalizeSpeed(it[playbackSpeedKey] ?: 1.0f)
    }
    /** 圆屏适配模式；缺省 AUTO（跟 isRoundScreen）。 */
    val roundAdaptMode: Flow<Int> = context.dataStore.data.map {
        normalizeRoundAdaptMode(it[roundAdaptModeKey] ?: ROUND_ADAPT_AUTO)
    }
    /** 播放内核：AUTO / MEDIA3 / IJK。 */
    val playerKernel: Flow<PlayerKernel> = snapshots.map { it.playerKernel }
    /** 解码路径：AUTO / HARDWARE / SOFTWARE。 */
    val decodePath: Flow<DecodePath> = snapshots.map { it.decodePath }
    val playbackRoute: Flow<PlaybackRoutePreference> = snapshots.map { it.playbackRoute }
    /** Empty → proxy disabled. */
    val playbackProxyUrl: Flow<String> = snapshots.map { it.playbackProxyUrl }
    val playbackProxyToken: Flow<String> = snapshots.map { it.playbackProxyToken }
    /** Experimental MetaSec native signer; default false. */
    val metasecExperimental: Flow<Boolean> = snapshots.map { it.metasecExperimental }
    /** 显示弹幕；关则不拉不绘。默认开。 */
    val danmakuEnabled: Flow<Boolean> = snapshots.map { it.danmakuEnabled }
    val danmakuArea: Flow<DanmakuArea> = snapshots.map { it.danmakuArea }
    val danmakuOpacity: Flow<Float> = snapshots.map { it.danmakuOpacity }
    val danmakuTextScale: Flow<Float> = snapshots.map { it.danmakuTextScale }
    val danmakuSpeed: Flow<String> = snapshots.map { it.danmakuSpeed }
    val danmakuMerge: Flow<Boolean> = snapshots.map { it.danmakuMerge }

    suspend fun setWifiOnly(enabled: Boolean) {
        context.dataStore.edit { it[wifiOnlyKey] = enabled }
    }

    internal suspend fun setNextEpisodeMode(mode: NextEpisodeMode) {
        require(mode != NextEpisodeMode.ASK_ON_DATA)
        context.dataStore.edit { it[nextEpisodeModeKey] = mode.name }
    }

    suspend fun setScreenOffContinue(enabled: Boolean) {
        context.dataStore.edit { it[screenOffContinueKey] = enabled }
    }

    suspend fun setEpisodeWheelEnabled(enabled: Boolean) {
        context.dataStore.edit { it[episodeWheelEnabledKey] = enabled }
    }

    suspend fun setLibraryLayoutList(listMode: Boolean) {
        context.dataStore.edit { it[libraryLayoutListKey] = listMode }
    }

    suspend fun setMaxQuality(height: Int) {
        context.dataStore.edit {
            it[maxQualityKey] = normalizeQuality(height)
            playbackQualityConsent.clear()
        }
    }

    suspend fun setDefaultResizeMode(mode: VideoResizeMode) {
        context.dataStore.edit { it[defaultResizeModeKey] = mode.name }
    }

    suspend fun setPlaybackSpeed(speed: Float) {
        val value = normalizeSpeed(speed)
        speedSession.selected(value)
        context.dataStore.edit { it[playbackSpeedKey] = value }
    }

    private fun usage(prefs: Preferences) = LongArray(usageKeys.size) { prefs[usageKeys[it]] ?: 0L }

    private fun videoSpeedDefaults(prefs: Preferences): VideoSpeedDefaults {
        val mode = DefaultSpeedMode.entries.firstOrNull { it.name == prefs[defaultSpeedModeKey] }
            ?: DefaultSpeedMode.LAST
        return VideoSpeedDefaults(
            mode, normalizeSpeed(prefs[playbackSpeedKey] ?: 1f), normalizeSpeed(prefs[fixedSpeedKey] ?: 1f),
            if (mode == DefaultSpeedMode.RECOMMENDED) SpeedHabit.recommend(usage(prefs)) else null,
        )
    }

    internal suspend fun videoSpeedDefaultsNow() = videoSpeedDefaults(context.dataStore.data.first())

    internal val videoSpeedDefaultsFlow: Flow<VideoSpeedDefaults> =
        snapshots.map { it.videoSpeed }.distinctUntilChanged()

    internal suspend fun setVideoSpeedDefaults(mode: DefaultSpeedMode, fixed: Float): VideoSpeedDefaults {
        val prefs = context.dataStore.edit { p ->
            p[defaultSpeedModeKey] = mode.name
            p[fixedSpeedKey] = normalizeSpeed(fixed)
            if (mode != DefaultSpeedMode.RECOMMENDED) usageKeys.forEach { p.remove(it) }
        }
        speedSession.reset()
        return videoSpeedDefaults(prefs)
    }

    internal suspend fun addVideoSpeedUsage(elapsedMs: LongArray) {
        context.dataStore.edit { p ->
            if (p[defaultSpeedModeKey] != DefaultSpeedMode.RECOMMENDED.name) return@edit
            val totals = SpeedHabit.merge(usage(p), elapsedMs)
            usageKeys.forEachIndexed { index, key -> p[key] = totals[index] }
        }
    }

    suspend fun setRoundAdaptMode(mode: Int) {
        context.dataStore.edit { it[roundAdaptModeKey] = normalizeRoundAdaptMode(mode) }
    }

    /** 开关式写入：开=强制开，关=强制关（不再停留 AUTO）。 */
    suspend fun setRoundAdaptEnabled(enabled: Boolean) {
        setRoundAdaptMode(if (enabled) ROUND_ADAPT_ON else ROUND_ADAPT_OFF)
    }

    suspend fun setPlayerKernel(kernel: PlayerKernel) {
        setPlaybackSetting(playerKernelKey, kernel.name)
    }

    suspend fun setDecodePath(path: DecodePath) {
        setPlaybackSetting(decodePathKey, path.name)
    }

    suspend fun setPlaybackRoute(preference: PlaybackRoutePreference) {
        setPlaybackSetting(playbackRouteKey, preference.name)
    }

    /** 在同一次写入中更新地址和令牌，避免切换代理时短暂混用两个配置。 */
    suspend fun setPlaybackProxy(url: String, token: String) {
        val normalized = normalizeProxyUrl(url)
        val value = token.trim()
        context.dataStore.edit { preferences ->
            if (preferences[playbackProxyUrlKey] != normalized || preferences[playbackProxyTokenKey] != value) {
                preferences[playbackProxyUrlKey] = normalized
                preferences[playbackProxyTokenKey] = value
                playbackQualityConsent.clear()
            }
        }
    }

    suspend fun setMetasecExperimental(enabled: Boolean) {
        setPlaybackSetting(metasecExperimentalKey, enabled)
    }

    private suspend fun <T> setPlaybackSetting(key: Preferences.Key<T>, value: T) {
        context.dataStore.edit { preferences ->
            if (preferences[key] != value) {
                preferences[key] = value
                playbackQualityConsent.clear()
            }
        }
    }

    suspend fun setUpdateMirrorPreference(preference: UpdateMirrorPolicy.Preference) {
        context.dataStore.edit {
            it[updateMirrorModeKey] = preference.mode.name
            it[updateMirrorBaseKey] = UpdateMirrorPolicy.normalizeMirrorBase(preference.mirrorBase)
        }
    }

    suspend fun setDanmakuEnabled(enabled: Boolean) {
        context.dataStore.edit { it[danmakuEnabledKey] = enabled }
    }

    suspend fun setDanmakuArea(area: DanmakuArea) {
        context.dataStore.edit { it[danmakuAreaKey] = area.preference }
    }

    suspend fun setDanmakuOpacity(opacity: Float) {
        context.dataStore.edit { it[danmakuOpacityKey] = normalizeDanmakuOpacity(opacity) }
    }

    suspend fun setDanmakuTextScale(scale: Float) {
        context.dataStore.edit { it[danmakuTextScaleKey] = normalizeDanmakuTextScale(scale) }
    }

    suspend fun setDanmakuSpeed(speed: String) {
        context.dataStore.edit { it[danmakuSpeedKey] = normalizeDanmakuSpeed(speed) }
    }

    suspend fun setDanmakuMerge(merge: Boolean) {
        context.dataStore.edit { it[danmakuMergeKey] = merge }
    }

    suspend fun setDownloadWithDanmaku(enabled: Boolean) {
        context.dataStore.edit { it[downloadWithDanmakuKey] = enabled }
    }

    suspend fun setReservationNotifyEnabled(enabled: Boolean) {
        context.dataStore.edit { it[reservationNotifyEnabledKey] = enabled }
    }

    suspend fun setReservationCardVisible(visible: Boolean) {
        context.dataStore.edit { it[reservationCardVisibleKey] = visible }
    }

    internal suspend fun setBookShortcuts(value: BookShortcuts) {
        context.dataStore.edit { it[bookShortcutsKey] = value.name }
    }

    suspend fun wifiOnlyNow(): Boolean = wifiOnly.first()
    suspend fun screenOffContinueNow(): Boolean = screenOffContinue.first()
    suspend fun libraryLayoutListNow(): Boolean = libraryLayoutList.first()
    suspend fun maxQualityNow(): Int = maxQuality.first()
    suspend fun defaultResizeModeNow(): VideoResizeMode = defaultResizeMode.first()
    suspend fun playbackSpeedNow(): Float = playbackSpeed.first()
    suspend fun roundAdaptModeNow(): Int = roundAdaptMode.first()
    suspend fun playerKernelNow(): PlayerKernel = playerKernel.first()
    suspend fun decodePathNow(): DecodePath = decodePath.first()
    suspend fun playbackRouteNow(): PlaybackRoutePreference = playbackRoute.first()
    suspend fun playbackProxyUrlNow(): String = playbackProxyUrl.first()
    suspend fun playbackProxyTokenNow(): String = playbackProxyToken.first()
    suspend fun metasecExperimentalNow(): Boolean = metasecExperimental.first()
    suspend fun updateMirrorPreferenceNow(): UpdateMirrorPolicy.Preference {
        val preferences = context.dataStore.data.first()
        return UpdateMirrorPolicy.Preference(
            mode = UpdateMirrorPolicy.parseMode(preferences[updateMirrorModeKey]),
            mirrorBase = UpdateMirrorPolicy.normalizeMirrorBase(preferences[updateMirrorBaseKey]),
        )
    }

    suspend fun danmakuEnabledNow(): Boolean = danmakuEnabled.first()
    suspend fun danmakuAreaNow(): DanmakuArea = danmakuArea.first()
    suspend fun danmakuOpacityNow(): Float = danmakuOpacity.first()
    suspend fun danmakuTextScaleNow(): Float = danmakuTextScale.first()
    suspend fun danmakuSpeedNow(): String = danmakuSpeed.first()
    suspend fun danmakuMergeNow(): Boolean = danmakuMerge.first()
    suspend fun downloadWithDanmakuNow(): Boolean = downloadWithDanmaku.first()
    suspend fun reservationNotifyEnabledNow(): Boolean = reservationNotifyEnabled.first()

    /** 供 WatchUi 缓存：AUTO→null，ON→true，OFF→false。 */
    suspend fun roundAdaptOverrideNow(): Boolean? = when (roundAdaptModeNow()) {
        ROUND_ADAPT_ON -> true
        ROUND_ADAPT_OFF -> false
        else -> null
    }

    companion object {
        const val ROUND_ADAPT_AUTO = 0
        const val ROUND_ADAPT_ON = 1
        const val ROUND_ADAPT_OFF = 2

        val QUALITY_OPTIONS = listOf(360, 480, 540, 720, 1080)
        val SPEED_OPTIONS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)
        val DANMAKU_OPACITY_OPTIONS = listOf(0.60f, 0.85f, 1.0f)
        val DANMAKU_TEXT_SCALE_OPTIONS = listOf(0.70f, 0.85f, 1.0f)
        val DANMAKU_SPEED_OPTIONS = listOf("slow", "normal", "fast")

        fun normalizeRoundAdaptMode(mode: Int): Int = when (mode) {
            ROUND_ADAPT_ON, ROUND_ADAPT_OFF -> mode
            else -> ROUND_ADAPT_AUTO
        }

        fun normalizeQuality(height: Int): Int = when {
            height >= 1080 -> 1080
            height >= 720 -> 720
            height >= 540 -> 540
            height >= 480 -> 480
            height > 0 -> 360
            else -> 480
        }

        /**
         * 将解码器实测短边归并到标准画质档位：上游 540p 档的实际编码尺寸常为 576x1026，
         * 避免被误判成超过 540p 上限或显示异常。
         */
        fun canonicalDecodedQuality(shortSide: Int): Int = when (shortSide) {
            in 340..400 -> 360
            in 460..512 -> 480
            in 520..600 -> 540
            in 700..750 -> 720
            in 1050..1120 -> 1080
            else -> shortSide
        }

        fun normalizeSpeed(speed: Float): Float {
            if (!speed.isFinite()) return 1.0f
            return SPEED_OPTIONS.minByOrNull { kotlin.math.abs(it - speed) } ?: 1.0f
        }

        fun formatSpeed(speed: Float): String {
            val normalized = normalizeSpeed(speed)
            return if (normalized == normalized.toInt().toFloat()) {
                "${normalized.toInt()}.0x"
            } else {
                "${normalized}x"
            }
        }

        fun normalizeDanmakuOpacity(value: Float): Float =
            DANMAKU_OPACITY_OPTIONS.minByOrNull { kotlin.math.abs(it - value) } ?: 0.85f

        fun normalizeDanmakuTextScale(value: Float): Float =
            DANMAKU_TEXT_SCALE_OPTIONS.minByOrNull { kotlin.math.abs(it - value) } ?: 0.85f

        fun normalizeDanmakuSpeed(value: String?): String =
            when (value) {
                "slow", "fast" -> value
                else -> "normal"
            }

        /** 弹幕横穿基准时长（ms）；速度档越大越快（时长越短）。 */
        fun danmakuTravelMs(speedKey: String): Int = when (normalizeDanmakuSpeed(speedKey)) {
            "slow" -> 10_000
            "fast" -> 5_500
            else -> 7_500
        }

        fun formatDanmakuOpacity(value: Float): String =
            "${(normalizeDanmakuOpacity(value) * 100).toInt()}%"

        fun formatDanmakuTextScale(value: Float): String = when (normalizeDanmakuTextScale(value)) {
            0.70f -> "小"
            1.0f -> "大"
            else -> "标准"
        }

        fun formatDanmakuSpeed(value: String?): String = when (normalizeDanmakuSpeed(value)) {
            "slow" -> "慢"
            "fast" -> "快"
            else -> "标准"
        }

        /** Allow http(s) origins only; strip trailing slash. Blank disables proxy. */
        fun normalizeProxyUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val noSlash = trimmed.trimEnd('/')
            val ok = noSlash.startsWith("http://") || noSlash.startsWith("https://")
            return if (ok) noSlash else ""
        }
    }
}
