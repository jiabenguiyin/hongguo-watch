package com.hongguo.watch.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.graphics.Rect
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewGroup
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.core.text.bold
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.BuildConfig
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.cast.CastPlayback
import com.hongguo.watch.cast.CastPlaybackService
import com.hongguo.watch.cast.CastProgress
import com.hongguo.watch.cast.CastQueue
import com.hongguo.watch.cast.DlnaNetwork
import com.hongguo.watch.data.ContentRepository
import com.hongguo.watch.data.NoPlayableRenditionException
import com.hongguo.watch.data.SettingsStore
import com.hongguo.watch.data.StreamSelection
import com.hongguo.watch.data.SharedHttpClients
import com.hongguo.watch.data.cache.CacheQualityLabel
import com.hongguo.watch.data.cache.DownloadStatus
import com.hongguo.watch.data.model.Episode
import com.hongguo.watch.data.model.RelatedWork
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.data.model.StreamInfo
import com.hongguo.watch.databinding.ActivityPlayerBinding
import com.hongguo.watch.player.DanmakuArea
import com.hongguo.watch.player.deviceByteVc2Policy
import com.hongguo.watch.player.ByteVc2RenderersFactory
import com.hongguo.watch.player.Bvc2ExtractorsFactory
import com.hongguo.watch.player.DanmakuClock
import com.hongguo.watch.player.DanmakuLayout
import com.hongguo.watch.player.DanmakuSession
import com.hongguo.watch.player.DecodePath
import com.hongguo.watch.player.IjkPlayerEngine
import com.hongguo.watch.player.NextEpisodeMode
import com.hongguo.watch.player.NextEpisodePolicy
import com.hongguo.watch.player.NextEpisodePolicy.Connection
import com.hongguo.watch.player.NextEpisodePolicy.Decision
import com.hongguo.watch.player.NextEpisodePreloader
import com.hongguo.watch.player.PlaybackPowerController
import com.hongguo.watch.player.PlaybackQualityConsent
import com.hongguo.watch.player.PlayerChromeInsets
import com.hongguo.watch.player.PlayerControlsVisibilityPolicy
import com.hongguo.watch.player.PlayerControlsVisibilityPolicy.LoadOrigin
import com.hongguo.watch.player.PlayerDiagLog
import com.hongguo.watch.player.PlaybackContinuity
import com.hongguo.watch.player.PlaybackBuffer
import com.hongguo.watch.player.PlaybackHealth
import com.hongguo.watch.player.PlayerGestureArbiter
import com.hongguo.watch.player.PlayerGestureZones
import com.hongguo.watch.player.PlayerKernel
import com.hongguo.watch.player.PlayerPowerPolicy
import com.hongguo.watch.player.PlayerSeekTracker
import com.hongguo.watch.player.PlayerSleepTimer
import com.hongguo.watch.player.PlayerSpeedBoostPolicy
import com.hongguo.watch.player.DefaultSpeedMode
import com.hongguo.watch.player.SpeedUsage
import com.hongguo.watch.player.PlayerStatusHud
import com.hongguo.watch.player.PlayerRoundControlsFit
import com.hongguo.watch.player.PlayerTopChromeFit
import com.hongguo.watch.player.PlayerVolumeSession
import com.hongguo.watch.player.ScreenOffPlaybackPolicy
import com.hongguo.watch.player.VideoAspectHelper
import com.hongguo.watch.player.VideoDataSource
import com.hongguo.watch.player.VideoResizeMode
import com.hongguo.watch.player.HevcFrameHistory
import com.hongguo.watch.player.WatchDecodePolicy
import com.hongguo.watch.upstream.DanmakuItem
import com.hongguo.watch.upstream.CodecLabels
import com.hongguo.watch.upstream.EmptyPlaybackResponseException
import com.hongguo.watch.upstream.MediaRangeFormatException
import com.hongguo.watch.upstream.MediaRangeHttpException
import com.hongguo.watch.upstream.mediaHttpHint
import com.hongguo.watch.upstream.PlaybackSourceException
import com.hongguo.watch.upstream.RemoteVideo
import com.hongguo.watch.upstream.prepareForPlayback
import com.hongguo.watch.upstream.Rendition
import com.hongguo.watch.upstream.StreamFailover
import com.hongguo.watch.upstream.StreamInfo as UpstreamStreamInfo
import com.hongguo.watch.upstream.UpstreamRoutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import tv.danmaku.ijk.media.player.IMediaPlayer
import java.io.EOFException
import java.io.File
import java.io.InterruptedIOException
import java.io.IOException
import java.net.SocketException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 手表全屏播放：锁定、左亮度/右音量、横滑进度、图标控件；
 * 末集结束按 hongguoTV 模式无缝跨季连播（预取元数据，不预取流）。
 */
class PlayerActivity : WatchDisplayActivity() {
    private lateinit var binding: ActivityPlayerBinding
    private val discussion by lazy { DiscussionPanel(binding.discussion, binding.discussionImage) }
    private var player: ExoPlayer? = null
    private var ijkEngine: IjkPlayerEngine? = null
    private var activeKernel: PlayerKernel = PlayerKernel.MEDIA3
    private var kernelPreference: PlayerKernel = PlayerKernel.AUTO
    private var decodePathPreference: DecodePath = DecodePath.AUTO
    private var softDecodePreferred: Boolean = true
    private var progressJob: Job? = null
    private val progressWake = Channel<Unit>(Channel.CONFLATED)
    private var danmakuChoreographerActive = false
    private var danmakuWakeScheduled = false
    private var resumeDanmakuAtPlayback = false
    private var lastDanmakuFrameNanos = 0L
    private var lastDanmakuSyncMs = 0L
    private val danmakuMinIntervalNs: Long by lazy {
        WatchDecodePolicy.danmakuFrameIntervalNs(this)
    }
    private val playbackHealth = PlaybackHealth()
    private var ijkPresented = 0
    private var lowerOverlayRate = false
    private val danmakuWakeRunnable = Runnable {
        danmakuWakeScheduled = false
        if (playerForeground && danmakuActive() && isClockAdvancing()) {
            startDanmakuDrawLoop()
        }
    }
    private val danmakuFrameCallback = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!danmakuChoreographerActive || isFinishing || isDestroyed) return
            val elapsedNs = if (lastDanmakuFrameNanos == 0L) Long.MAX_VALUE else frameTimeNanos - lastDanmakuFrameNanos
            val interval = if (lowerOverlayRate) PlaybackHealth.BUSY_DANMAKU_NS else danmakuMinIntervalNs
            if (elapsedNs >= interval) {
                lastDanmakuFrameNanos = frameTimeNanos
                tickDanmakuFrame()
                if (danmakuChoreographerActive) {
                    postNextDanmakuFrame(remainingNs = interval)
                }
            } else if (danmakuChoreographerActive) {
                postNextDanmakuFrame(remainingNs = interval - elapsedNs)
            }
        }
    }
    private var playJob: Job? = null
    private val nextEpisode by lazy { NextEpisodePreloader(lifecycleScope, mediaHttp, report = PlayerDiagLog::i) }
    private var preloadPolicy = NextEpisodePolicy(NextEpisodeMode.OFF, true)
    private var preloadNetwork = Connection.OFFLINE
    private var nextNetworkCheckMs = 0L
    private var preloadPrompt: WatchPanel? = null
    /** 退后台取消的取流，在可见后只补一次。已就绪的播放器继续复用。 */
    private var reloadOnStart = false
    private var hideControlsJob: Job? = null
    /** 锁定态：小解锁钮自动隐藏。 */
    private var hideUnlockJob: Job? = null
    private var hintJob: Job? = null
    private var seasonJob: Job? = null
    /** 播放中短暂缓冲：延迟显示指示器，避免闪烁。 */
    private var loadingShowJob: Job? = null
    /** 久卡后切换「即将切线」文案（非 Toast）。 */
    private var loadingProlongedJob: Job? = null
    private var loadingWanted = false
    /** 仅跨季等强制相位；其余由首帧 / 久卡推导。 */
    private var loadingPhaseOverride: PlayerLoadingPolicy.Phase? = null
    private var loadingProlonged = false
    private var remoteVideo: RemoteVideo? = null
    private var userSeeking = false
    private val seekTracker = PlayerSeekTracker()
    private var controlsVisible = true
    private var locked = false
    private val watchGestures by lazy {
        WatchUi.useRoundLayout(this) || WatchUi.isRectangularWatch(this) ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_WATCH)
    }
    /** 最近一次 PlayerChromeInsets 算出的安全边（只喂命中目标，不垫整栏）。 */
    private var chromeSafePad: PlayerChromeInsets.Padding? = null
    private var timeOverPicture = false
    /** 锁定且解锁钮可见（可被点按；隐藏后点空白再唤出）。 */
    private var unlockChipVisible = false
    /** 递增以作废过期的取流结果（快速切集 / 退后台）。 */
    private var playGeneration = 0
    private var playerForeground = false
    private var episodeWheelEnabled = false
    private var episodeWheelBound = false
    /** 设置「息屏续听」；默认关。 */
    private var screenOffContinue = ScreenOffPlaybackPolicy.DEFAULT_CONTINUE_ENABLED
    private lateinit var powerController: PlaybackPowerController
    /** 播放器时间 + 电量；锁定时仍显示。 */
    private lateinit var statusHud: PlayerStatusHud
    private lateinit var reminderOverlay: PlayerReminderOverlay

    private val appContainer get() = (application as HongguoWatchApp).container
    private val playbackToken = Any()
    private val repo get() = appContainer.repository
    private val settings get() = appContainer.settings
    private val videoCache get() = appContainer.videoCache
    private val danmakuCache get() = appContainer.danmakuCache
    private val timeLock get() = appContainer.timeLock
    private val redfruitAccount get() = appContainer.redfruitAccount
    /** 当前是否走本地缓存文件（与网络流二选一）。 */
    private var playingFromCache = false

    private var seriesId = ""
    private var seriesTitle = ""
    private var seriesTotal = 0
    private val favoriteButton by lazy {
        PlayerFavoriteButton(this, binding.moreFavoriteButton, appContainer) { targetId ->
            !locked && casting == null && targetId == seriesId && binding.moreSheet.isShown
        }
    }
    private var resumeAfterXiaoguo = false
    private var cover = ""
    private var source = SeriesSource.APP
    private var offlineOnly = false
    private var compactPlayerControls = false
    private var rectangularPlayerControls = false
    private val roundMenus by lazy { RoundPlayerMenus(binding) }
    private var episodeIds: List<String> = emptyList()
    private var episodeNumbers: List<Int> = emptyList()
    private var episodeIndex = 0
    private var startPositionMs = 0L
    private var currentQuality = 480
    private var currentSpeed = 1.0f
    private var speedUsage: SpeedUsage? = null
    private val speedOptions by lazy { VideoSpeedGrid(binding.speedGrid) }
    private var activeBoostSpeed = LONG_PRESS_BOOST_SPEED
    private var sleepTimer = PlayerSleepTimer()
    private var danmakuEnabled = true
    private var danmakuArea: DanmakuArea = DanmakuArea.TOP
    private var danmakuOpacity = 0.85f
    private var danmakuTextScale = 0.85f
    private var danmakuSpeedKey = "normal"
    private var danmakuMerge = true
    private val danmakuClock = DanmakuClock()
    private var danmakuSession: DanmakuSession? = null
    private var danmakuScheduledRevision = 0
    /** 已排入当前轨道表的源弹幕 key，用于新时间窗到达时增量追加、绝不打扰在屏弹幕。 */
    private val danmakuScheduledSourceKeys = HashSet<String>()
    private var danmakuLayoutSignature = ""
    /** 离线弹幕优先状态：有本地缓存弹幕时零网络延迟播放，离线模式同样可用。 */
    private var offlineDanmakuEpisodeKey = ""
    private var offlineDanmakuLoaded = false
    private var offlineDanmakuItems: List<DanmakuItem> = emptyList()
    private var offlineDanmakuLoadJob: Job? = null
    /** 画面比例：适应 / 铺满 / 拉伸。 */
    // 在打开播放器时读取一次默认值。临时选择跟随本次播放，包括切集和内核重建。
    private var defaultResizeMode = VideoResizeMode.FIT
    private var sessionResizeMode: VideoResizeMode? = null
    private val resizeMode get() = sessionResizeMode ?: defaultResizeMode
    private var casting: CastPanel? = null
    private var videoTransform = VideoAspectHelper.Transform()
    private lateinit var media3Content: View

    /** Media3 视频解码模式：默认 → 软解优先 → 仅软解。 */
    private var videoCodecMode = WatchDecodePolicy.VideoCodecMode.Default
    /** 黑屏回退：仅取 AVC 档（Media3 路径）；IJK 路径默认不永久禁 HEVC。 */
    private var forceAvcOnly = false
    private var videoFrameRendered = false
    // Limit compatibility recovery to this player session. Leave the user's settings untouched.
    private var fallbackToIjk = false
    private val automaticWatch: Boolean
        get() = watchGestures && kernelPreference == PlayerKernel.AUTO && decodePathPreference == DecodePath.AUTO
    private val continuity = PlaybackContinuity()
    private val hevcFrames = HevcFrameHistory()
    private fun decodePath() = HevcFrameHistory.Path(activeKernel, softDecodePreferred, videoCodecMode)
    private var firstFrameWatchJob: Job? = null
    /** 0=未回退；1=切 IJK 软解；2=Media3 仅软解/AVC。 */
    private var blackScreenRecoveryStage = 0
    /** 当前集阶梯缓存（失败切流复用，避免每次重拉）。 */
    private var ladderRenditions: List<Rendition> = emptyList()
    /** 上游声明过的清晰度（含不可播 DROP 档），画质面板「有档才显示」。 */
    private var ladderOfferedQualities: List<Int> = emptyList()
    private var ladderEpisodeId: String? = null
    private val failedStreamKeys = linkedSetOf<String>()
    /** 切流 + 解码策略切换合计次数。 */
    private var playbackFailoverAttempts = 0
    private var cdnBackupAttempts = 0
    private var activeStreamKey: String? = null
    private var activeStreamInfo: StreamInfo? = null
    private var stallWatchJob: Job? = null
    private var audioOutputFailed = false
    private var stallPaused = false
    private var stallAnchorPositionMs = 0L
    /**
     * 会话内软解久卡降档上限（不写 DataStore）。
     * 起播仍用设备默认 ≤480p；久播卡顿后才可压到 360。
     */
    private var sessionSoftQualityCap: Int? = null
    /**
     * 本集知情越级上限（低清不可用时用户确认硬扛；不写 DataStore）。
     * 切集清除，下一集回用户设置上限。
     */
    private var episodeInformedMaxQuality: Int? = null
    private var decodedVideoQuality = 0
    private var softLagStepDownDone = false
    private var softPlayStartedAtElapsedMs = 0L

    private lateinit var episodeAdapter: EpisodeAdapter
    private lateinit var commentAdapter: EpisodeCommentAdapter
    private var commentsJob: Job? = null
    private var commentsEpisodeId: String? = null
    private var commentsNextCursor: String = ""
    private var commentsHasMore: Boolean = false
    private var commentsLoading: Boolean = false
    private var commentsLoadedOnce: Boolean = false
    private var commentsTotalCount: Long = 0L
    private lateinit var volumeSession: PlayerVolumeSession
    /** 单击显隐 / 双击播停（内置长按已关；长按加速自管）。 */
    private lateinit var tapDetector: GestureDetector
    private val gestureHandler = Handler(Looper.getMainLooper())
    private var touchSlop = 0
    private var downX = 0f
    private var downY = 0f
    private var touchDownTime: Long? = null
    private var lastEpisodeWheelStepAtMs = 0L
    private var episodeWheelScrollBridge: EpisodeScrollBridge? = null
    private var tapCancelled = false
    private var downContentX = 0f
    private var scrubStartPos = 0L
    private var scrubTarget: Long? = null
    private var brightnessStart = 0f
    private var playerVolumeGain = 1f
    private var previousTouchX = 0f
    private var previousTouchY = 0f
    private var pinchSpan = 0f
    /** 待决长按加速（手指基本不动）。 */
    private var longPressArmed = false
    private var nextSeasonWork: RelatedWork? = null
    private var seasonGeneration = 0
    private var seasonPrepared = false
    /** 手表默认竖屏；可切横屏（传感器横屏，允许倒装）。 */
    private var landscapePreferred = false

    private enum class GestureMode { NONE, BOOST, PINCH, PAN, SEEK, BRIGHTNESS, VOLUME }

    private var gestureMode = GestureMode.NONE

    private val longPressRunnable = Runnable {
        if (!longPressArmed || locked || gestureMode != GestureMode.NONE) {
            longPressArmed = false
            return@Runnable
        }
        longPressArmed = false
        startSpeedBoost()
    }

    @OptIn(UnstableApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        (application as HongguoWatchApp).container.audiobookPlayer.pause()
        playerForeground = true
        landscapePreferred = savedInstanceState?.getBoolean(STATE_LANDSCAPE, false) == true
        sessionResizeMode = savedInstanceState?.getString(STATE_RESIZE_MODE)?.let { VideoResizeMode.fromStorage(it) }
        applyRequestedOrientation(announce = false)
        WatchUi.applyImmersive(this)
        installPlayerChromeInsets()

        powerController = PlaybackPowerController(
            activity = this,
            onAudioFocusLost = {
                // 其他应用抢焦点：暂停并落盘，避免无声耗电
                if (isActivelyPlaying()) {
                    pauseActive()
                    updatePlayPause()
                    saveProgress(force = true)
                }
            },
        )
        reminderOverlay = PlayerReminderOverlay(this, binding.viewingReminder, timeLock)
        statusHud = PlayerStatusHud(
            activity = this,
            strip = binding.playerStatusStrip,
            timeView = binding.statusClock,
            batteryIcon = binding.statusBatteryIcon,
            batteryText = binding.statusBatteryText,
            sourceIcon = binding.statusSourceIcon,
            onNetworkChange = {
                nextNetworkCheckMs = 0L
                if (nextEpisode.hasAttempt && currentPreloadNetwork() != preloadNetwork) nextEpisode.clear()
            },
        )
        val audio by lazy { checkNotNull(applicationContext.getSystemService(AudioManager::class.java)) }
        val music = AudioManager.STREAM_MUSIC
        volumeSession = PlayerVolumeSession(
            scope = lifecycleScope,
            read = { PlayerVolumeSession.Level(audio.getStreamVolume(music), audio.getStreamMaxVolume(music)) },
            write = { audio.setStreamVolume(music, it, 0) },
            setGain = { gain ->
                if (gain != playerVolumeGain) {
                    playerVolumeGain = gain
                    applyPlayerVolumeGain(gain)
                }
            },
            showPercent = { percent ->
                binding.volumeBar.progress = percent
                binding.volumePercent.text = getString(R.string.gesture_value_percent, percent)
                binding.volumeMeter.visibility = View.VISIBLE
            },
            unavailable = { showGestureHint(getString(R.string.audiobook_volume_fixed)) },
        )
        seriesId = intent.getStringExtra(EXTRA_SERIES_ID).orEmpty()
        seriesTitle = intent.getStringExtra(EXTRA_SERIES_TITLE).orEmpty()
        seriesTotal = intent.getIntExtra(EXTRA_SERIES_TOTAL, 0)
        cover = intent.getStringExtra(EXTRA_COVER).orEmpty()
        source = runCatching {
            SeriesSource.valueOf(intent.getStringExtra(EXTRA_SOURCE) ?: SeriesSource.APP.name)
        }.getOrDefault(SeriesSource.APP)
        offlineOnly = intent.getBooleanExtra(EXTRA_OFFLINE_ONLY, false)
        lifecycleScope.launch {
            settings.nextEpisodePolicy.distinctUntilChanged().collect {
                if (preloadPolicy != it) nextEpisode.clear()
                preloadPolicy = it
                nextNetworkCheckMs = 0L
            }
        }
        episodeIds = intent.getStringArrayListExtra(EXTRA_EPISODE_IDS)?.toList().orEmpty()
        episodeNumbers = intent.getIntegerArrayListExtra(EXTRA_EPISODE_NUMBERS)?.toList().orEmpty()

        val initialEpisodeId = intent.getStringExtra(EXTRA_EPISODE_ID)
        val initialNumber = intent.getIntExtra(EXTRA_EPISODE_NUMBER, 0)
        val initialPositionMs = intent.getLongExtra(EXTRA_START_POSITION_MS, 0L)
        val castToken = savedInstanceState?.getString(CastPlaybackService.EXTRA_SESSION)
            ?: intent.getStringExtra(CastPlaybackService.EXTRA_SESSION)
        val existingCast = CastPlaybackService.current

        touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        binding.playerTitle.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) refreshPlayerTitle()
        }
        media3Content = binding.playerView.findViewById(androidx.media3.ui.R.id.exo_content_frame)
        binding.playerRoot.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                applyVideoTransform()
                ViewCompat.requestApplyInsets(binding.controlsOverlay)
            }
        }
        binding.bottomButtons.addOnLayoutChangeListener { _, _, t, _, b, _, oldT, _, oldB ->
            if (b - t != oldB - oldT) updateTimeBackdrop()
        }
        media3Content.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (left != oldLeft || top != oldTop || right != oldRight || bottom != oldBottom) applyVideoTransform()
        }
        binding.playerView.useController = false
        episodeWheelScrollBridge = EpisodeScrollBridge(binding.episodeWheelScroll, ::onEpisodeWheelStep)
        // TextureView + 保留最后一帧，减轻 OEM SurfaceView 黑屏
        binding.playerView.setKeepContentOnPlayerReset(true)
        applyVideoTransform()
        applyRoundPlayerChrome()
        if (compactPlayerControls) WatchUi.fitButtonLabel(binding.episodesButton)
        bindControls()
        bindSheets()
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (locked) {
                        showUnlockChip(autoHide = true)
                    } else if (binding.discussionImage.root.visibility == View.VISIBLE) {
                        discussion.closeImage()
                    } else if (binding.sheetScrim.visibility == View.VISIBLE) {
                        backFromSheet()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            },
        )
        bindGestures()
        setupDanmaku()

        lifecycleScope.launch {
            defaultResizeMode = settings.defaultResizeModeNow()
            applyVideoTransform()
            refreshAspectUi()
            currentQuality = settings.maxQualityNow()
            val defaults = settings.videoSpeedDefaultsNow()
            currentSpeed = settings.speedSession.start(defaults)
            bindDefaultSpeed(binding.speedDefaultButton, binding.speedDefaultValue, settings, defaults, compact = true) {
                speedUsage = if (it == DefaultSpeedMode.RECOMMENDED) SpeedUsage() else null
            }
            kernelPreference = settings.playerKernelNow()
            decodePathPreference = settings.decodePathNow()
            screenOffContinue = settings.screenOffContinueNow()
            danmakuEnabled = settings.danmakuEnabledNow()
            danmakuArea = settings.danmakuAreaNow()
            danmakuOpacity = settings.danmakuOpacityNow()
            danmakuTextScale = settings.danmakuTextScaleNow()
            danmakuSpeedKey = settings.danmakuSpeedNow()
            danmakuMerge = settings.danmakuMergeNow()
            powerController.setContinueEnabled(screenOffContinue)
            resetDecodePolicyForDevice()
            PlayerDiagLog.clearSession()
            PlayerDiagLog.i(
                "kernel=$activeKernel soft=$softDecodePreferred mode=$videoCodecMode " +
                    "avcOnly=$forceAvcOnly fragileSoc=${WatchDecodePolicy.isFragileSoc()} " +
                    "ijkAbi=${IjkPlayerEngine.isAbiSupported()} screenOffContinue=$screenOffContinue",
            )
            refreshQualityUi()
            refreshSpeedUi()
            if (castToken != null || existingCast != null) {
                // 后台被系统销毁后，直接重建遥控器。失效的通知不能启动本机播放。
                if (existingCast == null || existingCast !== CastPlaybackService.current ||
                    castToken != null && existingCast.id != castToken
                ) {
                    finish()
                } else {
                    restoreCast(existingCast)
                }
                return@launch
            }
            // 观看历史只传目标集。保留在线选集能力，离线或详情失败时用相同分集的本地缓存。
            val missingList = episodeIds.none { it.isNotBlank() }
            val cachedEpisodes = if (offlineOnly || missingList) {
                cachedResumeEpisodes(videoCache.listReady(), seriesId, initialEpisodeId, initialNumber)
            } else emptyList()
            if (!offlineOnly && missingList &&
                (cachedEpisodes.isEmpty() || getSystemService(ConnectivityManager::class.java)?.activeNetwork != null)
            ) {
                try {
                    val detail = repo.detail(seriesId)
                    episodeIds = detail.episodes.map { it.id }
                    episodeNumbers = detail.episodes.map { it.number }
                    seriesTitle = detail.series.title
                    seriesTotal = detail.series.episodeCount
                    cover = detail.series.cover
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // 下方统一处理离线续播或无可用分集。
                }
            }
            if (offlineOnly || episodeIds.none { it.isNotBlank() }) {
                if (cachedEpisodes.isEmpty()) {
                    val error = if (offlineOnly) R.string.offline_entry_missing else R.string.error_no_play_url
                    Toast.makeText(this@PlayerActivity, error, Toast.LENGTH_LONG).show()
                    finish()
                    return@launch
                }
                offlineOnly = true
                binding.commentsButton.visibility = View.GONE
                episodeIds = cachedEpisodes.map { it.episodeId }
                episodeNumbers = cachedEpisodes.map { it.episodeNumber }
                if (seriesTitle.isBlank()) seriesTitle = cachedEpisodes.first().seriesTitle
                if (cover.isBlank()) cover = cachedEpisodes.first().cover
            }
            val initialEpisode = selectInitialEpisode(
                episodeIds, episodeNumbers, initialEpisodeId, initialNumber, initialPositionMs,
            )
            if (initialEpisode == null) {
                Toast.makeText(this@PlayerActivity, R.string.error_no_play_url, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            episodeIndex = initialEpisode.index
            startPositionMs = initialEpisode.positionMs
            // 等目标集与续播位置确定后再预取，避免误拉第 1 集。
            danmakuClock.reset(startPositionMs)
            binding.danmakuOverlay.seekTo(startPositionMs)
            applyDanmakuPreferences()
            refreshEpisodePicker()
            if (timeLock.isBlocked()) {
                pauseActive()
                TimeLockGate.showLockDialog(
                    activity = this@PlayerActivity,
                    timeLock = timeLock,
                    onUnlocked = {
                        playActive()
                        updatePlayPause()
                    },
                    onCancel = { finish() },
                )
            }
            loadCurrent()
            bindEpisodeWheel()
            // DEBUG only：便于模拟器抓评论附图（adb --ez debug_open_comments true）
            if (BuildConfig.DEBUG && intent.getBooleanExtra(EXTRA_DEBUG_OPEN_COMMENTS, false)) {
                val openImage = intent.getBooleanExtra(EXTRA_DEBUG_OPEN_COMMENT_IMAGE, false)
                binding.root.postDelayed({
                    if (isFinishing || isDestroyed) return@postDelayed
                    openCommentsSheet()
                    lifecycleScope.launch debugComments@{
                        // 等首屏评论就绪；若首屏无图则继续翻页直到找到附图/贴纸
                        repeat(24) { step ->
                            delay(500L)
                            if (isFinishing || isDestroyed) return@debugComments
                            val media = commentAdapter.firstImageOrSticker()
                            if (media != null) {
                                val idx = commentAdapter.firstImageOrStickerIndex()
                                if (idx >= 0) {
                                    binding.discussion.threadList.scrollToPosition(idx)
                                }
                                delay(900L) // 给 Coil 缩略图一点时间
                                if (openImage) {
                                    discussion.openImage(media)
                                }
                                return@debugComments
                            }
                            if (!commentsLoading && commentsHasMore && step >= 2) {
                                loadComments(append = true)
                            }
                        }
                    }
                }, 2_500L)
            }
        }
    }

    private fun bindEpisodeWheel() {
        if (episodeWheelBound) return
        val wheel = EpisodeWheel.create(this, ::onEpisodeWheelStep)
        if (wheel == null && !EpisodeWheel.offersRotary(this)) return
        episodeWheelBound = true
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                try {
                    settings.episodeWheelEnabled.collect { enabled ->
                        episodeWheelEnabled = enabled
                        if (BuildConfig.DEBUG) {
                            Log.d(
                                WHEEL_LOG_TAG,
                                "enabled=$enabled index=$episodeIndex total=${episodeIds.size} focus=${hasWindowFocus()}",
                            )
                        }
                        wheel?.setEnabled(enabled)
                        episodeWheelScrollBridge?.setEnabled(enabled && wheel != null)
                    }
                } finally {
                    episodeWheelEnabled = false
                    wheel?.setEnabled(false)
                    episodeWheelScrollBridge?.setEnabled(false)
                }
            }
        }
    }

    /**
     * The watch framework sends its proprietary wheel callback to the resumed Activity.
     * Its default implementation scrolls the decor view; consume it as an episode step.
     */
    @androidx.annotation.Keep
    fun onEncoderChage(timeSincePreviousMs: Int, scrollDelta: Int) {
        if (BuildConfig.DEBUG) {
            Log.d(
                WHEEL_LOG_TAG,
                "activity callback interval=$timeSincePreviousMs delta=$scrollDelta enabled=$episodeWheelEnabled",
            )
        }
        if (!episodeWheelEnabled) return
        EpisodeWheel.frameworkScrollStep(scrollDelta)?.let(::onEpisodeWheelStep)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (episodeWheelEnabled && playerForeground && hasWindowFocus() && ::binding.isInitialized &&
            binding.sheetScrim.visibility != View.VISIBLE && casting == null) {
            WatchPageInput.rotation(ev)?.let { step ->
                onEpisodeWheelStep(step)
                return true
            }
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun onEpisodeWheelStep(step: Int) {
        val now = SystemClock.uptimeMillis()
        val blockedBy = when {
            casting != null -> "casting"
            !playerForeground -> "background"
            isFinishing -> "finishing"
            !hasWindowFocus() -> "focus"
            userSeeking -> "seeking"
            touchDownTime != null -> "touch"
            binding.sheetScrim.visibility == View.VISIBLE -> "sheet"
            loadingPhaseOverride == PlayerLoadingPolicy.Phase.NEXT_SEASON -> "next-season"
            now - lastEpisodeWheelStepAtMs < EPISODE_WHEEL_DEBOUNCE_MS -> "debounce"
            else -> null
        }
        if (blockedBy != null) {
            if (BuildConfig.DEBUG) {
                Log.d(WHEEL_LOG_TAG, "step=$step ignored=$blockedBy locked=$locked")
            }
            return
        }
        lastEpisodeWheelStepAtMs = now
        if (BuildConfig.DEBUG) Log.d(WHEEL_LOG_TAG, "step=$step episode=$episodeIndex locked=$locked")
        switchEpisode(episodeIndex + step)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            WatchUi.applyImmersive(this)
            // On Android 11, even gesture navigation can consume the first menu tap
            // after video startup. Restore sticky mode only in the focused watch player.
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R && WatchUi.isCompactWatch(this)) {
                WatchUi.restoreStickyFlags(window.decorView)
            }
            // 从桌面回前台时偶发顶栏可点区域被下层盖住；焦点恢复时重排叠层。
            restorePlayerChromeInteraction()
        } else if (::tapDetector.isInitialized) {
            if (::reminderOverlay.isInitialized) reminderOverlay.pause()
            cancelGesture()
        }
    }

    override fun onResume() {
        super.onResume()
        WatchUi.applyImmersive(this)
        ViewCompat.requestApplyInsets(binding.controlsOverlay)
        restorePlayerChromeInteraction()
        if (::volumeSession.isInitialized && playerVolumeGain != 1f) volumeSession.refresh()
        if (resumeAfterXiaoguo) {
            resumeAfterXiaoguo = false
            if (!locked && hasActiveEngine() && casting == null) {
                playActive()
                updatePlayPause()
            }
        }
    }

    /**
     * Home → 再进播放页后，顶栏「弹」/评论/画面/旋转偶发点不动，需离开重进才恢复。
     * 常见原因：sheetScrim 残留 VISIBLE 却无任何 sheet（全屏吃触摸），或手势/叠层卡住。
     */
    private fun restorePlayerChromeInteraction() {
        if (!::binding.isInitialized) return
        // 退后台时若 DOWN 未收到 CANCEL，手势状态会粘住；直接清零。
        cancelLongPressArm()
        endSpeedBoost()
        gestureMode = GestureMode.NONE
        touchDownTime = null
        tapCancelled = false
        pinchSpan = 0f
        userSeeking = false
        seekTracker.clear()
        clearSwipeFeedback()
        hideGestureHint()
        updateSeekUi()

        // 孤儿 scrim：看得见顶栏但点谁都进 scrim，表现为「顶栏控件死了」
        ensureSheetScrimConsistent()
        syncWatchGestures()

        binding.gestureLayer.isEnabled = true
        binding.gestureLayer.isClickable = true
        // 叠层：手势 → 控件栏 → sheet；锁定态解锁钮压在手势层之上（gestureLayer elevation=1dp 会抢触摸）
        binding.gestureLayer.bringToFront()
        binding.controlsOverlay.bringToFront()
        binding.sheetScrim.bringToFront()
        if (locked && unlockChipVisible && !anyPlayerSheetVisible()) {
            ensureUnlockChipInteractive()
        }

        val topActions = listOf(
            binding.backButton,
            binding.qualityButton,
            binding.danmakuButton,
            binding.commentsButton,
            binding.moreButton,
            binding.rotateButton,
        )
        for (view in topActions) {
            view.isEnabled = true
            view.isClickable = true
        }
        if (offlineOnly) {
            binding.commentsButton.visibility = View.GONE
        }
        if (!locked && controlsVisible) {
            binding.controlsOverlay.visibility = View.VISIBLE
            // 状态条在 overlay 内，但曾被 inset 回调单独 GONE；回前台时一并拉回。
            syncStatusHudWithChrome()
        }
        ViewCompat.requestApplyInsets(binding.controlsOverlay)
    }

    /**
     * 时间/电量在 controlsOverlay 内，隐藏靠 overlay；此处只在应显示时强制 VISIBLE。
     * 切勿在 chrome 隐藏时单独 GONE——inset 回调会把条卡住，直到整页重开。
     */
    private fun syncStatusHudWithChrome() {
        if (!::statusHud.isInitialized) return
        if (!locked && controlsVisible) {
            statusHud.setVisible(true)
        }
    }

    /** 任一 sheet 可见才允许 scrim 盖住全屏；否则强制收起，避免挡顶栏点击。 */
    private fun anyPlayerSheetVisible(): Boolean =
        binding.qualitySheet.visibility == View.VISIBLE ||
            binding.speedSheet.visibility == View.VISIBLE ||
            binding.moreSheet.visibility == View.VISIBLE ||
            binding.aspectSheet.visibility == View.VISIBLE ||
            binding.danmakuSheet.visibility == View.VISIBLE ||
            binding.episodesSheet.visibility == View.VISIBLE ||
            binding.discussion.root.visibility == View.VISIBLE

    private fun ensureSheetScrimConsistent() {
        if (!anyPlayerSheetVisible() && binding.sheetScrim.visibility == View.VISIBLE) {
            binding.sheetScrim.visibility = View.GONE
            setCommentsSheetOpen(false)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_LANDSCAPE, landscapePreferred)
        casting?.sessionId?.let { outState.putString(CastPlaybackService.EXTRA_SESSION, it) }
        sessionResizeMode?.let { outState.putString(STATE_RESIZE_MODE, it.name) }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        WatchUi.applyImmersive(this)
        installPlayerChromeInsets()
        applyRoundPlayerChrome()
        // 横竖切换后重算 IJK / Media3 比例与缩放
        binding.playerRoot.post {
            applyVideoTransform()
            refreshEpisodeGridSpan()
            discussion.fit()
            updateDanmakuSheetHeight()
        }
    }

    /** 视频全屏；顶/底 chrome 背景贴物理边，安全边只写到可点控件。 */
    private fun installPlayerChromeInsets() {
        PlayerChromeInsets.install(
            videoRoot = binding.playerRoot,
            chromeOverlay = binding.controlsOverlay,
            topChrome = binding.topChrome,
            bottomBar = binding.bottomBar,
            miniProgress = binding.miniProgress,
            onApplied = { pad ->
                chromeSafePad = pad
                applyRoundPlayerChrome()
                if (::binding.isInitialized && updateDanmakuRegion()) {
                    rebuildDanmakuSchedule(
                        currentDanmakuSourceItems(),
                        incremental = false,
                    )
                }
            },
        )
    }

    private fun bindControls() {
        with(binding) {
            listOf(
                episodesButton, speedButton, moreFavoriteButton, castButton,
                quality360, quality480, quality540, quality720, quality1080,
                speedDefaultTitle, speedDefaultValue, speedSheetTitle,
                aspectFit, aspectFill, aspectStretch, aspectZoomReset,
                danmakuAreaSingle, danmakuAreaTop, danmakuAreaFull,
                danmakuOpacity60, danmakuOpacity85, danmakuOpacity100,
                danmakuSizeSmall, danmakuSizeNormal, danmakuSizeLarge,
                danmakuSpeedSlow, danmakuSpeedNormal, danmakuSpeedFast,
            ).forEach(WatchUi::fitButtonLabel)
        }
        binding.backButton.setOnClickListener { finish() }
        binding.lockButton.setOnClickListener { setLocked(true) }
        binding.unlockButton.setOnClickListener {
            // 点在解锁钮上：真正解锁（空白处只负责显隐）
            setLocked(false)
        }
        binding.moreButton.setOnClickListener {
            if (locked) return@setOnClickListener
            openMoreSheet()
        }
        // Use the existing header row on watches, without reducing the scrollable menu.
        binding.moreTitle.visibility = if (WatchUi.isCompactWatch(this)) View.GONE else View.VISIBLE
        ViewCompat.setAccessibilityPaneTitle(binding.moreSheet, binding.moreTitle.text)
        binding.moreCloseButton.setOnClickListener { closeSheets() }
        binding.castButton.setOnClickListener {
            if (!locked && casting == null) openCast()
        }
        listOf(binding.qualitySheetBack, binding.aspectSheetBack, binding.speedSheetBack,
            binding.episodesSheetBack).forEach { button ->
            button.setOnClickListener { backFromSheet() }
        }
        binding.moreQualityButton.setOnClickListener { openQualitySheet() }
        binding.moreCommentsButton.setOnClickListener { openCommentsSheet() }
        binding.moreSpeedButton.setOnClickListener { openSpeedSheet() }
        WatchUi.fitButtonLabel(binding.moreXiaoguo)
        binding.moreXiaoguo.setOnClickListener {
            if (locked || casting != null) return@setOnClickListener
            endSpeedBoost()
            closeSheets()
            resumeAfterXiaoguo = isActivelyPlaying()
            if (resumeAfterXiaoguo) pauseActive()
            XiaoguoActivity.open(this, seriesTitle, episodeNumbers.getOrNull(episodeIndex) ?: (episodeIndex + 1))
        }
        binding.moreRotateButton.setOnClickListener {
            closeSheets()
            rotatePlayer()
        }
        binding.morePreviousButton.setOnClickListener {
            closeSheets()
            switchEpisode(episodeIndex - 1)
        }
        binding.moreLockButton.setOnClickListener { setLocked(true) }
        binding.moreAspectRow.setOnClickListener {
            if (locked) return@setOnClickListener
            openAspectSheet()
        }
        binding.moreDanmakuRow.setOnClickListener {
            if (locked) return@setOnClickListener
            openDanmakuSheet()
        }
        binding.moreSleepTimerRow.setOnClickListener {
            if (locked) return@setOnClickListener
            openSleepTimerDialog()
        }
        binding.danmakuSheetClose.setOnClickListener { closeSheets() }
        binding.danmakuSwitchChip.setOnClickListener { toggleDanmaku() }
        binding.danmakuAreaSingle.setOnClickListener { updateDanmakuAreaInPlayer(DanmakuArea.SINGLE) }
        binding.danmakuAreaTop.setOnClickListener { updateDanmakuAreaInPlayer(DanmakuArea.TOP) }
        binding.danmakuAreaFull.setOnClickListener { updateDanmakuAreaInPlayer(DanmakuArea.FULL) }
        binding.danmakuOpacity60.setOnClickListener { updateDanmakuOpacityInPlayer(0.60f) }
        binding.danmakuOpacity85.setOnClickListener { updateDanmakuOpacityInPlayer(0.85f) }
        binding.danmakuOpacity100.setOnClickListener { updateDanmakuOpacityInPlayer(1.0f) }
        binding.danmakuSizeSmall.setOnClickListener { updateDanmakuTextScaleInPlayer(0.70f) }
        binding.danmakuSizeNormal.setOnClickListener { updateDanmakuTextScaleInPlayer(0.85f) }
        binding.danmakuSizeLarge.setOnClickListener { updateDanmakuTextScaleInPlayer(1.0f) }
        binding.danmakuSpeedSlow.setOnClickListener { updateDanmakuSpeedInPlayer("slow") }
        binding.danmakuSpeedNormal.setOnClickListener { updateDanmakuSpeedInPlayer("normal") }
        binding.danmakuSpeedFast.setOnClickListener { updateDanmakuSpeedInPlayer("fast") }
        binding.danmakuMergeRow.setOnClickListener { toggleDanmakuMergeInPlayer() }
        binding.rotateButton.setOnClickListener { rotatePlayer() }
        binding.prevButton.setOnClickListener {
            switchEpisode(episodeIndex - 1)
            scheduleHideControls()
        }
        binding.nextButton.setOnClickListener {
            switchEpisode(episodeIndex + 1)
            scheduleHideControls()
        }
        binding.playPauseButton.setOnClickListener {
            if (!hasActiveEngine()) return@setOnClickListener
            endSpeedBoost()
            if (isActivelyPlaying()) {
                pauseActive()
                saveProgress(force = true)
            } else {
                playActive()
            }
            updatePlayPause()
            scheduleHideControls()
        }
        binding.retryButton.setOnClickListener {
            // 手动重试：清空失败档与回退计数，再走一遍
            resetPlaybackRecoveryState()
            loadCurrent(LoadOrigin.MANUAL)
        }
        binding.qualityButton.setOnClickListener { openQualitySheet() }
        binding.danmakuButton.setOnClickListener { toggleDanmaku() }
        // 离线下载仅在详情页发起。下一集预加载只用播放器内存。
        binding.cacheButton.visibility = View.GONE
        binding.speedButton.setOnClickListener { openSpeedSheet() }
        binding.episodesButton.setOnClickListener { openEpisodesSheet() }
        binding.commentsButton.setOnClickListener { openCommentsSheet() }
        binding.commentsButton.contentDescription = getString(R.string.cd_comments)
        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val duration = activeDuration().takeIf { it > 0 } ?: return
                binding.timeCurrent.text = formatTime(duration * progress / 1000)
                if (binding.miniProgress.progress != progress) {
                    binding.miniProgress.progress = progress
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
                hideControlsJob?.cancel()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val duration = activeDuration().takeIf { it > 0 } ?: 0L
                userSeeking = false
                if (seekBar != null && duration > 0) {
                    seekActive(duration * seekBar.progress / 1000)
                } else {
                    updateSeekUi()
                }
                saveProgress(force = true)
                scheduleHideControls()
            }
        })
    }

    private fun bindSheets() {
        episodeAdapter = EpisodeAdapter { episode ->
            val index = episodeIds.indexOf(episode.id)
            if (index >= 0) switchEpisode(index)
            closeSheets()
        }
        binding.episodePicker.layoutManager = watchPosterLayout(binding.root, WatchUi.episodeColumns(this))
        binding.episodePicker.enableRectangularMotion()
        binding.moreScroll.useRectangularScroll()
        binding.danmakuSettingsScroll.useRectangularScroll()
        binding.episodePicker.adapter = episodeAdapter

        commentAdapter = EpisodeCommentAdapter(
            onImageClick = discussion::openImage,
            onLikeClick = { comment -> toggleCommentDigg(comment, like = true) },
            onDislikeClick = { comment -> toggleCommentDigg(comment, like = false) },
            onFooterRetry = { loadComments(append = true) },
        )
        discussion.bind(
            commentAdapter, R.string.cd_comments_close, R.string.comments_empty,
            onClose = ::closeSheets,
            retry = { loadComments(append = false, force = true) },
            nextPage = { if (commentsHasMore && !commentsLoading) loadComments(append = true) },
        )
        updateCommentsSheetTitle()

        binding.sheetScrim.setOnClickListener { closeSheets() }
        binding.quality360.setOnClickListener { applyQuality(360) }
        binding.quality480.setOnClickListener { applyQuality(480) }
        binding.quality540.setOnClickListener { applyQuality(540) }
        binding.quality720.setOnClickListener { applyQuality(720) }
        binding.quality1080.setOnClickListener { applyQuality(1080) }
        speedOptions.bind(::applySpeed)
        binding.aspectFit.setOnClickListener { applyResizeMode(VideoResizeMode.FIT) }
        binding.aspectFill.setOnClickListener { applyResizeMode(VideoResizeMode.FILL) }
        binding.aspectStretch.setOnClickListener { applyResizeMode(VideoResizeMode.STRETCH) }
        binding.aspectZoomReset.setOnClickListener {
            videoTransform = VideoAspectHelper.Transform()
            applyVideoTransform()
            showGestureHint(getString(R.string.zoom_reset_done))
            closeSheets()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun bindGestures() {
        // Wear OS 可能从画面中间就接管右滑。进度、缩放和两侧调节共用整个手势层。
        if (Build.VERSION.SDK_INT >= 29 && watchGestures) {
            binding.gestureLayer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncWatchGestures() }
        }
        tapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (locked || gestureMode != GestureMode.NONE) return false
                    return binding.gestureLayer.performClick()
                }

                override fun onDoubleTap(e: MotionEvent): Boolean = true

                override fun onDoubleTapEvent(e: MotionEvent): Boolean {
                    if (e.actionMasked == MotionEvent.ACTION_UP && !locked && gestureMode == GestureMode.NONE) {
                        togglePlayPauseGesture()
                    }
                    return true
                }
            },
        ).also { it.setIsLongpressEnabled(false) }
        binding.gestureLayer.setOnClickListener {
            if (locked) {
                if (unlockChipVisible) hideUnlockChip() else showUnlockChip(autoHide = true)
            } else if (binding.sheetScrim.visibility == View.VISIBLE) {
                closeSheets()
            } else {
                toggleControls()
            }
        }
        binding.gestureLayer.setOnTouchListener { layer, event ->
            if (watchGestures && event.actionMasked == MotionEvent.ACTION_DOWN) {
                layer.parent?.requestDisallowInterceptTouchEvent(true)
            }
            handleGesture(event)
        }
    }

    private fun syncWatchGestures() {
        if (Build.VERSION.SDK_INT < 29 || !watchGestures) return
        val layer = binding.gestureLayer
        // 菜单、选集和评论仍可用系统返回逐层收起。播放画面（含锁定态）独占拖动。
        layer.systemGestureExclusionRects = if (anyPlayerSheetVisible() || layer.width == 0 || layer.height == 0) {
            emptyList()
        } else {
            listOf(Rect(0, 0, layer.width, layer.height))
        }
    }

    private fun armLongPress() {
        cancelLongPressArm()
        if (locked) return
        longPressArmed = true
        gestureHandler.postDelayed(
            longPressRunnable,
            ViewConfiguration.getLongPressTimeout().toLong(),
        )
    }

    private fun cancelLongPressArm() {
        longPressArmed = false
        gestureHandler.removeCallbacks(longPressRunnable)
    }

    /**
     * 圆盘 / 大圆角：安全边只垫命中目标（状态条、顶栏钮、锁、底栏钮），
     * 不垫 topChrome / bottomBar 整栏——背景与 miniProgress 贴物理边。
     */
    private fun applyRoundPlayerChrome() {
        val side = WatchUi.sideMeterMarginPx(this)
        (binding.brightnessMeter.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
            lp.marginStart = side
            binding.brightnessMeter.layoutParams = lp
        }
        (binding.volumeMeter.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
            lp.marginEnd = side
            binding.volumeMeter.layoutParams = lp
        }
        val round = WatchUi.useRoundLayout(this)
        val cornerSafe = WatchUi.needsCornerSafeInset(this)
        val preferred = WatchUi.preferredInsets(this)
        val safe = chromeSafePad
        val size = WatchUi.windowSize(this)
        val metrics = resources.displayMetrics
        val windowWidth = binding.playerRoot.width.takeIf { it > 0 } ?: size.x
        val windowHeight = binding.playerRoot.height.takeIf { it > 0 } ?: size.y
        val diameter = minOf(windowWidth, windowHeight)
        val settings = WatchDisplaySettings.load(this)
        val rectangular = WatchDisplayGeometry.isRectangularWatch(windowWidth, windowHeight, cornerSafe, round)
        rectangularPlayerControls = rectangular
        val insets = ViewCompat.getRootWindowInsets(binding.controlsOverlay)
        val lowerRadius = WatchUi.roundedCornerRadius(insets, upper = false)
        binding.miniProgress.fit(
            if (round || rectangular) PlayerChromeInsets.miniTrack(
                diameter, round, lowerRadius, metrics.density,
                safe?.system ?: androidx.core.graphics.Insets.NONE,
            ) else null,
        )
        val rows = if (safe != null && (round || rectangular)) {
            PlayerChromeInsets.watchRows(
                diameter = diameter,
                density = metrics.density,
                clockTextPx = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 10f, metrics),
                round = round, pad = safe,
                automaticSides = settings.horizontalPercent < 0,
                automaticEnds = settings.verticalPercent < 0,
                topRadius = WatchUi.roundedCornerRadius(insets, upper = true),
                bottomRadius = lowerRadius,
                rowWidth = windowWidth,
            )
        } else null
        val sidePad = rows?.side ?: safe?.let { maxOf(it.left, it.right) } ?: preferred.horizontal
        val topSafe = rows?.top ?: safe?.top ?: preferred.top
        val bottomSafe = rows?.bottom ?: safe?.bottom ?: preferred.vertical
        // 方形或圆角矩形屏保留老布局的直达入口，只有圆屏用精简控件。
        compactPlayerControls = round
        val quickActionsVisible = if (compactPlayerControls) View.GONE else View.VISIBLE
        binding.qualityButton.visibility = quickActionsVisible
        binding.danmakuButton.visibility =
            if (quickActionsVisible == View.VISIBLE && UpstreamRoutes.isEnabled("video.danmaku")) View.VISIBLE else View.GONE
        binding.commentsButton.visibility =
            if (offlineOnly || !UpstreamRoutes.isEnabled("video.comments")) View.GONE else quickActionsVisible
        binding.rotateButton.visibility = quickActionsVisible
        binding.prevButton.visibility = quickActionsVisible
        binding.lockButton.visibility = quickActionsVisible
        binding.speedButton.visibility = quickActionsVisible
        refreshMoreActionVisibility()
        // 横屏底栏左右：清圆角即可，勿把角弧全量内收（0.5.6 过大留白）
        val landscape = resources.configuration.orientation ==
            android.content.res.Configuration.ORIENTATION_LANDSCAPE || landscapePreferred
        val cornerRadius = WatchDisplayGeometry.fallbackCornerRadius(
            widthPx = metrics.widthPixels,
            heightPx = metrics.heightPixels,
            round = round,
            compact = cornerSafe,
        )
        val bottomCornerSide = WatchDisplayGeometry.cornerSideInset(cornerRadius, bottomSafe)
        val bottomSidePad = rows?.buttonSide ?: WatchDisplayGeometry.bottomChromeSidePad(
            sidePad = sidePad,
            cornerSideInset = bottomCornerSide,
            landscape = landscape,
            cornerSafe = cornerSafe,
            landscapeCapPx = WatchUi.dp(this, 18f),
            portraitCapPx = WatchUi.dp(this, 20f),
        )
        // 状态条 / 中区锁：只用常规 sidePad，勿跟底栏巨大角弧 pad
        binding.playerStatusStrip.setPadding(
            sidePad,
            topSafe,
            sidePad,
            binding.playerStatusStrip.paddingBottom,
        )
        binding.midControls.setPadding(sidePad, 0, sidePad, 0)
        // 底栏按钮行：左右+底安全边；整栏容器与进度贴真底
        binding.bottomButtons.setPadding(
            bottomSidePad,
            if (rows == null) WatchUi.dp(this, 4f) else 0,
            bottomSidePad,
            bottomSafe,
        )
        applyBottomRoundControlsFit(bottomSidePad, rows)
        val timeRow = binding.timeCurrent.parent as? android.view.View
        val seekSide = rows?.seekSide ?: sidePad
        timeRow?.setPadding(seekSide, timeRow.paddingTop, seekSide, timeRow.paddingBottom)
        // 保留拖动区域的 34dp 高度，只让轨道和两侧时间再靠近播放键，给画面和字幕留空间。
        val shift = rows?.seekShift ?: 0
        binding.seekBar.apply { setPaddingRelative(paddingStart, shift * 2, paddingEnd, 0) }
        binding.timeCurrent.translationY = shift.toFloat()
        binding.timeTotal.translationY = shift.toFloat()
        if (round || rectangular) {
            // 极小表盘或放大字号时，时间保持单行，给中间的轨道留下拖动空间。
            val timeSize = minOf(resources.getDimension(R.dimen.watch_meta), diameter * .05f)
            val timeWidth = minOf(WatchUi.dp(this, 28f), diameter * 11 / 100)
            for (label in listOf(binding.timeCurrent, binding.timeTotal)) {
                label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, timeSize)
                if (label.minWidth != timeWidth) label.minWidth = timeWidth
            }
        }
        binding.playerNotice.setPadding(sidePad, binding.playerNotice.paddingTop, sidePad, binding.playerNotice.paddingBottom)
        if (round) {
            // 弹出的整块菜单比状态行宽，不能随控制栏一起挪到圆弧上。
            val menuInset = minOf(size.x, size.y) * 14 / 100
            roundMenus.fit(maxOf(sidePad, menuInset), maxOf(topSafe, bottomSafe, menuInset))
        } else {
            if (rectangular) fitRectangularSheets()
            val margin = maxOf(sidePad, WatchUi.dp(this, 18f))
            val vertical = WatchUi.dp(this, 12f)
            val width = minOf(resources.displayMetrics.widthPixels - margin * 2, WatchUi.dp(this, 240f))
            val lp = binding.moreSheet.layoutParams as FrameLayout.LayoutParams
            if (lp.width != width || lp.leftMargin != margin || lp.topMargin != vertical) {
                lp.width = width.coerceAtLeast(1)
                lp.setMargins(margin, vertical, margin, vertical)
                binding.moreSheet.layoutParams = lp
            }
        }
        fitSpeedOptions(size.y)
        val seasonLp = binding.seasonBanner.layoutParams as? android.widget.FrameLayout.LayoutParams
        if (seasonLp != null) {
            val h = when {
                round -> WatchUi.edgeInsetPx(this)
                cornerSafe -> WatchUi.dp(this, 16f)
                else -> WatchUi.dp(this, 14f)
            }
            seasonLp.marginStart = h
            seasonLp.marginEnd = h
            binding.seasonBanner.layoutParams = seasonLp
        }
        (binding.gestureHint.layoutParams as FrameLayout.LayoutParams).let { lp ->
            val top = topSafe + WatchUi.dp(this, 4f)
            if (lp.topMargin != top || lp.marginStart != sidePad || lp.marginEnd != sidePad) {
                lp.topMargin = top
                lp.marginStart = sidePad
                lp.marginEnd = sidePad
                binding.gestureHint.layoutParams = lp
            }
        }
        // 顶栏行：左右安全边（顶已由 status strip 承担）
        val topExtra = when {
            round -> WatchUi.dp(this, 6f)
            cornerSafe -> WatchUi.dp(this, 4f)
            else -> WatchUi.dp(this, 2f)
        }
        val topSidePad = maxOf(rows?.headerSide ?: sidePad, topExtra)
        binding.topBar.setPadding(
            topSidePad,
            binding.topBar.paddingTop,
            topSidePad,
            binding.topBar.paddingBottom,
        )
        applyTopChromeFit(topSidePad, rows?.roundClockSize)
        refreshPlayerTitle()
        // 解锁芯片靠左：与 midControls 左 padding 对齐
        (binding.unlockButton.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            lp.marginStart = sidePad
            lp.marginEnd = 0
            binding.unlockButton.layoutParams = lp
        }
        // 状态条只在 chrome 应显示时拉回 VISIBLE；隐藏交给 overlay，避免单独 GONE 卡住。
        syncStatusHudWithChrome()
    }

    /**
     * 底栏圆形控件：始终 width=height，空间不够整体缩小方寸。
     * 行：选集 · 上 · 播 · 下 · 横屏；倍速在中区右侧，不占底栏。
     */
    private fun applyBottomRoundControlsFit(bottomSidePad: Int, rows: PlayerChromeInsets.WatchRows?) {
        val density = resources.displayMetrics.density
        val available = (resources.displayMetrics.widthPixels - bottomSidePad * 2).coerceAtLeast(0)
        val spec = rows?.rectangularButtons ?: PlayerRoundControlsFit.fit(availablePx = available, density = density)

        fun setSquareNoWeight(view: View, size: Int, pad: Int) {
            val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
            if (lp.width != size || lp.height != size || lp.weight != 0f) {
                lp.width = size
                lp.height = size
                lp.weight = 0f
                view.layoutParams = lp
            }
            view.minimumWidth = size
            view.minimumHeight = size
            view.setPadding(pad, pad, pad, pad)
        }

        val playSize = if (compactPlayerControls) rows?.roundButtonSize ?: WatchUi.dp(this, 42f) else spec.playSizePx
        val playPad = if (compactPlayerControls) (playSize * .22f).roundToInt() else spec.playPadPx
        setSquareNoWeight(binding.playPauseButton, playSize, playPad)
        if (!compactPlayerControls) {
            setSquareNoWeight(binding.episodesButton, spec.pillSizePx, minOf(spec.pillPadHPx, WatchUi.dp(this, 3.5f)))
            setSquareNoWeight(binding.rotateButton, spec.pillSizePx, spec.iconPadPx)
        }
        val weightedButtons = if (compactPlayerControls) {
            listOf(binding.episodesButton, binding.nextButton)
        } else {
            listOf(binding.prevButton, binding.nextButton)
        }
        val touchHeight = if (compactPlayerControls) playSize else spec.prevNextMinPx
        weightedButtons.forEach { button ->
            val lp = button.layoutParams as? LinearLayout.LayoutParams ?: return@forEach
            if (lp.height != touchHeight || lp.weight != 1f) {
                lp.height = touchHeight
                lp.width = 0
                lp.weight = 1f
                button.layoutParams = lp
            }
            button.minimumWidth = if (compactPlayerControls) 0 else spec.prevNextMinPx
            button.minimumHeight = touchHeight
            val pad = if (compactPlayerControls) minOf(WatchUi.dp(this, 4f), playSize / 10) else spec.iconPadPx
            button.setPadding(pad, pad, pad, pad)
        }
        if (compactPlayerControls) {
            // 圆屏下沿的整块触摸区超出可见弦长。只给文字着色，保留原有点击范围。
            binding.episodesButton.setBackgroundResource(android.R.color.transparent)
            binding.episodesButton.setShadowLayer(2f * density, 0f, density, 0xCC000000.toInt())
        } else {
            binding.episodesButton.setBackgroundResource(R.drawable.bg_player_pill)
            binding.episodesButton.setShadowLayer(0f, 0f, 0f, 0)
        }

        // 中区侧控（锁/倍速）+ 解锁：偏小正方形，不抢画面
        applyMidSideControlsFit()
    }

    /** 左锁 / 右倍速 / 解锁：紧凑 34dp 方控（低于旧 48dp）。 */
    private fun applyMidSideControlsFit() {
        val size = WatchUi.dp(this, 34f)
        val iconPad = WatchUi.dp(this, 7f)
        listOf(binding.lockButton, binding.unlockButton).forEach { chip ->
            val lp = chip.layoutParams ?: return@forEach
            if (lp.width != size || lp.height != size) {
                lp.width = size
                lp.height = size
                chip.layoutParams = lp
            }
            chip.minimumWidth = size
            chip.minimumHeight = size
            chip.setPadding(iconPad, iconPad, iconPad, iconPad)
        }
        val speedLp = binding.speedButton.layoutParams as? LinearLayout.LayoutParams
        if (speedLp != null) {
            if (speedLp.width != size || speedLp.height != size || speedLp.weight != 0f) {
                speedLp.width = size
                speedLp.height = size
                speedLp.weight = 0f
                binding.speedButton.layoutParams = speedLp
            }
            binding.speedButton.minimumWidth = size
            binding.speedButton.minimumHeight = size
            val padding = WatchUi.dp(this, 3f)
            binding.speedButton.setPadding(padding, 0, padding, 0)
        }
    }

    /**
     * 小屏 / 界面缩放：收顶栏动作（横屏已改底栏右角，不再预留右上）。
     */
    private fun applyTopChromeFit(topSidePad: Int, clockSizePx: Float?) {
        val density = resources.displayMetrics.density
        val available = (resources.displayMetrics.widthPixels - topSidePad * 2).coerceAtLeast(0)
        val spec = if (rectangularPlayerControls) {
            PlayerTopChromeFit.fit(
                available, density,
                qualityTextPx = binding.qualityButton.paint.measureText("1080p").roundToInt(),
                episodeTextPx = binding.playerTitle.paint.measureText(getString(R.string.player_episode_short, 88)).roundToInt(),
            )
        } else PlayerTopChromeFit.fit(availablePx = available, density = density)

        fun sizeSquare(view: View, size: Int) {
            val lp = view.layoutParams ?: return
            if (lp.width != size || lp.height != size) {
                lp.width = size
                lp.height = size
                view.layoutParams = lp
            }
        }

        if (compactPlayerControls) {
            val size = WatchUi.dp(this, 36f)
            val iconPad = WatchUi.dp(this, 7f)
            sizeSquare(binding.backButton, size)
            sizeSquare(binding.moreButton, size)
            binding.backButton.setPadding(iconPad, iconPad, iconPad, iconPad)
            binding.moreButton.setPadding(WatchUi.dp(this, 8f), WatchUi.dp(this, 8f), WatchUi.dp(this, 8f), WatchUi.dp(this, 8f))
            binding.playerTitle.minimumWidth = 0
            binding.playerTitle.visibility = View.VISIBLE
            binding.playerTitle.gravity = android.view.Gravity.CENTER
            binding.playerTitle.ellipsize = android.text.TextUtils.TruncateAt.END
            binding.topBar.setPadding(topSidePad, 0, topSidePad, WatchUi.dp(this, 3f))
            if (clockSizePx != null) {
                binding.statusClock.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, clockSizePx)
                binding.statusBatteryText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, clockSizePx)
            }
            return
        }

        binding.topBar.setPadding(topSidePad, WatchUi.dp(this, 2f), topSidePad, WatchUi.dp(this, 8f))
        binding.statusClock.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.watch_meta))
        binding.statusBatteryText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.watch_meta))
        binding.playerTitle.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        binding.playerTitle.ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
        sizeSquare(binding.backButton, spec.backSizePx)
        val backPad = (spec.backSizePx * 0.22f).roundToInt().coerceAtLeast(WatchUi.dp(this, 5f))
        binding.backButton.setPadding(backPad, backPad, backPad, backPad)

        val titleLp = binding.playerTitle.layoutParams as? LinearLayout.LayoutParams
        if (titleLp != null) {
            binding.playerTitle.minimumWidth = spec.titleMinWidthPx
            val margin = if (spec.titleMinWidthPx == 0) 0 else WatchUi.dp(this, 2f)
            if (titleLp.marginStart != margin || titleLp.marginEnd != margin) {
                titleLp.marginStart = margin
                titleLp.marginEnd = margin
                binding.playerTitle.layoutParams = titleLp
            }
            binding.playerTitle.visibility =
                if (spec.titleMinWidthPx == 0 && available < WatchUi.dp(this, 200f)) {
                    View.GONE
                } else {
                    View.VISIBLE
                }
        }

        val qualityLp = binding.qualityButton.layoutParams
        if (qualityLp != null && qualityLp.height != spec.actionSizePx) {
            qualityLp.height = spec.actionSizePx
            binding.qualityButton.layoutParams = qualityLp
        }
        binding.qualityButton.minWidth = spec.qualityMinWidthPx
        binding.qualityButton.setPadding(
            spec.qualityPadHPx,
            binding.qualityButton.paddingTop,
            spec.qualityPadHPx,
            binding.qualityButton.paddingBottom,
        )

        sizeSquare(binding.danmakuButton, spec.actionSizePx)
        sizeSquare(binding.commentsButton, spec.actionSizePx)
        sizeSquare(binding.moreButton, spec.actionSizePx)
        val iconPad = (spec.actionSizePx * 0.19f).roundToInt().coerceAtLeast(WatchUi.dp(this, 4f))
        binding.commentsButton.setPadding(iconPad, iconPad, iconPad, iconPad)
        binding.moreButton.setPadding(iconPad, iconPad, iconPad, iconPad)
        binding.danmakuGlyph.textSize = (spec.actionSizePx / density) * 0.44f
        binding.topBar.touchDelegate = null
    }

    private fun setLocked(value: Boolean) {
        cancelGesture()
        locked = value
        if (locked) {
            closeSheets()
            hideControls()
            // 防误触：藏控件、吞手势；画面保持可见；小解锁钮可自动隐藏
            binding.controlsOverlay.visibility = View.GONE
            binding.miniProgress.visibility = View.GONE
            binding.brightnessMeter.visibility = View.GONE
            binding.volumeMeter.visibility = View.GONE
            hideGestureHint()
            showUnlockChip(autoHide = true)
        } else {
            hideUnlockChip()
            showControls(autoHide = true)
        }
    }

    private fun rotatePlayer() {
        if (locked) return
        landscapePreferred = !landscapePreferred
        applyRequestedOrientation(announce = true)
        scheduleHideControls()
    }

    private fun applyRequestedOrientation(announce: Boolean) {
        requestedOrientation = if (landscapePreferred) {
            // sensorLandscape：允许倒装横屏，手表腕姿更友好
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        binding.rotateButton.contentDescription = getString(
            if (landscapePreferred) R.string.rotate_portrait else R.string.rotate_landscape,
        )
        if (announce) {
            showGestureHint(
                getString(
                    if (landscapePreferred) R.string.rotate_landscape else R.string.rotate_portrait,
                ),
            )
        }
    }

    private fun refreshEpisodeGridSpan() {
        val lm = binding.episodePicker.layoutManager as? GridLayoutManager ?: return
        lm.spanCount = WatchUi.episodeColumns(this)
    }

    /** 锁定态小解锁钮：数秒后或点空白隐藏；再点任意处唤出。非全屏遮罩。 */
    private fun showUnlockChip(autoHide: Boolean) {
        if (!locked) return
        unlockChipVisible = true
        ensureUnlockChipInteractive()
        if (autoHide) scheduleHideUnlockChip() else hideUnlockJob?.cancel()
    }

    private fun hideUnlockChip() {
        unlockChipVisible = false
        binding.unlockButton.visibility = View.GONE
        binding.playerRoot.touchDelegate = null
        hideUnlockJob?.cancel()
        hideUnlockJob = null
    }

    /**
     * 解锁钮须可点：gestureLayer elevation=1dp 会盖住无 elevation 的兄弟；
     * 收小到 34dp 后扩大命中，避免只看见点不着。
     */
    private fun ensureUnlockChipInteractive() {
        if (!::binding.isInitialized || !locked) return
        val chip = binding.unlockButton
        chip.visibility = View.VISIBLE
        chip.isEnabled = true
        chip.isClickable = true
        chip.isFocusable = true
        chip.elevation = WatchUi.dp(this, 6f).toFloat()
        chip.bringToFront()
        binding.playerRoot.post {
            if (!::binding.isInitialized || !locked || !unlockChipVisible) return@post
            expandUnlockTouchDelegate()
        }
    }

    private fun expandUnlockTouchDelegate() {
        val parent = binding.playerRoot
        val child = binding.unlockButton
        val hit = Rect()
        child.getHitRect(hit)
        val extra = WatchUi.dp(this, 14f)
        hit.left = (hit.left - extra).coerceAtLeast(0)
        hit.top = (hit.top - extra).coerceAtLeast(0)
        hit.right = (hit.right + extra).coerceAtMost(parent.width)
        hit.bottom = (hit.bottom + extra).coerceAtMost(parent.height)
        parent.touchDelegate = TouchDelegate(hit, child)
    }

    /** 手势层坐标是否落在解锁钮（含扩大边）内。 */
    private fun isWithinUnlockHit(event: MotionEvent): Boolean {
        val chip = binding.unlockButton
        if (chip.visibility != View.VISIBLE) return false
        val extra = WatchUi.dp(this, 14f).toFloat()
        val layer = binding.gestureLayer
        val left = chip.left - layer.left - extra
        val top = chip.top - layer.top - extra
        val right = chip.right - layer.left + extra
        val bottom = chip.bottom - layer.top + extra
        return event.x in left..right && event.y in top..bottom
    }

    private fun scheduleHideUnlockChip() {
        hideUnlockJob?.cancel()
        hideUnlockJob = lifecycleScope.launch {
            delay(UNLOCK_CHIP_AUTO_HIDE_MS)
            if (locked && unlockChipVisible) {
                hideUnlockChip()
            }
        }
    }

    private fun handleGesture(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            touchDownTime = event.downTime
            downX = event.x
            downY = event.y
            downContentX = downX + binding.gestureLayer.left - binding.playerRoot.paddingLeft
            tapCancelled = false
            if (!locked) {
                hideControlsJob?.cancel()
                scrubStartPos = activePosition()
                tapDetector.onTouchEvent(event)
                armLongPress()
            }
            return true
        }

        if (touchDownTime != event.downTime) return true
        if (locked) {
            if (action == MotionEvent.ACTION_POINTER_DOWN ||
                action == MotionEvent.ACTION_MOVE &&
                PlayerGestureArbiter.shouldCancelLongPress(event.x - downX, event.y - downY, touchSlop.toFloat())
            ) {
                tapCancelled = true
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                touchDownTime = null
                if (action == MotionEvent.ACTION_UP && !tapCancelled) {
                    // 兜底：部分机型 elevation/叠层异常时手势层仍吃到解锁区触摸
                    if (unlockChipVisible && isWithinUnlockHit(event)) {
                        setLocked(false)
                    } else {
                        binding.gestureLayer.performClick()
                    }
                }
            }
            return true
        }

        // A claimed hold owns this stream, including drift and extra fingers, until it ends.
        if (gestureMode == GestureMode.BOOST) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) finishGesture(false)
            return true
        }

        if (action == MotionEvent.ACTION_POINTER_DOWN) {
            if (gestureMode != GestureMode.PINCH) {
                cancelLongPressArm()
                cancelTap()
                if (gestureMode == GestureMode.VOLUME) volumeSession.cancelGesture()
                clearSwipeFeedback()
                gestureMode = GestureMode.PINCH
                hideControls()
                hideGestureHint()
            }
            updatePinch(event)
            return true
        }

        if (gestureMode == GestureMode.PINCH) {
            when (action) {
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_UP -> updatePinch(event)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finishGesture(false)
            }
            return true
        }

        when (action) {
            MotionEvent.ACTION_MOVE -> handleSwipe(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (gestureMode == GestureMode.NONE && !tapCancelled) tapDetector.onTouchEvent(event)
                finishGesture(action == MotionEvent.ACTION_UP)
            }
        }
        return true
    }

    private fun handleSwipe(event: MotionEvent) {
        val dx = event.x - downX
        val dy = event.y - downY
        val slop = touchSlop.toFloat()
        if (gestureMode == GestureMode.NONE) {
            if (PlayerGestureArbiter.shouldCancelLongPress(dx, dy, slop)) {
                cancelLongPressArm()
                cancelTap()
            }
            if (!PlayerGestureArbiter.shouldClaimSwipe(dx, dy, slop)) return
            gestureMode = classifyGesture(downContentX, dx, dy)
            if (gestureMode == GestureMode.VOLUME) volumeSession.begin()
            if (gestureMode == GestureMode.BRIGHTNESS) brightnessStart = currentBrightness()
            if (gestureMode == GestureMode.PAN) {
                previousTouchX = downX
                previousTouchY = downY
            }
            if (gestureMode != GestureMode.SEEK) {
                hideControls()
                hideGestureHint()
            }
            hideControlsJob?.cancel()
        }

        when (gestureMode) {
            GestureMode.PAN -> {
                val viewport = videoViewport() ?: return
                videoTransform = viewport.moveFocus(
                    videoTransform, 1f, previousTouchX, previousTouchY, event.x, event.y,
                )
                previousTouchX = event.x
                previousTouchY = event.y
                applyVideoTransform()
            }
            GestureMode.SEEK -> {
                val duration = activeDuration().takeIf { it > 0 } ?: return
                val delta = ((dx / playerContentWidth()) * duration * 0.5f).toLong()
                val target = (scrubStartPos + delta).coerceIn(0L, duration)
                scrubTarget = target
                val progress = ((target * 1000) / duration).toInt().coerceIn(0, 1000)
                binding.seekBar.progress = progress
                binding.miniProgress.progress = progress
                binding.timeCurrent.text = formatTime(target)
                val sign = if (delta >= 0) "+" else "−"
                showGestureHint("$sign${formatTime(abs(delta))}  ${formatTime(target)}")
            }
            GestureMode.BRIGHTNESS -> {
                // 允许 0%：卧看时 5% 下限仍偏亮；系统 window 亮度 0 仍可点亮控件。
                val next = (brightnessStart - dy / playerContentHeight()).coerceIn(0f, 1f)
                val percent = (next * 100).roundToInt()
                applyBrightness(next)
                binding.brightnessBar.progress = percent
                binding.brightnessPercent.text = getString(R.string.gesture_value_percent, percent)
                binding.brightnessMeter.visibility = View.VISIBLE
            }
            GestureMode.VOLUME -> volumeSession.move(-dy / playerContentHeight())
            else -> Unit
        }
    }

    private fun updatePinch(event: MotionEvent) {
        val lifted = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        if (event.pointerCount - (if (lifted >= 0) 1 else 0) < 2) {
            pinchSpan = 0f
            return
        }
        val first = if (lifted == 0) 1 else 0
        val second = if (lifted == 0 || lifted == 1) 2 else 1
        val x = (event.getX(first) + event.getX(second)) / 2f
        val y = (event.getY(first) + event.getY(second)) / 2f
        val span = PlayerGestureArbiter.movement(
            event.getX(second) - event.getX(first), event.getY(second) - event.getY(first),
        ).coerceAtLeast(touchSlop.toFloat().coerceAtLeast(1f))
        // Re-anchor when the pointer set changes. The platform detector's minimum span can
        // exceed the width of a watch, so scale from the actual spacing of the fingers.
        if (event.actionMasked == MotionEvent.ACTION_MOVE && pinchSpan > 0f) {
            val viewport = videoViewport()
            if (viewport != null) {
                val oldPercent = (videoTransform.zoom * 100f).roundToInt()
                videoTransform = viewport.moveFocus(videoTransform, span / pinchSpan, previousTouchX, previousTouchY, x, y)
                applyVideoTransform()
                val percent = (videoTransform.zoom * 100f).roundToInt()
                if (percent != oldPercent) showGestureHint(getString(R.string.zoom_hint, percent))
            }
        }
        previousTouchX = x
        previousTouchY = y
        pinchSpan = span
    }

    private fun finishGesture(commitSeek: Boolean) {
        cancelLongPressArm()
        if (gestureMode == GestureMode.VOLUME) {
            if (commitSeek) volumeSession.finish() else volumeSession.cancelGesture()
        }
        val target = scrubTarget
        endSpeedBoost()
        gestureMode = GestureMode.NONE
        touchDownTime = null
        pinchSpan = 0f
        if (commitSeek && target != null) {
            // 先清手势态再提交 seek，避免 clearSwipeFeedback() 用旧播放位置把进度条拉回
            scrubTarget = null
            binding.brightnessMeter.visibility = View.GONE
            binding.volumeMeter.visibility = View.GONE
            seekActive(target)
            saveProgress(force = true)
        } else {
            clearSwipeFeedback()
        }
        if (controlsVisible) scheduleHideControls()
    }

    private fun clearSwipeFeedback() {
        val hadSeek = scrubTarget != null
        scrubTarget = null
        binding.brightnessMeter.visibility = View.GONE
        binding.volumeMeter.visibility = View.GONE
        if (hadSeek) updateSeekUi()
    }

    private fun cancelGesture() {
        if (touchDownTime == null) return
        cancelTap()
        finishGesture(false)
        hideGestureHint()
    }

    private fun cancelTap() {
        if (tapCancelled) return
        tapCancelled = true
        val down = touchDownTime ?: return
        val cancel = MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, downX, downY, 0)
        try {
            tapDetector.onTouchEvent(cancel)
        } finally {
            cancel.recycle()
        }
    }

    /** 左右分区沿全屏手势层的宽度计算。 */
    private fun classifyGesture(startX: Float, dx: Float, dy: Float): GestureMode {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            landscapePreferred
        return when (
            PlayerGestureZones.classify(
                startXInContent = startX,
                dx = dx,
                dy = dy,
                contentWidth = playerContentWidth(),
                landscape = landscape,
                zoomed = videoTransform.zoom > VideoAspectHelper.MIN_USER_ZOOM,
            )
        ) {
            PlayerGestureZones.Mode.BRIGHTNESS -> GestureMode.BRIGHTNESS
            PlayerGestureZones.Mode.VOLUME -> GestureMode.VOLUME
            PlayerGestureZones.Mode.SEEK -> GestureMode.SEEK
            PlayerGestureZones.Mode.PAN -> GestureMode.PAN
        }
    }

    private fun playerContentWidth(): Int = PlayerGestureZones.contentWidth(
        binding.playerRoot.width,
        binding.playerRoot.paddingLeft,
        binding.playerRoot.paddingRight,
    )

    private fun playerContentHeight(): Int = PlayerGestureZones.contentHeight(
        binding.playerRoot.height,
        binding.playerRoot.paddingTop,
        binding.playerRoot.paddingBottom,
    )

    private fun currentBrightness(): Float {
        val lp = window.attributes
        return if (lp.screenBrightness in 0f..1f) {
            lp.screenBrightness
        } else {
            runCatching {
                Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f
            }.getOrDefault(0.5f)
        }
    }

    private fun applyBrightness(value: Float) {
        val lp = window.attributes
        lp.screenBrightness = value
        window.attributes = lp
        // 亮屏策略交给 PlaybackPowerController（前台在播才 KEEP_SCREEN_ON）
        syncPlaybackPower()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handled = super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_UP && ::volumeSession.isInitialized &&
            (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
                event.keyCode == KeyEvent.KEYCODE_VOLUME_MUTE)
        ) {
            // System keys own the new stream level. Drop any old fractional gain after the change.
            volumeSession.refresh()
        }
        return handled
    }

    private fun applyPlayerVolumeGain(gain: Float) {
        val v = gain.coerceIn(0f, 1f)
        player?.volume = v
        ijkEngine?.setVolume(v)
    }

    private fun toggleControls() {
        if (controlsVisible) hideControls() else showControls(autoHide = true)
    }

    private fun showControls(autoHide: Boolean) {
        if (locked) return
        controlsVisible = true
        updateSeekUi(forceAll = true)
        binding.controlsOverlay.visibility = View.VISIBLE
        updateTimeBackdrop()
        updateDanmakuControlBounds()
        binding.miniProgress.visibility = View.GONE
        binding.seasonBanner.visibility = if (nextSeasonWork != null) View.VISIBLE else View.GONE
        // 状态条可能在 chrome 隐藏期间被 inset 回调设为 GONE，唤出时必须拉回。
        syncStatusHudWithChrome()
        wakeProgressLoop()
        if (autoHide) scheduleHideControls() else hideControlsJob?.cancel()
    }

    private fun hideControls() {
        ensureSheetScrimConsistent()
        if (binding.sheetScrim.visibility == View.VISIBLE) return
        controlsVisible = false
        updateSeekUi(forceAll = false)
        binding.controlsOverlay.visibility = View.GONE
        updateDanmakuControlBounds()
        binding.seasonBanner.visibility = View.GONE
        binding.miniProgress.visibility = if (locked) View.GONE else View.VISIBLE
        // 不单独 GONE 状态条：随 overlay 隐藏即可；避免再显时条仍 GONE。
        hideControlsJob?.cancel()
    }

    private fun scheduleHideControls() {
        hideControlsJob?.cancel()
        hideControlsJob = lifecycleScope.launch {
            delay(3_200)
            if (!userSeeking && touchDownTime == null && isActivelyPlaying() && !locked &&
                binding.retryButton.visibility != View.VISIBLE
            ) {
                hideControls()
            }
        }
    }

    private fun openQualitySheet() {
        if (locked) return
        binding.sheetScrim.visibility = View.VISIBLE
        binding.qualitySheet.visibility = View.VISIBLE
        setSpeedSheetVisible(false)
        showMoreActions(false)
        binding.aspectSheet.visibility = View.GONE
        binding.danmakuSheet.visibility = View.GONE
        binding.episodesSheet.visibility = View.GONE
        binding.discussion.root.visibility = View.GONE
        setCommentsSheetOpen(false)
        refreshQualityUi()
        hideControlsJob?.cancel()
        showControls(autoHide = false)
    }

    private fun fitSpeedOptions(windowHeight: Int) {
        val sheet = binding.speedSheet
        val lp = sheet.layoutParams as FrameLayout.LayoutParams
        val height = windowHeight - lp.topMargin - lp.bottomMargin -
            sheet.paddingTop - sheet.paddingBottom - binding.speedHeader.layoutParams.height
        // Two rate rows plus a full-width settings row. Scroll instead of shrinking touch
        // targets further on small landscape displays or with large manual display scales.
        val row = ((height - 3 * WatchUi.dp(this, 4f)) / 3)
            .coerceIn(WatchUi.dp(this, 30f), WatchUi.dp(this, 42f))
        speedOptions.setRowHeight(row)
        val params = binding.speedDefaultButton.layoutParams
        if (params.height != row) {
            params.height = row
            binding.speedDefaultButton.layoutParams = params
        }
    }

    /** Keep keys and accessibility navigation inside the rate picker, even over a paused frame. */
    private fun setSpeedSheetVisible(visible: Boolean) = with(binding) {
        if ((speedSheet.visibility == View.VISIBLE) == visible) return@with
        val restoreFocus = !visible && speedSheet.hasFocus()
        controlsOverlay.descendantFocusability = if (visible) ViewGroup.FOCUS_BLOCK_DESCENDANTS
            else ViewGroup.FOCUS_BEFORE_DESCENDANTS
        controlsOverlay.importantForAccessibility = if (visible) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        gestureLayer.isFocusable = !visible
        gestureLayer.importantForAccessibility = if (visible) View.IMPORTANT_FOR_ACCESSIBILITY_NO
            else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        sheetScrim.isFocusable = !visible
        sheetScrim.importantForAccessibility = if (visible) View.IMPORTANT_FOR_ACCESSIBILITY_NO
            else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        speedSheet.visibility = if (visible) View.VISIBLE else View.GONE
        if (!speedSheet.isInTouchMode) {
            if (visible) speedSheetBack.requestFocus()
            else if (restoreFocus) {
                if (moreSheet.isShown) moreSpeedButton.requestFocus() else speedButton.requestFocus()
            }
        }
    }

    private fun openSpeedSheet() {
        if (locked) return
        endSpeedBoost()
        binding.sheetScrim.visibility = View.VISIBLE
        setSpeedSheetVisible(true)
        binding.speedScroll.scrollTo(0, 0)
        binding.qualitySheet.visibility = View.GONE
        showMoreActions(false)
        binding.aspectSheet.visibility = View.GONE
        binding.danmakuSheet.visibility = View.GONE
        binding.episodesSheet.visibility = View.GONE
        binding.discussion.root.visibility = View.GONE
        setCommentsSheetOpen(false)
        refreshSpeedUi()
        hideControlsJob?.cancel()
        showControls(autoHide = false)
    }

    private fun favoriteSeries(): Series? {
        if (seriesId.isBlank() || seriesTitle.isBlank()) return null
        return Series(seriesId, seriesTitle, cover, episodeCount = knownSeriesTotal(), source = source)
    }

    private fun knownSeriesTotal() = ContentRepository.episodeTotal(seriesTotal, episodeIds.size, offlineOnly)

    private fun showMoreActions(visible: Boolean) {
        if (visible) {
            favoriteButton.bind(favoriteSeries())
        } else if (binding.moreSheet.visibility == View.VISIBLE) {
            favoriteButton.bind(null)
        }
        binding.moreSheet.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun openMoreSheet() {
        if (locked) return
        binding.sheetScrim.visibility = View.VISIBLE
        showMoreActions(true)
        refreshMoreActionVisibility()
        binding.morePreviousButton.isEnabled = episodeIndex > 0
        binding.morePreviousButton.alpha = if (binding.morePreviousButton.isEnabled) 1f else 0.45f
        binding.moreRotateButton.text = binding.rotateButton.contentDescription
        binding.moreScroll.scrollTo(0, 0)
        refreshMoreDanmakuSummary()
        refreshMoreSleepTimerSummary()
        binding.qualitySheet.visibility = View.GONE
        setSpeedSheetVisible(false)
        binding.aspectSheet.visibility = View.GONE
        binding.danmakuSheet.visibility = View.GONE
        binding.episodesSheet.visibility = View.GONE
        binding.discussion.root.visibility = View.GONE
        setCommentsSheetOpen(false)
        hideControlsJob?.cancel()
        showControls(autoHide = false)
    }

    private fun refreshMoreActionVisibility() = with(binding) {
        val extra = if (compactPlayerControls) View.VISIBLE else View.GONE
        // Hide the whole row on rectangular screens, including its leading gap.
        morePlaybackTools.visibility = extra
        listOf(moreQualityButton, moreSpeedButton, moreRotateButton, morePreviousButton, moreLockButton)
            .forEach { it.visibility = extra }
        moreCommentsButton.visibility =
            if (offlineOnly || !UpstreamRoutes.isEnabled("video.comments")) View.GONE else extra
        moreDanmakuRow.visibility =
            if (extra == View.VISIBLE && UpstreamRoutes.isEnabled("video.danmaku")) View.VISIBLE else View.GONE
        // Offline playback and the remote comments switch can both hide the first action.
        listOf(moreAspectRow, moreDanmakuRow, moreRotateButton, moreSleepTimerRow).forEach { button ->
            val lp = button.layoutParams as LinearLayout.LayoutParams
            val margin = if (!compactPlayerControls || (moreCommentsButton.visibility == View.GONE && button === moreRotateButton)) {
                0
            } else WatchUi.dp(this@PlayerActivity, 4f)
            if (lp.marginStart != margin) {
                lp.marginStart = margin
                button.layoutParams = lp
            }
        }
    }

    private fun backFromSheet() {
        if (compactPlayerControls && binding.moreSheet.visibility != View.VISIBLE &&
            binding.episodesSheet.visibility != View.VISIBLE
        ) {
            openMoreSheet()
        } else {
            closeSheets()
        }
    }

    private fun openAspectSheet() {
        if (locked) return
        binding.sheetScrim.visibility = View.VISIBLE
        binding.aspectSheet.visibility = View.VISIBLE
        showMoreActions(false)
        binding.danmakuSheet.visibility = View.GONE
        binding.qualitySheet.visibility = View.GONE
        setSpeedSheetVisible(false)
        binding.episodesSheet.visibility = View.GONE
        binding.discussion.root.visibility = View.GONE
        setCommentsSheetOpen(false)
        refreshAspectUi()
        hideControlsJob?.cancel()
        showControls(autoHide = false)
    }

    /** 播放内弹幕设置面板：底栏半高，不暂停播放与弹幕，调参数可即时看到效果。 */
    private fun openDanmakuSheet() {
        if (locked) return
        updateDanmakuSheetHeight()
        binding.sheetScrim.visibility = View.VISIBLE
        binding.danmakuSheet.visibility = View.VISIBLE
        showMoreActions(false)
        binding.aspectSheet.visibility = View.GONE
        binding.qualitySheet.visibility = View.GONE
        setSpeedSheetVisible(false)
        binding.episodesSheet.visibility = View.GONE
        binding.discussion.root.visibility = View.GONE
        setCommentsSheetOpen(false)
        refreshDanmakuSheetUi()
        hideControlsJob?.cancel()
        showControls(autoHide = false)
    }

    private fun updateDanmakuSheetHeight() {
        if (compactPlayerControls) return
        val viewportH = binding.playerRoot.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val isLandscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val defaultHeight = CommentUiFormat.sheetListHeightPx(
            viewportHeightPx = viewportH,
            isLandscape = isLandscape,
            density = resources.displayMetrics.density,
        )
        val lp = binding.danmakuSettingsScroll.layoutParams
        if (lp != null && lp.height != defaultHeight) {
            lp.height = defaultHeight
            binding.danmakuSettingsScroll.layoutParams = lp
        }
    }

    private fun refreshMoreDanmakuSummary() {
        val active = danmakuActive()
        binding.moreDanmakuRow.setText(
            when {
                compactPlayerControls && active -> R.string.menu_danmaku
                compactPlayerControls -> R.string.menu_danmaku_off
                active -> R.string.player_more_danmaku_active
                else -> R.string.player_more_danmaku_inactive
            },
        )
    }

    private fun refreshMoreSleepTimerSummary() {
        binding.moreSleepTimerRow.text = when (sleepTimer.mode()) {
            PlayerSleepTimer.Mode.OFF ->
                getString(if (compactPlayerControls) R.string.menu_time_header else R.string.player_sleep_timer)
            PlayerSleepTimer.Mode.AFTER_EPISODE ->
                getString(if (compactPlayerControls) R.string.menu_sleep_end else R.string.player_sleep_timer_episode)
            PlayerSleepTimer.Mode.MINUTES_15, PlayerSleepTimer.Mode.MINUTES_30 -> getString(
                if (compactPlayerControls) R.string.menu_sleep_left else R.string.player_sleep_timer_minutes,
                sleepTimer.remainingMinutes(),
            )
        }
        binding.moreSleepTimerRow.isSelected = sleepTimer.mode() != PlayerSleepTimer.Mode.OFF
    }

    private fun openSleepTimerDialog() {
        closeSheets()
        val modes = listOf(
            PlayerSleepTimer.Mode.OFF,
            PlayerSleepTimer.Mode.AFTER_EPISODE,
            PlayerSleepTimer.Mode.MINUTES_15,
            PlayerSleepTimer.Mode.MINUTES_30,
        )
        val labels = arrayOf(
            getString(R.string.sleep_timer_option_off),
            getString(R.string.sleep_timer_option_episode),
            getString(R.string.sleep_timer_option_15),
            getString(R.string.sleep_timer_option_30),
        )
        val checked = modes.indexOf(sleepTimer.mode()).coerceAtLeast(0)
        showWatchChoice(
            R.string.player_sleep_timer, labels.toList(), checked,
            onCancel = { if (compactPlayerControls && playerForeground && !isFinishing) openMoreSheet() },
        ) { which ->
            val chosen = modes.getOrElse(which) { PlayerSleepTimer.Mode.OFF }
            sleepTimer.setMode(chosen)
            if (chosen == PlayerSleepTimer.Mode.AFTER_EPISODE) nextEpisode.clear()
            refreshMoreSleepTimerSummary()
            val msg = when (chosen) {
                PlayerSleepTimer.Mode.OFF -> getString(R.string.sleep_timer_set_off)
                PlayerSleepTimer.Mode.AFTER_EPISODE -> getString(R.string.sleep_timer_set_episode)
                PlayerSleepTimer.Mode.MINUTES_15 -> getString(R.string.sleep_timer_set_minutes, 15)
                PlayerSleepTimer.Mode.MINUTES_30 -> getString(R.string.sleep_timer_set_minutes, 30)
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            if (controlsVisible) scheduleHideControls()
        }
    }

    private fun triggerSleepTimerPause(markCompleted: Boolean) {
        sleepTimer.clear()
        refreshMoreSleepTimerSummary()
        pauseActive()
        updatePlayPause()
        if (markCompleted) markSeekCompleted()
        saveProgress(force = true)
        if (!locked) showControls(autoHide = false)
        Toast.makeText(this, R.string.sleep_timer_triggered, Toast.LENGTH_LONG).show()
    }

    private fun refreshDanmakuSheetUi() {
        val active = danmakuActive()
        binding.danmakuSwitchChip.isSelected = active
        binding.danmakuSwitchChip.text = getString(
            if (active) R.string.danmaku_state_on else R.string.danmaku_state_off,
        )
        binding.danmakuOptionsGroup.alpha = if (active) 1f else 0.55f

        binding.danmakuAreaSingle.isSelected = danmakuArea == DanmakuArea.SINGLE
        binding.danmakuAreaTop.isSelected = danmakuArea == DanmakuArea.TOP
        binding.danmakuAreaFull.isSelected = danmakuArea == DanmakuArea.FULL

        val normOpacity = SettingsStore.normalizeDanmakuOpacity(danmakuOpacity)
        binding.danmakuOpacity60.isSelected = normOpacity == 0.60f
        binding.danmakuOpacity85.isSelected = normOpacity == 0.85f
        binding.danmakuOpacity100.isSelected = normOpacity == 1.0f

        val normScale = SettingsStore.normalizeDanmakuTextScale(danmakuTextScale)
        binding.danmakuSizeSmall.isSelected = normScale == 0.70f
        binding.danmakuSizeNormal.isSelected = normScale == 0.85f
        binding.danmakuSizeLarge.isSelected = normScale == 1.0f

        val normSpeed = SettingsStore.normalizeDanmakuSpeed(danmakuSpeedKey)
        binding.danmakuSpeedSlow.isSelected = normSpeed == "slow"
        binding.danmakuSpeedNormal.isSelected = normSpeed == "normal"
        binding.danmakuSpeedFast.isSelected = normSpeed == "fast"

        binding.danmakuMergeChip.isSelected = danmakuMerge
        binding.danmakuMergeChip.text = getString(
            if (danmakuMerge) R.string.danmaku_state_on else R.string.danmaku_state_off,
        )
        refreshMoreDanmakuSummary()
    }

    private suspend fun ensureDanmakuOnForEdit() {
        if (!danmakuEnabled) {
            danmakuEnabled = true
            settings.setDanmakuEnabled(true)
        }
        if (danmakuArea == DanmakuArea.OFF) {
            danmakuArea = DanmakuArea.TOP
            settings.setDanmakuArea(danmakuArea)
        }
    }

    private fun updateDanmakuAreaInPlayer(area: DanmakuArea) {
        lifecycleScope.launch {
            danmakuArea = area
            if (!danmakuEnabled) {
                danmakuEnabled = true
                settings.setDanmakuEnabled(true)
            }
            settings.setDanmakuArea(area)
            applyDanmakuPreferences()
            refreshDanmakuSheetUi()
        }
    }

    private fun updateDanmakuOpacityInPlayer(opacity: Float) {
        lifecycleScope.launch {
            danmakuOpacity = SettingsStore.normalizeDanmakuOpacity(opacity)
            ensureDanmakuOnForEdit()
            settings.setDanmakuOpacity(danmakuOpacity)
            applyDanmakuPreferences()
            refreshDanmakuSheetUi()
        }
    }

    private fun updateDanmakuTextScaleInPlayer(scale: Float) {
        lifecycleScope.launch {
            danmakuTextScale = SettingsStore.normalizeDanmakuTextScale(scale)
            ensureDanmakuOnForEdit()
            settings.setDanmakuTextScale(danmakuTextScale)
            applyDanmakuPreferences()
            refreshDanmakuSheetUi()
        }
    }

    private fun updateDanmakuSpeedInPlayer(speedKey: String) {
        lifecycleScope.launch {
            danmakuSpeedKey = SettingsStore.normalizeDanmakuSpeed(speedKey)
            ensureDanmakuOnForEdit()
            settings.setDanmakuSpeed(danmakuSpeedKey)
            applyDanmakuPreferences()
            refreshDanmakuSheetUi()
        }
    }

    private fun toggleDanmakuMergeInPlayer() {
        lifecycleScope.launch {
            danmakuMerge = !danmakuMerge
            settings.setDanmakuMerge(danmakuMerge)
            applyDanmakuPreferences()
            refreshDanmakuSheetUi()
        }
    }

    /** 方表保留底部选集，按完整行分配高度，防止最后一行正好被屏幕圆角切掉。 */
    private fun fitRectangularSheets() {
        val inset = maxOf(WatchUi.dp(this, 8f), WatchUi.rectangularPanelInset(binding.playerRoot, 12f))
        for (sheet in listOf(binding.episodesSheet, binding.danmakuSheet)) {
            val lp = sheet.layoutParams as FrameLayout.LayoutParams
            if (lp.leftMargin != inset || lp.rightMargin != inset || lp.bottomMargin != inset || lp.topMargin != inset) {
                lp.setMargins(inset, inset, inset, inset)
                sheet.layoutParams = lp
            }
        }
        val h = WatchUi.windowSize(this).y
        val density = resources.displayMetrics.density
        val columns = (binding.episodePicker.layoutManager as? GridLayoutManager)?.spanCount ?: WatchUi.episodeColumns(this)
        val available = (h - 2 * inset - WatchUi.dp(this, 46f)).coerceAtLeast(1)
        val desired = WatchPresentation.pickerHeight(episodeIds.size, columns, available, density)
        val params = binding.episodePicker.layoutParams
        if (params.height != desired) {
            params.height = desired
            binding.episodePicker.layoutParams = params
        }
    }

    private fun openEpisodesSheet() {
        if (locked) return
        refreshEpisodePicker()
        binding.sheetScrim.visibility = View.VISIBLE
        binding.episodesSheet.visibility = View.VISIBLE
        binding.qualitySheet.visibility = View.GONE
        setSpeedSheetVisible(false)
        showMoreActions(false)
        binding.aspectSheet.visibility = View.GONE
        binding.danmakuSheet.visibility = View.GONE
        binding.discussion.root.visibility = View.GONE
        setCommentsSheetOpen(false)
        hideControlsJob?.cancel()
        showControls(autoHide = false)
        if (compactPlayerControls) {
            val columns = (binding.episodePicker.layoutManager as? GridLayoutManager)?.spanCount ?: 1
            roundMenus.fitEpisodes(episodeIds.size, columns)
        } else if (rectangularPlayerControls) fitRectangularSheets()
        binding.episodePicker.post {
            val position = episodeIndex.coerceAtLeast(0)
            if (compactPlayerControls) {
                val manager = binding.episodePicker.layoutManager as? GridLayoutManager
                val offset = (binding.episodePicker.height - WatchUi.dp(this, 40f)).coerceAtLeast(0) / 2
                if (position < (manager?.spanCount ?: 1)) {
                    manager?.scrollToPositionWithOffset(0, 0)
                } else manager?.scrollToPositionWithOffset(position, offset)
            } else binding.episodePicker.scrollToPosition(position)
        }
    }

    /** 打开评论 sheet；不暂停播放；仅此时才拉第一页。离线包入口不展示评论钮。 */
    private fun openCommentsSheet() {
        if (locked || offlineOnly) return
        discussion.fit()
        binding.sheetScrim.visibility = View.VISIBLE
        binding.discussion.root.visibility = View.VISIBLE
        binding.qualitySheet.visibility = View.GONE
        setSpeedSheetVisible(false)
        showMoreActions(false)
        binding.aspectSheet.visibility = View.GONE
        binding.danmakuSheet.visibility = View.GONE
        binding.episodesSheet.visibility = View.GONE
        setCommentsSheetOpen(true)
        hideControlsJob?.cancel()
        showControls(autoHide = false)
        val episodeId = episodeIds.getOrNull(episodeIndex).orEmpty()
        if (episodeId.isBlank()) {
            discussion.content(0)
            return
        }
        if (commentsEpisodeId != episodeId) {
            resetCommentsState(episodeId)
        }
        if (!commentsLoadedOnce) {
            loadComments(append = false)
        } else {
            discussion.content(commentAdapter.commentCount())
        }
    }

    private fun setCommentsSheetOpen(open: Boolean) {
        syncWatchGestures()
        // 可选：评论 sheet 打开时暂缓弹幕绘制帧预算，关闭后恢复
        if (open) {
            binding.danmakuOverlay.setDrawingEnabled(false)
            stopDanmakuDrawLoop()
        } else if (danmakuActive()) {
            binding.danmakuOverlay.setDrawingEnabled(true)
            wakeDanmakuIfNeeded()
        }
    }

    private fun updateCommentsSheetTitle() {
        discussion.title(R.string.menu_episode_comments, commentsTotalCount)
    }

    private fun resetCommentsState(episodeId: String) {
        commentsJob?.cancel()
        commentsJob = null
        discussion.closeImage()
        commentsEpisodeId = episodeId
        commentsNextCursor = ""
        commentsHasMore = false
        commentsLoading = false
        commentsLoadedOnce = false
        commentsTotalCount = 0L
        updateCommentsSheetTitle()
        commentAdapter.clear()
        binding.discussion.threadList.scrollToPosition(0)
    }

    private val commentDiggInFlight = mutableSetOf<String>()
    /** 本会话成功点赞态；刷新列表时盖过服务端/缓存，避免 user_digged 丢。 */
    private val commentDiggOverrides = mutableMapOf<String, Boolean>()

    private fun toggleCommentDigg(
        comment: com.hongguo.watch.upstream.EpisodeComment,
        like: Boolean,
    ) {
        if (!redfruitAccount.hasCloudSession()) {
            val hint = if (redfruitAccount.status.value.needsInitialMergeChoice) R.string.comment_digg_need_merge
                else R.string.comment_digg_need_login
            Toast.makeText(this, hint, Toast.LENGTH_SHORT).show()
            return
        }
        if (seriesId.isBlank() || comment.id.isBlank()) return
        if (!commentDiggInFlight.add(comment.id)) return
        val snapshot = commentAdapter.find(comment.id) ?: comment
        val episodeId = episodeIds.getOrNull(episodeIndex).orEmpty()
        val transition = CommentUiFormat.computeDiggTransition(snapshot, like)
        // 乐观立即更新图标与计数，弱网下无需等待网络往返；失败时回滚
        commentAdapter.patch(snapshot.id) { transition.optimisticRow }
        val remoteAgree = transition.remoteAgree
        if (remoteAgree == null) {
            commentDiggInFlight.remove(comment.id)
            return
        }
        lifecycleScope.launch {
            try {
                redfruitAccount.agreeVideoComment(
                    commentId = snapshot.id,
                    agree = remoteAgree,
                )
                commentDiggOverrides[snapshot.id] = remoteAgree
                if (episodeId.isNotBlank()) {
                    repo.clearEpisodeCommentsFor(seriesId, episodeId)
                }
            } catch (error: Exception) {
                val reason = CommentUiFormat.writeFailure(error)
                PlayerDiagLog.e("comment digg failed reason=$reason")
                if (episodeId == episodeIds.getOrNull(episodeIndex).orEmpty()) {
                    commentAdapter.patch(snapshot.id) { snapshot }
                    if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                        Toast.makeText(this@PlayerActivity, reason.message, Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                commentDiggInFlight.remove(comment.id)
            }
        }
    }

    private fun loadComments(append: Boolean, force: Boolean = false) {
        val episodeId = episodeIds.getOrNull(episodeIndex) ?: return
        if (seriesId.isBlank() || episodeId.isBlank()) return
        if (commentsLoading) return
        if (append && !commentsHasMore) return
        if (!append && commentsLoadedOnce && !force) return
        val cursor = if (append) commentsNextCursor else ""
        if (append && cursor.isBlank()) return
        commentsLoading = true
        if (!append) {
            discussion.loading()
            if (force) commentAdapter.clear()
        } else {
            commentAdapter.setFooterState(EpisodeCommentAdapter.FooterState.LOADING)
        }
        val requestSeries = seriesId
        val requestEpisode = episodeId
        commentsJob?.cancel()
        commentsJob = lifecycleScope.launch {
            try {
                val page = repo.episodeComments(requestSeries, requestEpisode, cursor)
                if (seriesId != requestSeries || episodeIds.getOrNull(episodeIndex) != requestEpisode) {
                    return@launch
                }
                if (!append || page.total > commentsTotalCount) {
                    commentsTotalCount = page.total
                    updateCommentsSheetTitle()
                }
                commentsNextCursor = page.nextCursor
                commentsHasMore = page.hasMore
                commentsLoadedOnce = true
                commentAdapter.submit(
                    page.items,
                    append = append,
                    diggOverrides = commentDiggOverrides,
                )
                commentAdapter.setFooterState(
                    if (commentsHasMore) {
                        EpisodeCommentAdapter.FooterState.HIDDEN
                    } else if (commentAdapter.commentCount() > 0) {
                        EpisodeCommentAdapter.FooterState.END
                    } else {
                        EpisodeCommentAdapter.FooterState.HIDDEN
                    },
                )
                discussion.content(commentAdapter.commentCount())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!append && commentAdapter.commentCount() == 0) {
                    discussion.error()
                } else if (append) {
                    commentAdapter.setFooterState(EpisodeCommentAdapter.FooterState.ERROR)
                }
            } finally {
                if (commentsEpisodeId == requestEpisode) commentsLoading = false
            }
        }
    }

    private fun closeSheets() {
        discussion.closeImage()
        binding.sheetScrim.visibility = View.GONE
        binding.qualitySheet.visibility = View.GONE
        setSpeedSheetVisible(false)
        showMoreActions(false)
        binding.aspectSheet.visibility = View.GONE
        binding.danmakuSheet.visibility = View.GONE
        binding.episodesSheet.visibility = View.GONE
        binding.discussion.root.visibility = View.GONE
        setCommentsSheetOpen(false)
        ensureSheetScrimConsistent()
        scheduleHideControls()
    }

    private fun applyResizeMode(mode: VideoResizeMode) {
        sessionResizeMode = mode
        videoTransform = videoTransform.copy(x = 0f, y = 0f)
        applyVideoTransform()
        refreshAspectUi()
        showGestureHint(getString(mode.hintRes))
        closeSheets()
    }

    private fun refreshAspectUi() {
        binding.aspectFit.isSelected = resizeMode == VideoResizeMode.FIT
        binding.aspectFill.isSelected = resizeMode == VideoResizeMode.FILL
        binding.aspectStretch.isSelected = resizeMode == VideoResizeMode.STRETCH
        binding.moreAspectRow.contentDescription = getString(resizeMode.hintRes)
    }

    @OptIn(UnstableApi::class)
    private fun applyVideoTransform() {
        val mode = media3ResizeMode(resizeMode)
        if (binding.playerView.resizeMode != mode) binding.playerView.resizeMode = mode
        val viewport = videoViewport()
        viewport?.let { videoTransform = it.constrain(videoTransform) }
        ijkEngine?.setAspect(resizeMode, videoTransform)
        // Keep PlayerView as the clipping viewport so FILL retains its offscreen picture for panning.
        media3Content.scaleX = videoTransform.zoom
        media3Content.scaleY = videoTransform.zoom
        media3Content.translationX = videoTransform.x
        media3Content.translationY = videoTransform.y
        updateTimeBackdrop(viewport)
    }

    private fun updateTimeBackdrop(viewport: VideoAspectHelper.Viewport? = videoViewport()) {
        val over = (rectangularPlayerControls || compactPlayerControls) && PlayerChromeInsets.timeOverPicture(
            viewport, videoTransform, binding.bottomButtons.height + binding.seekBar.height,
        )
        if (over == timeOverPicture) return
        timeOverPicture = over
        val pad = if (over) WatchUi.dp(this, 3f) else 0
        for (label in listOf(binding.timeCurrent, binding.timeTotal)) {
            val elapsed = label === binding.timeCurrent
            label.setBackgroundResource(if (over) R.drawable.bg_player_time else 0)
            label.setPadding(pad, 0, pad, 0)
            label.gravity = if (over) Gravity.CENTER else if (elapsed) Gravity.START else Gravity.END
            label.setTextColor(getColor(if (over || elapsed) R.color.text_primary else R.color.text_secondary))
            label.paint.isFakeBoldText = over
        }
    }

    private fun videoViewport(): VideoAspectHelper.Viewport? {
        if (activeKernel == PlayerKernel.IJK) return ijkEngine?.videoViewport(resizeMode)
        val width = binding.playerView.width.toFloat()
        val height = binding.playerView.height.toFloat()
        if (!videoFrameRendered || width <= 0f || height <= 0f || media3Content.width <= 0 || media3Content.height <= 0) {
            return null
        }
        return VideoAspectHelper.Viewport(width, height, media3Content.width.toFloat(), media3Content.height.toFloat())
    }

    @OptIn(UnstableApi::class)
    private fun media3ResizeMode(mode: VideoResizeMode): Int = when (mode) {
        VideoResizeMode.FIT -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        VideoResizeMode.FILL -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        VideoResizeMode.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
    }

    /**
     * 缓冲指示显示控制（单一 loadingBox，避免与 PlayerView 叠圈）：
     * - immediate=true：切集 / 起播 / 跨季等强制立刻显示
     * - immediate=false：播放中缓冲防抖，短暂卡顿不闪字
     * - 文案：起播「加载中…」/ 中途「网络较慢…」/ 久卡「即将切线…」
     */
    private fun setLoadingIndicator(
        visible: Boolean,
        immediate: Boolean,
        phaseOverride: PlayerLoadingPolicy.Phase? = null,
    ) {
        loadingShowJob?.cancel()
        loadingShowJob = null
        if (!visible) {
            loadingWanted = false
            if (!isActivelyPlaying()) appContainer.prioritizeVideo(playbackToken, false)
            loadingProlonged = false
            loadingPhaseOverride = null
            loadingProlongedJob?.cancel()
            loadingProlongedJob = null
            binding.loadingBox.visibility = View.GONE
            return
        }
        loadingWanted = true
        if (playerForeground) appContainer.prioritizeVideo(playbackToken, true)
        // null = 按首帧/久卡自动推导；显式相位（如跨季）写入覆盖
        loadingPhaseOverride = phaseOverride
        if (phaseOverride != null) {
            loadingProlonged = false
        }
        applyLoadingText()
        ensureProlongedHintScheduled()
        val alreadyVisible = binding.loadingBox.visibility == View.VISIBLE
        if (immediate || alreadyVisible) {
            binding.loadingBox.visibility = View.VISIBLE
            return
        }
        loadingShowJob = lifecycleScope.launch {
            delay(PlayerLoadingPolicy.INDICATOR_DELAY_MS)
            if (loadingWanted) {
                applyLoadingText()
                binding.loadingBox.visibility = View.VISIBLE
            }
        }
    }

    /** Keep short, actionable failures visible until retry, even after a system toast would disappear. */
    private fun showPlaybackRetry(
        message: String,
        status: Int? = null,
        @StringRes cause: Int? = null,
    ) {
        val label = when (status) {
            429 -> R.string.player_retry_rate
            404, 410 -> R.string.player_retry_expired
            408, 504 -> R.string.player_retry_timeout
            in 500..599 -> R.string.player_retry_busy
            null -> cause
            else -> null
        }
        setLoadingIndicator(visible = false, immediate = true)
        binding.retryButton.apply {
            text = if (label == null) getString(R.string.retry) else buildSpannedString {
                append(getString(label)).append('\n')
                val wait = label == R.string.player_retry_rate || label == R.string.player_retry_busy
                color(getColor(R.color.accent)) {
                    bold { append(getString(if (wait) R.string.player_retry_wait else R.string.retry)) }
                }
            }
            visibility = View.VISIBLE
        }
        if (!locked) showControls(autoHide = false)
        // Detailed quality/codec messages still need more room than the chip.
        if (playerForeground && (locked || label == null)) {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    @StringRes
    private fun networkRetryReason(): Int =
        if (isNetworkOffline()) R.string.watch_no_network else R.string.player_retry_network

    private fun resolveLoadingPhase(): PlayerLoadingPolicy.Phase {
        loadingPhaseOverride?.let { return it }
        return PlayerLoadingPolicy.phase(
            firstFrameRendered = videoFrameRendered,
            bufferingElapsedMs = if (loadingProlonged) {
                PlayerLoadingPolicy.PROLONGED_HINT_MS
            } else {
                0L
            },
        )
    }

    private fun applyLoadingText() {
        val res = when (resolveLoadingPhase()) {
            PlayerLoadingPolicy.Phase.INITIAL -> R.string.loading
            PlayerLoadingPolicy.Phase.REBUFFER -> R.string.player_buffering
            PlayerLoadingPolicy.Phase.REBUFFER_PROLONGED ->
                R.string.player_buffering_failover_hint
            PlayerLoadingPolicy.Phase.NEXT_SEASON -> R.string.next_season_loading
        }
        binding.loadingText.setText(res)
    }

    /** 首帧后持续缓冲达阈值 → 静默改文案，提示可能自动切线。 */
    private fun ensureProlongedHintScheduled() {
        if (loadingPhaseOverride == PlayerLoadingPolicy.Phase.NEXT_SEASON) return
        if (!videoFrameRendered) return
        if (loadingProlonged) return
        if (loadingProlongedJob?.isActive == true) return
        loadingProlongedJob = lifecycleScope.launch {
            delay(PlayerLoadingPolicy.PROLONGED_HINT_MS)
            if (!loadingWanted || !videoFrameRendered) return@launch
            if (loadingPhaseOverride != null) return@launch
            loadingProlonged = true
            applyLoadingText()
        }
    }

    private fun applyQuality(height: Int) {
        val normalized = SettingsStore.normalizeQuality(height)
        // 同档再点：直接重载，不重复弹窗
        if (normalized != currentQuality &&
            WatchDecodePolicy.needsAboveCapConfirm(this, normalized)
        ) {
            confirmWatchAction(
                R.string.quality_above_cap_title,
                getString(R.string.quality_above_cap_message, WatchDecodePolicy.FRAGILE_DEFAULT_MAX_QUALITY, normalized),
                R.string.quality_above_cap_continue,
                R.string.quality_above_cap_cancel,
                onCancel = ::refreshQualityUi,
            ) {
                PlayerDiagLog.i(
                    "quality above-cap confirmed user=${normalized}p " +
                        "defaultCap=${WatchDecodePolicy.FRAGILE_DEFAULT_MAX_QUALITY}p",
                )
                commitQuality(normalized)
            }
            return
        }
        commitQuality(normalized)
    }

    /** 写入清晰度并重载；fragile 高于默认档须先经 [applyQuality] 知情确认。 */
    private fun commitQuality(height: Int) {
        lifecycleScope.launch {
            settings.setMaxQuality(height)
            currentQuality = SettingsStore.normalizeQuality(height)
            // 用户改清晰度：尊重新上限，清空本集失败档（不永久写入更低档）并恢复设备默认内核
            episodeInformedMaxQuality = null
            resetDecodePolicyForDevice()
            resetStreamFailoverSession()
            refreshQualityUi()
            closeSheets()
            startPositionMs = activePosition()
            loadCurrent(LoadOrigin.MANUAL)
        }
    }

    private fun refreshQualityUi() {
        // 按钮 + 芯片都跟实播清晰度；设置上限仍由 currentQuality / DataStore 表示
        val playingLabel = if (decodedVideoQuality > 0) {
            val label = "${decodedVideoQuality}p"
            if (!playingFromCache && episodeInformedMaxQuality != null && decodedVideoQuality > currentQuality &&
                decodedVideoQuality <= PlaybackQualityConsent.MAX_FALLBACK_QUALITY
            ) {
                CacheQualityLabel.withEpisodeNote(label, episodeQualityNote())
            } else {
                label
            }
        } else {
            activeStreamInfo?.quality?.trim()?.takeIf { it.isNotEmpty() && !playingFromCache }
        }
        binding.qualityButton.text = playingLabel ?: if (playingFromCache) {
            getString(R.string.cache_ready)
        } else {
            "${currentQuality}p"
        }
        val playingQuality = playingLabel?.let(CacheQualityLabel::heightOrZero)?.takeIf { it > 0 }
        val selectedChip = playingQuality ?: currentQuality
        // 官方按 definition 有档才展示；无档才隐藏（含当前源 bytevc2 DROP 但仍声明的档）
        val visible = QualitySheetOptions.visibleOptions(
            offeredQualities = ladderOfferedQualities,
            playableQualities = ladderRenditions.map { it.quality },
        )
        val chips = listOf(
            360 to binding.quality360,
            480 to binding.quality480,
            540 to binding.quality540,
            720 to binding.quality720,
            1080 to binding.quality1080,
        )
        for ((q, view) in chips) {
            view.visibility = if (q in visible) View.VISIBLE else View.GONE
            view.isSelected = selectedChip == q
        }
        val row1Visible = visible.any { it == 360 || it == 480 || it == 540 }
        val row2Visible = visible.any { it == 720 || it == 1080 }
        binding.qualityRow1.visibility = if (row1Visible) View.VISIBLE else View.GONE
        binding.qualityRow2.visibility = if (row2Visible) View.VISIBLE else View.GONE
    }

    private suspend fun confirmSeriesHighQuality(target: Int): Boolean {
        pauseActive()
        setLoadingIndicator(visible = false, immediate = true)
        binding.retryButton.visibility = View.VISIBLE
        return awaitWatchApproval(
            R.string.quality_above_cap_title,
            getString(R.string.quality_only_over_cap_message, target, PlaybackQualityConsent.MAX_FALLBACK_QUALITY),
            R.string.quality_series_allow, R.string.quality_series_decline,
        )
    }

    private fun episodeQualityNote(): CacheQualityLabel.EpisodeNote =
        CacheQualityLabel.EpisodeNote.forDevice(
            fragileSoc = WatchDecodePolicy.isFragileSoc(),
            watchLike = WatchDecodePolicy.isWatchLike(this),
        )

    private fun updateDecodedVideoQuality(width: Int, height: Int, token: Int) {
        val rawShortSide = minOf(width, height)
        if (rawShortSide <= 0 || token != playGeneration) return
        val quality = SettingsStore.canonicalDecodedQuality(rawShortSide)
        decodedVideoQuality = quality
        if (videoFrameRendered) rememberRenderedHevc()
        refreshQualityUi()

        val stream = activeStreamInfo ?: return
        if (playingFromCache || quality <= resolveEffectiveMaxQuality()) return
        pauseActive()
        // Defer release until the decoder has returned from its size callback.
        binding.root.post {
            if (token != playGeneration || activeStreamInfo !== stream) return@post
            val allowed = resolveEffectiveMaxQuality()
            if (quality <= allowed) return@post
            val key = activeStreamKey ?: StreamFailover.key(stream.quality, stream.codec, stream.url)
            failedStreamKeys.add(key)
            val position = activePosition()
            if (position > 0) startPositionMs = position
            PlayerDiagLog.w("refuse decoded quality reported=${stream.quality} actual=${quality}p cap=${allowed}p")
            val canUseAnotherRendition = playerForeground &&
                playbackFailoverAttempts < StreamFailover.MAX_ATTEMPTS &&
                ladderEpisodeId == episodeIds.getOrNull(episodeIndex) &&
                StreamFailover.hasCandidate(
                    renditions = ladderRenditions,
                    maxQuality = allowed,
                    excludeKeys = failedStreamKeys,
                    avcOnly = forceAvcOnly,
                    allowAboveCap = false,
                )
            releasePlayer(save = false)
            activeStreamInfo = null
            syncPlaybackPower()
            if (canUseAnotherRendition) {
                playbackFailoverAttempts++
                loadCurrent(LoadOrigin.AUTO_RECOVERY)
            } else {
                refreshQualityUi()
                setLoadingIndicator(visible = false, immediate = true)
                binding.retryButton.visibility = View.VISIBLE
                if (!locked) showControls(autoHide = false)
                Toast.makeText(
                    this,
                    getString(R.string.quality_decoded_above_cap, quality, allowed),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /**
     * 本集知情越级实播标签：高于用户设置上限时加括号备注；
     * fragile/手表 →「（硬扛）」；手机/车机等高端 →「（临时）」；不用静默「（兼容）」。
     */
    private fun labelEpisodeInformedStream(
        stream: StreamInfo,
        settingsCap: Int,
    ): StreamInfo {
        if (episodeInformedMaxQuality == null) return stream
        val playing = CacheQualityLabel.heightOrZero(stream.quality)
        if (playing <= 0 || playing <= settingsCap) return stream
        val labeled = CacheQualityLabel.withEpisodeNote(stream.quality, episodeQualityNote())
        return if (labeled == stream.quality) stream else stream.copy(quality = labeled)
    }

    private fun refreshSpeedUi() {
        currentSpeed = SettingsStore.normalizeSpeed(currentSpeed)
        val label = SettingsStore.formatSpeed(currentSpeed)
        binding.speedButton.text = label
        binding.speedButton.contentDescription = getString(R.string.settings_speed_active, label)
        binding.speedCurrentValue.text = label
        binding.speedLabel.text = label
        speedOptions.highlight(currentSpeed)
    }

    private fun applySpeed(speed: Float) {
        endSpeedBoost()
        speedUsage?.interrupt()
        currentSpeed = SettingsStore.normalizeSpeed(speed)
        refreshSpeedUi()
        setActiveSpeed(currentSpeed)
        closeSheets()
        scheduleHideControls()
        val selected = currentSpeed
        lifecycleScope.launch {
            try {
                withContext(NonCancellable) { settings.setPlaybackSpeed(selected) }
            } catch (_: IOException) {
                Toast.makeText(this@PlayerActivity, R.string.settings_speed_save_error, Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** 双击画面：播/停；不进入锁定态逻辑。 */
    private fun togglePlayPauseGesture() {
        if (!hasActiveEngine()) return
        endSpeedBoost()
        if (isActivelyPlaying()) {
            pauseActive()
            saveProgress(force = true)
            showGestureHint(getString(R.string.gesture_paused))
        } else {
            playActive()
            showGestureHint(getString(R.string.gesture_playing))
        }
        updatePlayPause()
        scheduleHideControls()
    }

    /** 长按临时加速：低于 2.0x 升至 2.0x，2.0x 时升至 3.0x，3.0x 时不降速；松手恢复 [currentSpeed]。 */
    private fun startSpeedBoost() {
        if (locked || !isActivelyPlaying()) return
        val target = PlayerSpeedBoostPolicy.boostTarget(currentSpeed)
        if (target <= currentSpeed + 0.01f) return
        speedUsage?.interrupt()
        cancelTap()
        gestureMode = GestureMode.BOOST
        activeBoostSpeed = target
        hideControls()
        setActiveSpeed(target)
        val label = SettingsStore.formatSpeed(target)
        binding.speedButton.text = label
        showGestureHint(getString(R.string.speed_boost_hint, label), autoHide = false)
    }

    private fun endSpeedBoost() {
        if (gestureMode != GestureMode.BOOST) return
        gestureMode = GestureMode.NONE
        activeBoostSpeed = currentSpeed
        setActiveSpeed(currentSpeed)
        refreshSpeedUi()
        hideGestureHint()
    }

    private fun playbackEpisodes(): List<Episode> = episodeIds.indices.map { i ->
        val number = episodeNumbers.getOrNull(i) ?: (i + 1)
        Episode(
            id = episodeIds[i],
            number = number,
            title = "第 ${number} 集",
            seriesId = seriesId,
            seriesTitle = seriesTitle,
            cover = cover,
        )
    }

    private fun openCast() {
        closeSheets()
        val network = DlnaNetwork.current(this)
        if (network == null) {
            WatchPanel(this, getText(R.string.cast_title)).apply {
                message(getText(R.string.cast_no_wifi))
                confirm(getText(R.string.cast_retry)) { openCast() }
                show()
            }
            return
        }
        if (!hasActiveEngine() || !videoFrameRendered || playJob?.isActive == true ||
            episodeIndex !in episodeIds.indices || binding.retryButton.isShown
        ) {
            Toast.makeText(this, R.string.cast_wait_playing, Toast.LENGTH_SHORT).show()
            return
        }
        val wasPlaying = isActivelyPlaying()
        val initial = CastProgress(episodeIndex, effectivePositionMs(), activeDuration())
        saveProgress(force = true)
        pauseActive()
        nextEpisode.clear()
        updatePlayPause()
        val queue = CastQueue(
            appContainer, playbackEpisodes(), source, offlineOnly, initial, sleepTimer,
            network.mediaClient(mediaHttp), activeStreamInfo?.takeUnless { playingFromCache },
        )
        createCastPanel(queue, wasPlaying).search(network)
    }

    private fun applyCastSeason(queue: CastQueue, index: Int): Int {
        val current = queue.episodes[index]
        val section = checkNotNull(queue.sectionAt(index))
        seriesId = current.seriesId
        seriesTitle = current.seriesTitle
        seriesTotal = if (queue.offlineOnly) 0 else section.season.episodes.size
        cover = current.cover
        source = section.season.source
        offlineOnly = queue.offlineOnly
        episodeIds = section.season.episodes.map { it.id }
        episodeNumbers = section.season.episodes.map { it.number }
        sleepTimer = queue.sleepTimer
        return section.localIndex(index)
    }

    private fun restoreCast(playback: CastPlayback) {
        val queue = playback.queue
        val state = playback.state.value.progress ?: queue.initial
        episodeIndex = applyCastSeason(queue, state.index)
        if (offlineOnly) binding.commentsButton.visibility = View.GONE
        applyDanmakuPreferences()
        refreshEpisodePicker()
        bindEpisodeWheel()
        createCastPanel(queue, wasPlaying = false).attach(playback)
    }

    private fun createCastPanel(queue: CastQueue, wasPlaying: Boolean): CastPanel =
        CastPanel(
            this, queue, initiallyPlaying = wasPlaying,
            onConnected = {
                playGeneration++
                reloadOnStart = false
                releasePlayer(save = false)
                danmakuSession?.stopFetching()
                syncPlaybackPower()
            },
            onExit = { resume ->
                val state = casting?.progress
                casting = null
                if (!isFinishing && !isDestroyed) {
                    when {
                        state == null && hasActiveEngine() -> {
                            if (resume && playerForeground) playActive()
                            updatePlayPause()
                        }
                        state != null && resume && playerForeground -> {
                            intent.removeExtra(CastPlaybackService.EXTRA_SESSION)
                            val localIndex = if (queue.episodes.getOrNull(state.index)?.seriesId != seriesId) {
                                applyCastSeason(queue, state.index).also { episodeIndex = it }
                            } else queue.sectionAt(state.index)?.localIndex(state.index) ?: state.index
                            switchEpisode(localIndex, state.position)
                        }
                        else -> finish()
                    }
                }
            },
        ).also { casting = it }

    private fun refreshEpisodePicker() {
        if (binding.moreSheet.visibility == View.VISIBLE) favoriteButton.bind(favoriteSeries())
        val episodes = playbackEpisodes()
        val currentEpisode = episodes.getOrNull(episodeIndex)
        episodeAdapter.submit(episodes, currentEpisode?.id, gridMode = compactPlayerControls || rectangularPlayerControls)
        val listPosition = episodeIndex + 1
        binding.episodesSheetTitle.text = when {
            currentEpisode == null -> getString(R.string.episodes)
            currentEpisode.number == listPosition ->
                getString(R.string.episode_picker_progress, listPosition, episodes.size)
            else -> getString(
                R.string.episode_picker_source_progress,
                currentEpisode.number,
                listPosition,
                episodes.size,
            )
        }
    }

    private fun switchEpisode(
        index: Int,
        resumeAtMs: Long = 0L,
        origin: LoadOrigin = LoadOrigin.MANUAL,
    ) {
        if (index !in episodeIds.indices) return
        saveProgress(force = true)
        // The previous engine can still finish while the next URL is being fetched.
        releasePlayer(save = false)
        resetSeekUi()
        syncPlaybackPower()
        seasonGeneration++
        seasonJob?.cancel()
        episodeIndex = index
        startPositionMs = resumeAtMs.coerceAtLeast(0L)
        seasonPrepared = false
        nextSeasonWork = null
        binding.seasonBanner.visibility = View.GONE
        // 切集重置回退/切流状态，但保留设备默认软解偏好
        resetPlaybackRecoveryState()
        resetDanmakuForEpisode()
        // 切集丢弃评论短缓存与列表态；关 sheet 时保留当前页以免闪烁
        val previousEpisode = commentsEpisodeId
        if (!previousEpisode.isNullOrBlank()) {
            repo.clearEpisodeCommentsFor(seriesId, previousEpisode)
        }
        resetCommentsState(episodeIds.getOrNull(index).orEmpty())
        if (binding.discussion.root.visibility == View.VISIBLE) {
            loadComments(append = false)
        }
        refreshEpisodePicker()
        updatePlayPause()
        loadCurrent(origin)
    }

    private fun resetPlaybackRecoveryState() {
        resetDecodePolicyForDevice()
        resetStreamFailoverSession()
        // 切集：丢弃本集知情越级，下一集回用户设置上限
        episodeInformedMaxQuality = null
    }

    private fun resetStreamFailoverSession() {
        ladderRenditions = emptyList()
        ladderOfferedQualities = emptyList()
        ladderEpisodeId = null
        failedStreamKeys.clear()
        playbackFailoverAttempts = 0
        cdnBackupAttempts = 0
        activeStreamKey = null
        activeStreamInfo = null
        decodedVideoQuality = 0
        stallWatchJob?.cancel()
        stallWatchJob = null
        sessionSoftQualityCap = null
        softLagStepDownDone = false
        softPlayStartedAtElapsedMs = 0L
    }

    /** 用户设置 ∩ 会话软解降档 ∪ 本集知情越级（不写设置）。 */
    private fun resolveEffectiveMaxQuality(userMax: Int = currentQuality): Int {
        val device = WatchDecodePolicy.effectiveMaxQuality(
            context = this,
            userMaxQuality = userMax,
            softDecode = softDecodePreferred,
        )
        return WatchDecodePolicy.playbackMaxQuality(
            userMaxQuality = device,
            episodeInformedMax = episodeInformedMaxQuality,
            sessionSoftCap = sessionSoftQualityCap,
        )
    }

    /** fragileSoc+软解+cap≤480：禁止越级选更高 rung 软解。 */
    private fun resolveAllowAboveCap(effectiveMax: Int = resolveEffectiveMaxQuality()): Boolean =
        WatchDecodePolicy.allowAboveCapEscalation(
            softDecode = softDecodePreferred,
            fragileSoc = WatchDecodePolicy.isFragileSoc(),
            effectiveMaxQuality = effectiveMax,
        )

    /**
     * 软解久播后再遇久卡：会话内降到 ≤360p 一次（不改用户设置）。
     * @return true 已发起重载。
     */
    private fun trySoftLagQualityStepDown(positionMs: Long, reason: String): Boolean {
        if (softLagStepDownDone || playingFromCache) return false
        if (!softDecodePreferred || !WatchDecodePolicy.isFragileSoc()) return false
        if (softPlayStartedAtElapsedMs <= 0L) return false
        val played = android.os.SystemClock.elapsedRealtime() - softPlayStartedAtElapsedMs
        if (played < WatchDecodePolicy.SOFT_LAG_STEP_DOWN_AFTER_MS) return false
        val target = WatchDecodePolicy.SOFT_LAG_STEP_DOWN_QUALITY
        val currentEff = resolveEffectiveMaxQuality()
        if (currentEff <= target) return false
        softLagStepDownDone = true
        sessionSoftQualityCap = target
        episodeInformedMaxQuality = null
        PlayerDiagLog.w(
            "softLag step-down[$reason] → ${target}p after ${played}ms soft " +
                "(was effective=${currentEff}p)",
        )
        startPositionMs = positionMs.coerceAtLeast(0L)
        // 允许同档以外的更低档；不清 failed keys，避免立刻回到高温档
        loadCurrent(LoadOrigin.AUTO_RECOVERY)
        return true
    }

    private fun initialPlaybackPlan() =
        if (fallbackToIjk) WatchDecodePolicy.Plan(PlayerKernel.IJK, softFirst = true)
        else WatchDecodePolicy.playbackPlan(this, kernelPreference, decodePathPreference)

    private fun resetDecodePolicyForDevice() {
        val plan = initialPlaybackPlan()
        softDecodePreferred = plan.softFirst
        activeKernel = plan.kernel
        videoCodecMode =
            if (softDecodePreferred) {
                WatchDecodePolicy.VideoCodecMode.SoftwareFirst
            } else {
                WatchDecodePolicy.VideoCodecMode.Default
            }
        // IJK 软解不再永久禁 HEVC；Media3 也不因 Unisoc  alone 永久禁 HEVC
        forceAvcOnly = WatchDecodePolicy.shouldForceAvcOnlyInitially(activeKernel)
        blackScreenRecoveryStage = 0
    }

    private fun refreshPlayerTitle() {
        if (episodeIndex !in episodeIds.indices) return
        val episodeNumber = episodeNumbers.getOrNull(episodeIndex) ?: (episodeIndex + 1)
        val fullTitle = getString(R.string.playing_now, seriesTitle, episodeNumber)
        val title = binding.playerTitle
        val narrow = rectangularPlayerControls && title.width > 0 && title.width < title.textSize * 6
        val label = if (compactPlayerControls || narrow) {
            val short = getString(R.string.player_episode_short, episodeNumber)
            val compact = getString(R.string.player_episode_compact, episodeNumber)
            when {
                title.width == 0 || title.paint.measureText(compact) <= title.width -> compact
                title.paint.measureText(short) <= title.width -> short
                else -> episodeNumber.toString()
            }
        } else fullTitle
        if (title.text.toString() != label) title.text = label
        title.contentDescription = fullTitle
        title.isSelected = !compactPlayerControls && !narrow
        title.gravity = if (compactPlayerControls || narrow) Gravity.CENTER else Gravity.START or Gravity.CENTER_VERTICAL
    }

    private fun loadCurrent(origin: LoadOrigin = LoadOrigin.INITIAL) {
        val episodeId = episodeIds.getOrNull(episodeIndex) ?: return
        if (isFinishing || isDestroyed) return
        val hasPrefix = nextEpisode.retainFor(seriesId, episodeId)
        if (!playerForeground) {
            // 从历史进入时，分集详情可能在 Home 之后才返回。
            reloadOnStart = true
            return
        }
        reloadOnStart = false
        val requestedSeriesId = seriesId
        val requestedIndex = episodeIndex
        refreshPlayerTitle()
        binding.retryButton.visibility = View.GONE
        binding.retryButton.setText(R.string.retry)
        setLoadingIndicator(visible = true, immediate = !hasPrefix)
        when (PlayerControlsVisibilityPolicy.onEpisodeLoad(origin, locked)) {
            PlayerControlsVisibilityPolicy.Action.SHOW_CONTROLS -> showControls(autoHide = false)
            PlayerControlsVisibilityPolicy.Action.KEEP_CURRENT -> if (controlsVisible) hideControlsJob?.cancel()
        }

        // 取消上一次取流，避免快速切集时旧结果覆盖当前集
        playJob?.cancel()
        firstFrameWatchJob?.cancel()
        // 与取流/起播并行预拉首窗弹幕（或加载离线弹幕），避免开场滞后
        if (danmakuActive()) {
            ensureDanmakuEpisodeBound()
            tickOnlineDanmakuIfNeeded(startPositionMs.coerceAtLeast(0L))
        }
        val token = ++playGeneration
        PlayerDiagLog.beginLookup()
        playJob = lifecycleScope.launch {
            // 优先本地缓存：弱网 / 无网可播；Wi‑Fi 限制不拦缓存命中
            val cachedFile = runCatching {
                videoCache.resolvePlayFile(requestedSeriesId, episodeId)
            }.getOrNull()
            if (cachedFile != null) {
                if (token != playGeneration) return@launch
                val cachedEntry = videoCache.findReady(requestedSeriesId, episodeId)
                if (token != playGeneration) return@launch
                val codec = cachedEntry?.codec.orEmpty()
                val canPlay = !CodecLabels.isByteVc2(codec) || withContext(Dispatchers.IO) {
                    deviceByteVc2Policy.supportsCache(CacheQualityLabel.heightOrZero(cachedEntry?.quality.orEmpty()))
                }
                if (token != playGeneration) return@launch
                if (!canPlay) {
                    PlayerDiagLog.w("unsupported cached ByteVC2 quality=${cachedEntry?.quality} offline=$offlineOnly")
                    if (offlineOnly) {
                        Toast.makeText(this@PlayerActivity, R.string.cache_codec_unsupported, Toast.LENGTH_LONG).show()
                        finish()
                        return@launch
                    }
                    // Normal playback may still find a compatible stream after the Wi-Fi check below.
                } else {
                    PlayerDiagLog.i("play from cache codec=${codec.ifBlank { "?" }}")
                    nextEpisode.clear()
                    setPlayingFromCache(true)
                    playCachedFile(cachedFile, codec, cachedEntry?.quality.orEmpty(), startPositionMs, token)
                    return@launch
                }
            }

            if (offlineOnly) {
                if (token != playGeneration) return@launch
                nextEpisode.clear()
                PlayerDiagLog.e("offline cache missing")
                Toast.makeText(this@PlayerActivity, R.string.offline_entry_missing, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }

            if (settings.wifiOnlyNow() && !isWifi()) {
                if (token != playGeneration) return@launch
                nextEpisode.clear()
                showPlaybackRetry(getString(R.string.error_wifi_only), cause = R.string.wifi_only)
                return@launch
            }
            var selectedStreamForRecovery: StreamInfo? = null
            var prepared: NextEpisodePreloader.Prepared? = null
            try {
                setPlayingFromCache(false)
                val userMax = settings.maxQualityNow()
                currentQuality = userMax
                val effectiveMax = resolveEffectiveMaxQuality(userMax)
                val allowAboveCap = resolveAllowAboveCap(effectiveMax)
                if (token != playGeneration) return@launch
                refreshQualityUi()
                if (effectiveMax < userMax) {
                    PlayerDiagLog.i(
                        "quality clamp soft=$softDecodePreferred " +
                            "user=${userMax}p → effective=${effectiveMax}p " +
                            "sessionCap=${sessionSoftQualityCap}",
                    )
                }
                if (!allowAboveCap) {
                    PlayerDiagLog.i(
                        "stream policy refuseAboveCap soft=$softDecodePreferred " +
                            "fragileSoc=${WatchDecodePolicy.isFragileSoc()} cap=${effectiveMax}p",
                    )
                }
                if (nextEpisode.hasAttempt && playbackFailoverAttempts == 0 && failedStreamKeys.isEmpty() &&
                    preloadNetwork == currentPreloadNetwork() && preloadPolicy.decide(preloadNetwork) == Decision.LOAD
                ) {
                    prepared = nextEpisode.take(
                        NextEpisodePreloader.Target(requestedSeriesId, episodeId, effectiveMax, forceAvcOnly),
                    )
                } else nextEpisode.clear()
                val selection = prepared?.selection ?: selectPlayableStreamWithConsent(
                    seriesId = requestedSeriesId,
                    episodeId = episodeId,
                    effectiveMax = effectiveMax,
                    allowAboveCap = allowAboveCap,
                    token = token,
                )
                if (token != playGeneration) return@launch
                if (!playerForeground) return@launch
                if (seriesId != requestedSeriesId || episodeIndex != requestedIndex) return@launch
                if (episodeIds.getOrNull(episodeIndex) != episodeId) return@launch
                ladderRenditions = selection.renditions
                if (selection.offeredQualities.isNotEmpty()) {
                    ladderOfferedQualities = selection.offeredQualities
                } else if (ladderOfferedQualities.isEmpty()) {
                    ladderOfferedQualities = selection.renditions.map { it.quality }.filter { it > 0 }
                }
                ladderEpisodeId = episodeId
                var selectedKey = selection.selectedKey
                var selectedStream = selection.stream
                val matchedRendition = ladderRenditions.firstOrNull {
                    it.url == selectedStream.url && StreamFailover.key(it) == selectedKey
                }
                if (matchedRendition != null) {
                    val preferred = StreamFailover.preferHealthyMirror(
                        rendition = matchedRendition,
                        isHostDegraded = StreamFailover.cdnHostCooldown::isDegraded,
                    )
                    if (preferred !== matchedRendition && preferred.url != matchedRendition.url) {
                        ladderRenditions = ladderRenditions.map {
                            if (it === matchedRendition) preferred else it
                        }
                        selectedKey = StreamFailover.key(preferred)
                        selectedStream = selectedStream.copy(
                            url = preferred.url,
                            isCdnBackup = preferred.isCdnBackup,
                        )
                        PlayerDiagLog.i(
                            "cdn cooldown prefer healthy mirror quality=${preferred.quality}p",
                        )
                    }
                }
                activeStreamKey = selectedKey
                // 本集知情硬扛：顶栏须带括号备注（如 1080p（硬扛）），勿裸 1080p
                val stream = labelEpisodeInformedStream(selectedStream, settingsCap = userMax)
                selectedStreamForRecovery = stream
                // avcOnly 会话：拒绝把 HEVC/bytevc1 交给播放器（选流层已硬拦，此处再防）
                if (forceAvcOnly && CodecLabels.isHevc(stream.codec)) {
                    PlayerDiagLog.e(
                        "refuse start: avcOnly=true but codec=${stream.codec} q=${stream.quality}",
                    )
                    throw IllegalStateException(
                        "本机仅支持 AVC，当前源为 ${stream.codec.ifBlank { "HEVC" }}",
                    )
                }
                // ByteVC2 uses the measured native Media3 renderer; do not hand it to IJK.
                if (CodecLabels.isByteVc2(stream.codec)) {
                    activeKernel = PlayerKernel.MEDIA3
                }
                when {
                    stream.isPreview -> {
                        binding.playerNotice.setText(R.string.play_preview_notice)
                        binding.playerNotice.visibility = View.VISIBLE
                        if (!locked && !controlsVisible) showControls(autoHide = true)
                        refreshQualityUi()
                    }
                    else -> {
                        binding.playerNotice.visibility = View.GONE
                        refreshQualityUi()
                    }
                }
                PlayerDiagLog.markPlayStart(
                    codec = stream.codec.ifBlank { "?" },
                    quality = stream.quality,
                    mode = "kernel=$activeKernel soft=$softDecodePreferred " +
                        "media3=$videoCodecMode avcOnly=$forceAvcOnly " +
                        "failover=$playbackFailoverAttempts",
                )
                PlayerDiagLog.i(
                    "selected codec_id=${stream.codec.ifBlank { "?" }} " +
                        "isAvc=${CodecLabels.isAvc(stream.codec)} isHevc=${CodecLabels.isHevc(stream.codec)}",
                )
                playStream(stream, startPositionMs, prepared)
            } catch (e: Exception) {
                if (token != playGeneration) return@launch
                if (e is CancellationException) throw e
                if (!isActive) return@launch
                val sourceFailure = e as? PlaybackSourceException
                val status = mediaHttpStatus(e)
                PlayerDiagLog.e(
                    "fetchStream/play failed type=${e.javaClass.simpleName} " +
                        "reason=${sourceFailure?.reason ?: mediaFailureTag(e)} status=${sourceFailure?.upstreamCode ?: status}",
                )
                if (e is NoPlayableRenditionException &&
                    e.renditions.isNotEmpty()
                ) {
                    ladderRenditions = e.renditions
                    if (e.offeredQualities.isNotEmpty()) {
                        ladderOfferedQualities = e.offeredQualities
                    }
                    ladderEpisodeId = episodeId
                    // 勿继续展示上一集的越级标签；失败时按钮回落到用户上限
                    if (selectedStreamForRecovery == null) {
                        activeStreamInfo = null
                    }
                    refreshQualityUi()
                }
                // 上限内无可用档时，换解码器无法补回缺失的低清片源。
                if (e !is NoPlayableRenditionException || resolveAllowAboveCap()) {
                    // Source lookup failures cannot be fixed by changing decoder; only retry a selected
                    // stream or reselect from a verified ladder for this episode.
                    val failedLadder =
                        e is NoPlayableRenditionException && e.renditions.isNotEmpty() &&
                            ladderEpisodeId == episodeId && ladderRenditions.isNotEmpty()
                    val recoverableStream = selectedStreamForRecovery
                    val recoveryTarget = recoverableStream
                        ?: if (failedLadder) StreamInfo(url = "", quality = "", codec = "") else null
                    if (recoveryTarget != null &&
                        tryPlaybackFailover(
                            recoveryTarget,
                            startPositionMs,
                            reason = "fetch_or_select_failed",
                            trySameQualityBackup = recoverableStream != null &&
                                (isMediaReadFailure(e) || status == 403),
                            httpStatus = status,
                        )
                    ) {
                        return@launch
                    }
                }
                val cause = when (e) {
                    is EmptyPlaybackResponseException -> R.string.player_retry_empty
                    is InterruptedIOException, is SocketException, is UnknownHostException -> networkRetryReason()
                    else -> null
                }
                showPlaybackRetry(
                    message = when (e) {
                        is EmptyPlaybackResponseException -> getString(R.string.error_playback_empty)
                        is NoPlayableRenditionException ->
                            e.message?.takeIf { it.isNotBlank() }
                                ?: getString(
                                    R.string.error_no_playable_under_cap,
                                    resolveEffectiveMaxQuality(),
                                )
                        is InterruptedIOException, is SocketException, is UnknownHostException -> getString(
                            if (cause == R.string.watch_no_network) R.string.watch_no_network else R.string.error_network,
                        )
                        else -> e.message ?: getString(R.string.error_no_play_url)
                    },
                    status = status,
                    cause = cause,
                )
            } finally {
                prepared?.close()
            }
        }
    }

    private suspend fun selectPlayableStreamWithConsent(
        seriesId: String,
        episodeId: String,
        effectiveMax: Int,
        allowAboveCap: Boolean,
        token: Int,
    ): StreamSelection {
        try {
            return selectPlayableStream(seriesId, episodeId, effectiveMax, allowAboveCap)
        } catch (failure: NoPlayableRenditionException) {
            if (sessionSoftQualityCap != null || episodeInformedMaxQuality != null) throw failure
            val target = PlaybackQualityConsent.lowestFallback(
                renditions = failure.renditions,
                cap = effectiveMax,
                avcOnly = forceAvcOnly,
                excluded = failedStreamKeys,
            ) ?: throw failure
            if (!playerForeground || token != playGeneration) throw CancellationException()
            val consent = settings.playbackQualityConsent
            val allowed = consent.choice(seriesId) ?: confirmSeriesHighQuality(target).also {
                if (!playerForeground || token != playGeneration) throw CancellationException()
                consent.remember(seriesId, it)
            }
            if (!allowed) throw failure

            val selection = repo.selectFromLadder(
                renditions = failure.renditions,
                maxHeight = target,
                preferAvc = true,
                avcOnly = forceAvcOnly,
                excludeKeys = failedStreamKeys,
                allowAboveCap = false,
                offeredQualities = failure.offeredQualities,
            )
            val quality = CacheQualityLabel.heightOrZero(selection.stream.quality)
            if (quality !in 1..target) throw failure
            episodeInformedMaxQuality = target
            binding.retryButton.visibility = View.GONE
            setLoadingIndicator(visible = true, immediate = true)
            PlayerDiagLog.i("quality fallback cap=${effectiveMax}p target=${target}p actual=${quality}p")
            return selection
        }
    }

    /**
     * 本地阶梯优先；soft/fragile 拒绝越级且本梯无 ≤cap 可播档时，清空缓存并重拉一次。
     */
    private suspend fun selectPlayableStream(
        seriesId: String,
        episodeId: String,
        effectiveMax: Int,
        allowAboveCap: Boolean,
    ): StreamSelection {
        val cached =
            ladderEpisodeId == episodeId && ladderRenditions.isNotEmpty()
        if (cached) {
            try {
                return repo.selectFromLadder(
                    renditions = ladderRenditions,
                    maxHeight = effectiveMax,
                    preferAvc = true,
                    avcOnly = forceAvcOnly,
                    excludeKeys = failedStreamKeys,
                    allowAboveCap = allowAboveCap,
                    offeredQualities = ladderOfferedQualities,
                )
            } catch (e: NoPlayableRenditionException) {
                if (allowAboveCap) throw e
                PlayerDiagLog.w(
                    "cached ladder in-cap empty under cap=${effectiveMax}p; clear & re-fetch",
                )
                ladderRenditions = emptyList()
                ladderEpisodeId = null
            }
        }
        return repo.streamSelection(
            seriesId = seriesId,
            episodeId = episodeId,
            preferAvc = true,
            avcOnly = forceAvcOnly,
            maxHeight = effectiveMax,
            excludeKeys = failedStreamKeys,
            allowAboveCap = allowAboveCap,
            allowByteVc2 = true,
            hevcSearch = hevcFrames.search(
                decodePath(), effectiveMax,
                recovering = forceAvcOnly || playbackFailoverAttempts > 0 || failedStreamKeys.isNotEmpty(),
                automaticWatch = automaticWatch,
            ),
        )
    }

    @OptIn(UnstableApi::class)
    private suspend fun playStream(stream: StreamInfo, positionMs: Long, prepared: NextEpisodePreloader.Prepared?) {
        val token = playGeneration
        if (!playerForeground || token != playGeneration) return
        releasePlayer(save = false)
        videoFrameRendered = false
        stallPaused = false
        firstFrameWatchJob?.cancel()
        stallWatchJob?.cancel()
        activeStreamInfo = stream
        if (activeStreamKey.isNullOrBlank()) {
            activeStreamKey = StreamFailover.key(stream.quality, stream.codec, stream.url)
        }
        refreshQualityUi()
        val warm = prepared?.takeVideo(stream)
        if (prepared != null) PlayerDiagLog.i("next episode hit prefix=${warm?.cachedBytes(0) ?: 0}")
        if (warm != null) {
            // 普通分段已就绪时 prepare 直接返回。大索引只从首段末尾续读。
            prepareRemoteVideo(stream, warm)
            if (token != playGeneration || !playerForeground) {
                warm.close()
                return
            }
        }
        if (activeKernel == PlayerKernel.IJK) {
            playWithIjk(stream, positionMs, token, warm)
        } else {
            playWithMedia3(stream, positionMs, token, warm)
        }
    }

    /** 本地缓存播放态：同步更新顶栏左侧来源图标；切集/回网络时刷新，勿 Toast。 */
    private fun setPlayingFromCache(fromCache: Boolean) {
        playingFromCache = fromCache
        binding.offlinePlayDot.visibility = View.GONE
        statusHud.setLocalCachePlayback(fromCache)
    }

    /** 本地解密文件：IJK / Media3 均走 file URI，不再经过 RemoteVideo。 */
    @OptIn(UnstableApi::class)
    private suspend fun playCachedFile(
        file: File, cachedCodec: String, cachedQuality: String, positionMs: Long, token: Int,
    ) {
        if (!playerForeground || token != playGeneration) return
        val isByteVc2 = CodecLabels.isByteVc2(cachedCodec)
        if (isByteVc2) {
            activeKernel = PlayerKernel.MEDIA3
        }
        val local = StreamInfo(
            url = file.toURI().toString(),
            quality = cachedQuality.ifBlank { getString(R.string.cache_ready) },
            isPreview = false,
            decryptionKey = null,
            codec = cachedCodec,
        )
        releasePlayer(save = false)
        activeStreamInfo = local
        refreshQualityUi()
        videoFrameRendered = false
        stallPaused = false
        firstFrameWatchJob?.cancel()
        binding.playerNotice.visibility = View.GONE
        PlayerDiagLog.markPlayStart(
            codec = cachedCodec.ifBlank { "cache" },
            quality = local.quality,
            mode = "kernel=$activeKernel soft=$softDecodePreferred local=1",
        )
        if (activeKernel == PlayerKernel.IJK) {
            playWithIjk(local, positionMs, token)
        } else {
            playWithMedia3(local, positionMs, token)
        }
        // 静默绿点指示离线/本地缓存；勿每集 Toast「本地缓存播放」
    }

    private fun rememberRenderedHevc() {
        val stream = activeStreamInfo ?: return
        if (playingFromCache || !playerForeground || forceAvcOnly) return
        hevcFrames.recordFrame(decodePath(), stream.codec, decodedVideoQuality, resolveEffectiveMaxQuality())
    }

    private fun noteSlowVideo(stream: StreamInfo) {
        val quality = decodedVideoQuality.takeIf { it > 0 } ?: CacheQualityLabel.heightOrZero(stream.quality)
        if (hevcFrames.recordStutter(decodePath(), stream.codec, quality)) {
            nextEpisode.invalidateSlowHevc(quality)
            PlayerDiagLog.i("HEVC slow at ${quality}p, check AVC for next episode")
        }
    }

    private fun onCurrentFirstFrame() {
        if (videoFrameRendered) return
        videoFrameRendered = true
        updateTimeBackdrop()
        firstFrameWatchJob?.cancel()
        PlayerDiagLog.markFirstFrame()
        rememberRenderedHevc()
        if (softDecodePreferred && softPlayStartedAtElapsedMs <= 0L) {
            softPlayStartedAtElapsedMs = SystemClock.elapsedRealtime()
        }
        if (loadingWanted) {
            applyLoadingText()
            ensureProlongedHintScheduled()
        }
        if (player?.playbackState == Player.STATE_BUFFERING && !audioOutputFailed) {
            activeStreamInfo?.let { watchStall(true, playGeneration, it) }
        }
    }

    private suspend fun playWithIjk(stream: StreamInfo, positionMs: Long, token: Int, warm: RemoteVideo? = null) {
        binding.playerView.visibility = View.GONE
        binding.playerView.player = null
        binding.ijkTexture.visibility = View.VISIBLE
        val remote = warm ?: if (stream.decryptionKey != null || stream.isCdnBackup) {
            prepareRemoteVideo(stream)
        } else {
            null
        }
        if (!playerForeground || token != playGeneration) {
            remote?.close()
            return
        }
        remoteVideo = remote
        lateinit var engine: IjkPlayerEngine
        engine = IjkPlayerEngine(
            context = this,
            textureView = binding.ijkTexture,
            softDecode = softDecodePreferred,
            lightSoftLoad = WatchDecodePolicy.preferLightIjkSoftLoad(this, softDecodePreferred),
            listener = object : IjkPlayerEngine.Listener {
                override fun onPrepared() {
                    if (ijkEngine !== engine || token != playGeneration) return
                    PlayerDiagLog.markVideoDecoder(
                        if (softDecodePreferred) "ijk-ffmpeg-soft" else "ijk-mediacodec",
                    )
                    setLoadingIndicator(visible = false, immediate = true)
                    if (positionMs > 0L) {
                        seekTracker.onSeekRequested(positionMs, activeDuration(), SystemClock.elapsedRealtime())
                    }
                    updatePlayPause()
                    updateSeekUi()
                    syncPlaybackPower()
                    if (PlayerControlsVisibilityPolicy.shouldScheduleAutoHide(locked, controlsVisible)) {
                        scheduleHideControls()
                    }
                    scheduleFirstFrameWatch(token, stream)
                }

                override fun onFirstFrame() {
                    if (ijkEngine !== engine || token != playGeneration) return
                    onCurrentFirstFrame()
                    if (engine.isPlaying()) PlayerDiagLog.markPlaying()
                }

                override fun onSurfaceChanged() = continuity.reset()

                override fun onFramePresented() {
                    if (ijkEngine !== engine || token != playGeneration || !playerForeground) return
                    if (userSeeking || seekTracker.hasPendingSeek()) {
                        continuity.reset()
                        return
                    }
                    ijkPresented++
                    val gap = continuity.frame(SystemClock.elapsedRealtime())
                    if (gap > 0 && engine.isPlaying()) {
                        reduceCompetingWork()
                        val stats = engine.frameStats()
                        PlayerDiagLog.w("frame gapMs=$gap local=$playingFromCache $stats")
                        if (stats != null && stats.videoBufferMs >= 250 && stats.outputFps in 1..15) {
                            noteSlowVideo(stream)
                        }
                    }
                }

                override fun onBuffering(buffering: Boolean) {
                    if (ijkEngine !== engine || token != playGeneration) return
                    if (buffering) speedUsage?.interrupt()
                    watchStall(buffering, token, stream)
                    if (!buffering && danmakuActive()) wakeDanmakuIfNeeded()
                }

                override fun onCompletion() {
                    if (ijkEngine !== engine || token != playGeneration) return
                    saveProgress(force = true)
                    if (sleepTimer.consumeEpisodeCompletionStop()) {
                        triggerSleepTimerPause(markCompleted = true)
                        return
                    }
                    if (episodeIndex < episodeIds.lastIndex) {
                        switchEpisode(episodeIndex + 1, origin = LoadOrigin.AUTO_ADVANCE)
                    } else {
                        markSeekCompleted()
                        finishSeasonOrStop()
                    }
                }

                override fun onError(what: Int, extra: Int, message: String?) {
                    if (ijkEngine !== engine || (token != playGeneration && playJob?.isActive == true)) return
                    PlayerDiagLog.e(message ?: "ijk error")
                    val ioFailure = what == IMediaPlayer.MEDIA_ERROR_IO ||
                        extra == IMediaPlayer.MEDIA_ERROR_IO ||
                        what == IMediaPlayer.MEDIA_ERROR_TIMED_OUT ||
                        extra == IMediaPlayer.MEDIA_ERROR_TIMED_OUT
                    if (tryPlaybackFailover(
                            stream, activePosition(), reason = if (ioFailure) "http_or_io_error" else "ijk_error",
                            trySameQualityBackup = ioFailure && remote != null,
                        )
                    ) return
                    showPlaybackRetry(
                        message ?: "播放失败",
                        status = remote?.upstreamRejection()?.statusCode,
                        cause = if (ioFailure && remote != null) networkRetryReason() else null,
                    )
                }

                override fun onVideoSize(width: Int, height: Int, sarNum: Int, sarDen: Int) {
                    if (ijkEngine !== engine || token != playGeneration) return
                    updateDecodedVideoQuality(width, height, token)
                    PlayerDiagLog.i(
                        "video size ${width}x$height sar=$sarNum:$sarDen mode=$resizeMode zoom=${videoTransform.zoom}",
                    )
                    applyVideoTransform()
                }
            },
        )
        ijkEngine = engine
        engine.setAspect(resizeMode, videoTransform)
        engine.start(stream, remote, positionMs, currentSpeed)
        applyPlayerVolumeGain(playerVolumeGain)
        startProgressLoop()
        updatePlayPause()
        setLoadingIndicator(visible = true, immediate = warm == null)
    }

    private suspend fun prepareRemoteVideo(stream: StreamInfo, staged: RemoteVideo? = null): RemoteVideo {
        val started = SystemClock.elapsedRealtime()
        val remote = (staged ?: RemoteVideo(
            mediaHttp,
            UpstreamStreamInfo(stream.url, stream.decryptionKey, stream.quality, stream.isCdnBackup),
            hasReadyBackup = hasHealthyStandby(stream),
        )).prepareForPlayback()
        PlayerDiagLog.i(
            "video prepare ms=" + (SystemClock.elapsedRealtime() - started) +
                " prefixKiB=" + remote.cachedBytes(0) / 1024 + " preloaded=" + (staged != null),
        )
        return remote
    }

    @OptIn(UnstableApi::class)
    private suspend fun playWithMedia3(stream: StreamInfo, positionMs: Long, token: Int, warm: RemoteVideo? = null) {
        binding.ijkTexture.visibility = View.GONE
        binding.playerView.visibility = View.VISIBLE
        applyVideoTransform()
        val localFile = stream.url.startsWith("file:", ignoreCase = true)
        val watch = WatchDecodePolicy.isWatchLike(this)
        val network = if (watch && !localFile) getSystemService(ConnectivityManager::class.java) else null
        val buffer = PlaybackBuffer.select(watch, localFile, unmeteredWifi(network))
        val loadControl = DefaultLoadControl.Builder().apply {
            setBufferDurationsMs(buffer.minimumMs, buffer.maximumMs, PlaybackBuffer.START_MS, buffer.afterStallMs)
            if (buffer == PlaybackBuffer.WATCH_WIFI) setTargetBufferBytes(PlaybackBuffer.WATCH_TARGET_BYTES)
        }.build()
        if (!localFile) PlayerDiagLog.i("video buffer profile=$buffer")
        val renderersFactory = if (CodecLabels.isByteVc2(stream.codec)) {
            ByteVc2RenderersFactory(this, videoCodecMode)
        } else {
            WatchDecodePolicy.renderersFactory(this, videoCodecMode)
        }
        val isByteVc2 = CodecLabels.isByteVc2(stream.codec)
        val extractorsFactory = if (isByteVc2) {
            Bvc2ExtractorsFactory()
        } else {
            DefaultExtractorsFactory()
        }

        if (isByteVc2) {
            PlayerDiagLog.i(
                "ByteVC2 Media3 source setup key=${stream.decryptionKey != null} " +
                    "backup=${stream.isCdnBackup} local=$localFile extractor=${extractorsFactory.javaClass.simpleName}",
            )
        }
        val exo = if (warm != null || stream.decryptionKey != null || stream.isCdnBackup) {
            val remote = warm ?: prepareRemoteVideo(stream)
            if (!playerForeground || token != playGeneration) {
                remote.close()
                return
            }
            remoteVideo = remote
            ExoPlayer.Builder(this, renderersFactory)
                .setMediaSourceFactory(
                    ProgressiveMediaSource.Factory(
                        { VideoDataSource(remote) { unmeteredWifi(network) } },
                        extractorsFactory,
                    ),
                )
                .setLoadControl(loadControl)
                .build()
        } else if (localFile) {
            // 本地缓存：DefaultDataSource 可读 file://，勿走仅 HTTP 的 DataSource
            if (!playerForeground || token != playGeneration) return
            ExoPlayer.Builder(this, renderersFactory)
                .setMediaSourceFactory(
                    if (isByteVc2) {
                        ProgressiveMediaSource.Factory(
                            DefaultDataSource.Factory(this),
                            extractorsFactory,
                        )
                    } else {
                        DefaultMediaSourceFactory(this)
                    },
                )
                .setLoadControl(loadControl)
                .build()
        } else {
            if (!playerForeground || token != playGeneration) return
            val factory = DefaultHttpDataSource.Factory()
                .setUserAgent(stream.userAgent ?: "HongguoWatch/0.1")
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(8_000)
                .setReadTimeoutMs(12_000)
                .setDefaultRequestProperties(
                    buildMap {
                        if (!stream.referer.isNullOrBlank()) put("Referer", stream.referer)
                    },
                )
            ExoPlayer.Builder(this, renderersFactory)
                .setMediaSourceFactory(
                    if (isByteVc2) {
                        ProgressiveMediaSource.Factory(
                            DefaultDataSource.Factory(this, factory),
                            extractorsFactory,
                        )
                    } else {
                        DefaultMediaSourceFactory(factory)
                    },
                )
                .setLoadControl(loadControl)
                .build()
        }
        if (!playerForeground || token != playGeneration) {
            exo.release()
            remoteVideo?.close()
            remoteVideo = null
            return
        }

        audioOutputFailed = false
        exo.addAnalyticsListener(object : AnalyticsListener {
            private var lastDropLog = 0L

            override fun onAudioSinkError(eventTime: AnalyticsListener.EventTime, audioSinkError: Exception) {
                if (player !== exo || token != playGeneration) return
                audioOutputFailed = true
                PlayerDiagLog.w("Audio output failed type=${audioSinkError.javaClass.simpleName}")
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long,
            ) {
                if (player !== exo || token != playGeneration || !playerForeground || !videoFrameRendered ||
                    userSeeking || seekTracker.hasPendingSeek() || droppedFrames < 5
                ) return
                val now = SystemClock.elapsedRealtime()
                if (lastDropLog != 0L && now - lastDropLog < 10_000L) return
                lastDropLog = now
                PlayerDiagLog.w("video dropped=$droppedFrames durationMs=$elapsedMs local=$playingFromCache")
                if (droppedFrames >= 10 && elapsedMs in 1L..5_000L && exo.totalBufferedDuration >= 250) {
                    reduceCompetingWork()
                    noteSlowVideo(stream)
                }
            }

            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                if (player === exo && token == playGeneration) PlayerDiagLog.markVideoDecoder(decoderName)
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                if (player === exo && token == playGeneration) PlayerDiagLog.markAudioDecoder(decoderName)
            }
        })

        exo.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                if (player !== exo || !isByteVc2) return
                val descriptions = tracks.groups.joinToString("; ") { group ->
                    (0 until group.length).joinToString(",") { index ->
                        val format = group.getTrackFormat(index)
                        "${format.sampleMimeType ?: "?"}/${format.codecs ?: "-"} " +
                            "${format.width}x${format.height} " +
                            "supported=${group.isTrackSupported(index)} selected=${group.isTrackSelected(index)}"
                    }
                }
                PlayerDiagLog.i("ByteVC2 Media3 tracks $descriptions")
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (player !== exo) return
                updatePlayPause()
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        watchStall(buffering = true, token = token, stream = stream)
                    }
                    Player.STATE_IDLE -> Unit
                    else -> {
                        watchStall(buffering = false, token = token, stream = stream)
                    }
                }
                if (playbackState == Player.STATE_READY &&
                    PlayerControlsVisibilityPolicy.shouldScheduleAutoHide(locked, controlsVisible)
                ) {
                    scheduleHideControls()
                }
                if (playbackState == Player.STATE_READY) {
                    updateSeekUi()
                    scheduleFirstFrameWatch(token, stream)
                }
                if (playbackState == Player.STATE_ENDED) {
                    saveProgress(force = true)
                    if (sleepTimer.consumeEpisodeCompletionStop()) {
                        triggerSleepTimerPause(markCompleted = true)
                        return
                    }
                    if (episodeIndex < episodeIds.lastIndex) {
                        switchEpisode(episodeIndex + 1, origin = LoadOrigin.AUTO_ADVANCE)
                    } else {
                        markSeekCompleted()
                        finishSeasonOrStop()
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (player !== exo || token != playGeneration) return
                if (!isPlaying) speedUsage?.interrupt()
                updatePlayPause()
                syncPlaybackPower()
                if (isPlaying) {
                    audioOutputFailed = false
                    PlayerDiagLog.markPlaying()
                    if (danmakuActive()) wakeDanmakuIfNeeded()
                    if (PlayerControlsVisibilityPolicy.shouldScheduleAutoHide(locked, controlsVisible)) {
                        scheduleHideControls()
                    }
                    scheduleFirstFrameWatch(token, stream)
                } else if (exo.playWhenReady.not()) {
                    // 仅用户暂停 / playWhenReady=false 时落盘；缓冲导致的 isPlaying=false 不打断控件栏
                    hideControlsJob?.cancel()
                    saveProgress(force = true)
                }
            }

            override fun onRenderedFirstFrame() {
                if (player !== exo) return
                applyVideoTransform()
                if (token == playGeneration) onCurrentFirstFrame()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (player === exo && videoSize.width > 0 && videoSize.height > 0) {
                    updateDecodedVideoQuality(videoSize.width, videoSize.height, token)
                    applyVideoTransform()
                    PlayerDiagLog.i(
                        "video size ${videoSize.width}x${videoSize.height} " +
                            "pw=${videoSize.pixelWidthHeightRatio} mode=$resizeMode zoom=${videoTransform.zoom}",
                    )
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (player !== exo || (token != playGeneration && playJob?.isActive == true)) return
                val status = mediaHttpStatus(error)
                PlayerDiagLog.e(
                    "player error code=${error.errorCode} status=$status cause=${error.cause?.javaClass?.simpleName} " +
                        "kind=${mediaFailureTag(error)}",
                )
                if (error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
                ) {
                    if (token == playGeneration) showStartFailure(PlayerLoadingPolicy.StartFailure.AUDIO_OUTPUT)
                    return
                }
                val reason = when {
                    error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
                        error.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ->
                        "decode_error"
                    error.errorCode >= PlaybackException.ERROR_CODE_IO_UNSPECIFIED &&
                        error.errorCode < PlaybackException.ERROR_CODE_DRM_UNSPECIFIED ->
                        "http_or_io_error"
                    else -> "player_error"
                }
                val tryBackup = reason == "http_or_io_error" && (
                    isMediaReadFailure(error) ||
                        status == 403 ||
                        status == null && (
                            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                                error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
                            )
                    )
                if (tryPlaybackFailover(stream, exo.currentPosition, reason, tryBackup, status)) {
                    return
                }
                val networkCause = if (reason == "http_or_io_error" && !playingFromCache &&
                    (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
                ) networkRetryReason() else null
                val hint = when {
                    status != null -> mediaHttpHint(status)
                    networkCause == R.string.watch_no_network -> getString(networkCause)
                    reason == "http_or_io_error" -> "视频读取失败，请重试"
                    reason == "decode_error" -> "视频解码失败，请重试或调整解码设置"
                    else -> "播放失败，请重试"
                }
                showPlaybackRetry(hint, status, networkCause)
            }
        })

        binding.playerView.player = exo
        player = exo
        exo.setMediaItem(MediaItem.fromUri(stream.url))
        exo.prepare()
        if (positionMs > 0) exo.seekTo(positionMs)
        exo.setPlaybackSpeed(currentSpeed)
        applyPlayerVolumeGain(playerVolumeGain)
        exo.playWhenReady = true
        startProgressLoop()
        updatePlayPause()
        setLoadingIndicator(visible = true, immediate = warm == null)
    }

    /**
     * 有声无画：READY 后仍无首帧 → 先切流再抬升解码策略。
     * 另：视频解码器名为空（仅音频起来）时尽快拒绝并回退。
     * 硬解「成功」但不吐帧时 Media3 不会走 decoder fallback。
     */
    private fun scheduleFirstFrameWatch(token: Int, stream: StreamInfo) {
        if (stallPaused || videoFrameRendered || playbackFailoverAttempts >= StreamFailover.MAX_ATTEMPTS) return
        if (firstFrameWatchJob?.isActive == true) return
        val timeout = WatchDecodePolicy.firstFrameTimeoutMs(this)
        firstFrameWatchJob = lifecycleScope.launch {
            // 短窗：READY 后视频解码器仍为空 → 立即恢复（CD12 Max / bytevc1 静默无解码器）
            delay(1_200L)
            if (token != playGeneration || !playerForeground) return@launch
            if (videoFrameRendered) return@launch
            val early = player
            if (early != null &&
                early.playbackState == Player.STATE_READY &&
                PlayerDiagLog.lastVideoDecoder.isBlank()
            ) {
                PlayerDiagLog.w(
                    "video decoder null after prepare; codec=${stream.codec} " +
                        "audio=${PlayerDiagLog.lastAudioDecoder.ifBlank { "-" }} " +
                        "kernel=$activeKernel mode=$videoCodecMode " +
                        "failover=$playbackFailoverAttempts",
                )
                if (tryPlaybackFailover(stream, early.currentPosition, reason = "null_video_decoder")) {
                    return@launch
                }
            }
            val remaining = (timeout - 1_200L).coerceAtLeast(0L)
            if (remaining > 0L) delay(remaining)
            if (token != playGeneration || !playerForeground) return@launch
            if (videoFrameRendered || playbackFailoverAttempts >= StreamFailover.MAX_ATTEMPTS) {
                return@launch
            }
            if (!hasActiveEngine()) return@launch
            val exo = player
            if (exo != null && !exo.playWhenReady && exo.playbackState != Player.STATE_READY) {
                return@launch
            }
            val decoderHint = if (PlayerDiagLog.lastVideoDecoder.isBlank()) {
                " videoDecoder=null"
            } else {
                " videoDecoder=${PlayerDiagLog.lastVideoDecoder}"
            }
            PlayerDiagLog.w(
                "no first frame after ${timeout}ms; codec=${stream.codec} " +
                    "kernel=$activeKernel mode=$videoCodecMode " +
                    "failover=$playbackFailoverAttempts$decoderHint",
            )
            val reason = if (PlayerDiagLog.lastVideoDecoder.isBlank()) {
                "null_video_decoder"
            } else {
                "first_frame_timeout"
            }
            if (!tryPlaybackFailover(stream, activePosition(), reason = reason)) {
                binding.retryButton.visibility = View.VISIBLE
                Toast.makeText(
                    this@PlayerActivity,
                    R.string.player_no_picture,
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun showStartFailure(failure: PlayerLoadingPolicy.StartFailure) {
        val position = activePosition()
        if (position > 0) startPositionMs = position
        pauseActive()
        updatePlayPause()
        val reason = when (failure) {
            PlayerLoadingPolicy.StartFailure.AUDIO_OUTPUT -> R.string.player_retry_audio_output
            PlayerLoadingPolicy.StartFailure.TIMEOUT -> R.string.player_retry_start
        }
        showPlaybackRetry(getString(reason), cause = reason)
    }

    /** 首帧后长时间缓冲且进度不前进 → 软解久播先降档，再切流。 */
    private fun watchStall(buffering: Boolean, token: Int, stream: StreamInfo) {
        if (token != playGeneration) return
        // Both engines may still report buffering after a user pause. Do not
        // leave the spinner or its delayed failover message over the paused frame.
        if (loadingPhaseOverride != PlayerLoadingPolicy.Phase.NEXT_SEASON) {
            setLoadingIndicator(visible = buffering && !stallPaused, immediate = false)
        }
        if (buffering) playbackHealth.interrupt()
        if (playerForeground && !stallPaused && videoFrameRendered && !userSeeking && !seekTracker.hasPendingSeek()) {
            val elapsed = continuity.buffering(buffering, SystemClock.elapsedRealtime())
            if (elapsed > 0) {
                reduceCompetingWork()
                PlayerDiagLog.w("rebuffer durationMs=$elapsed local=$playingFromCache")
            }
        } else {
            continuity.reset()
        }
        if (!buffering || stallPaused) {
            stallWatchJob?.cancel()
            return
        }
        if (!videoFrameRendered) {
            stallWatchJob?.cancel()
            val preparing = player ?: return
            stallWatchJob = lifecycleScope.launch {
                delay(PlayerLoadingPolicy.START_TIMEOUT_MS)
                if (token != playGeneration || player !== preparing || !playerForeground ||
                    isFinishing || isDestroyed || binding.retryButton.isShown
                ) return@launch
                val failure = PlayerLoadingPolicy.stalledStart(
                    buffering = preparing.playbackState == Player.STATE_BUFFERING,
                    playRequested = preparing.playWhenReady && !stallPaused,
                    rendered = videoFrameRendered,
                    audioOutputFailed = audioOutputFailed,
                ) ?: return@launch
                PlayerDiagLog.w("Media3 start timeout reason=$failure local=$playingFromCache")
                showStartFailure(failure)
            }
            return
        }
        if (playingFromCache) {
            stallWatchJob?.cancel()
            return
        }
        stallAnchorPositionMs = activePosition()
        stallWatchJob?.cancel()
        stallWatchJob = lifecycleScope.launch {
            fun stalledPosition(): Long? {
                if (token != playGeneration || !playerForeground || !videoFrameRendered || playingFromCache) return null
                val pos = activePosition()
                return pos.takeIf { StreamFailover.stalled(
                    stallAnchorPositionMs, pos, isWaitingForMedia(),
                    paused = stallPaused || player?.playWhenReady == false,
                    seeking = userSeeking || seekTracker.hasPendingSeek(),
                ) }
            }
            val earlierBackup = remoteVideo != null && hasHealthyStandby(stream)
            if (earlierBackup) {
                delay(StreamFailover.BACKUP_STALL_MS)
                val stalledAt = stalledPosition() ?: return@launch
                if (!isNetworkOffline() && remoteVideo?.upstreamRejection() == null &&
                    hasHealthyStandby(stream) && tryCdnBackup(stream, stalledAt, "stall_same_quality")
                ) return@launch
            }
            delay(StreamFailover.STALL_TIMEOUT_MS - if (earlierBackup) StreamFailover.BACKUP_STALL_MS else 0)
            val pos = stalledPosition() ?: return@launch
            PlayerDiagLog.w(
                "stall timeout ${StreamFailover.STALL_TIMEOUT_MS}ms " +
                    "pos=$pos anchor=$stallAnchorPositionMs codec=${stream.codec}",
            )
            val offline = isNetworkOffline()
            if (!offline && remoteVideo?.upstreamRejection() == null &&
                trySoftLagQualityStepDown(pos, reason = "stall_timeout")) return@launch
            if (offline || !tryPlaybackFailover(
                    stream, pos, reason = "stall_timeout", trySameQualityBackup = remoteVideo != null,
                )
            ) {
                if (pos > 0L) startPositionMs = pos
                showPlaybackRetry(
                    getString(if (offline) R.string.watch_no_network else R.string.player_stall_failed),
                    status = remoteVideo?.upstreamRejection()?.statusCode,
                    cause = if (offline) R.string.watch_no_network else R.string.player_retry_timeout,
                )
            }
        }
    }

    /**
     * 播放失败自动恢复：先沿阶梯切下一档（偏 AVC / 降档），再切解码策略。
     * 切流时才把当前档记入失败集；解码回退可对同一 URL 换内核重试。
     * @return true 表示已发起重试（勿再 toast 终态错误）。
     */
    private fun tryPlaybackFailover(
        stream: StreamInfo,
        positionMs: Long,
        reason: String,
        trySameQualityBackup: Boolean = false,
        httpStatus: Int? = null,
    ): Boolean {
        // A network interruption should not reset decoder evidence, force software decode
        // or send the next manual retry back to the beginning of the episode.
        if (positionMs > 0L) startPositionMs = positionMs
        if (stallPaused) return false
        val decoderRecovery = StreamFailover.shouldAttemptDecodeRecovery(reason)
        if (decoderRecovery && CodecLabels.isHevc(stream.codec)) hevcFrames.clear(afterFailure = true)
        if (!decoderRecovery && !playingFromCache && isNetworkOffline()) {
            PlayerDiagLog.i("failover deferred offline reason=$reason")
            return false
        }
        val rejection = remoteVideo?.upstreamRejection()?.statusCode ?: httpStatus
        if (isExplicitMediaRejection(rejection)) {
            if (trySameQualityBackup &&
                StreamFailover.shouldTryCdnBackupOnRejection(rejection, stream.isCdnBackup)
            ) {
                return tryCdnBackup(stream, positionMs, reason)
            }
            return false
        }
        if (trySameQualityBackup && tryCdnBackup(stream, positionMs, reason)) return true
        // Keep a good source and its quality when the decoder itself failed. For a
        // downloaded file loadCurrent resolves it locally before doing any network work.
        if (activeKernel == PlayerKernel.MEDIA3 && !fallbackToIjk &&
            automaticWatch &&
            (reason == "decode_error" || reason == "null_video_decoder" || reason == "first_frame_timeout") &&
            !CodecLabels.isByteVc2(stream.codec) && blackScreenRecoveryStage == 0 &&
            IjkPlayerEngine.isAbiSupported() &&
            playbackFailoverAttempts < StreamFailover.MAX_ATTEMPTS
        ) {
            fallbackToIjk = true
            return tryDecodeRecovery(stream, positionMs, reason)
        }
        if (playbackFailoverAttempts >= StreamFailover.MAX_ATTEMPTS) {
            PlayerDiagLog.w("failover cap reached ($playbackFailoverAttempts) reason=$reason")
            return false
        }
        val currentKey = activeStreamKey
            ?: StreamFailover.key(stream.quality, stream.codec, stream.url)
        // currentQuality 已与用户设置同步；切流不改写 DataStore
        val userMax = currentQuality
        val effectiveMax = resolveEffectiveMaxQuality(userMax)

        val currentEpisodeId = episodeIds.getOrNull(episodeIndex)
        val hasCurrentLadder = ladderRenditions.isNotEmpty() && ladderEpisodeId == currentEpisodeId
        if (!playingFromCache && hasCurrentLadder &&
            (stream.url.isNotBlank() || reason == "fetch_or_select_failed")
        ) {
            val exclude = if (stream.url.isNotBlank() && currentKey.isNotBlank()) {
                failedStreamKeys + currentKey
            } else {
                failedStreamKeys
            }
            val next = StreamFailover.pick(
                renditions = ladderRenditions,
                maxQuality = effectiveMax,
                excludeKeys = exclude,
                preferAvc = true,
                avcOnly = forceAvcOnly,
                allowAboveCap = resolveAllowAboveCap(effectiveMax),
            )
            if (next != null) {
                if (stream.url.isNotBlank() && currentKey.isNotBlank()) failedStreamKeys.add(currentKey)
                playbackFailoverAttempts++
                if (StreamFailover.shouldPreferIjkSoft(next, reason) && IjkPlayerEngine.isAbiSupported()) {
                    activeKernel = PlayerKernel.IJK
                    softDecodePreferred = true
                    forceAvcOnly = false
                }
                val label = StreamFailover.describe(next)
                PlayerDiagLog.w(
                    "failover[$reason] → stream $label attempt=$playbackFailoverAttempts " +
                        "kernel=$activeKernel soft=$softDecodePreferred avcOnly=$forceAvcOnly " +
                        "userMax=${userMax}p effective=${effectiveMax}p",
                )
                startPositionMs = positionMs.coerceAtLeast(0L)
                Toast.makeText(
                    this,
                    getString(R.string.player_failover_stream, label),
                    Toast.LENGTH_SHORT,
                ).show()
                loadCurrent(LoadOrigin.AUTO_RECOVERY)
                return true
            }
        }

        if (!StreamFailover.shouldAttemptDecodeRecovery(reason)) {
            PlayerDiagLog.w("skip decode recovery for network/http reason=$reason")
            return false
        }
        return tryDecodeRecovery(stream, positionMs, reason)
    }

    private fun hasHealthyStandby(stream: StreamInfo): Boolean {
        if (stream.isCdnBackup) return false
        val backup = currentCdnBackup(stream)?.second ?: return false
        if (!com.hongguo.watch.upstream.PlaybackModels.isOfficialBackup(backup.url)) return false
        val host = StreamFailover.hostOf(backup.url) ?: return false
        return host != StreamFailover.hostOf(stream.url) && !StreamFailover.cdnHostCooldown.isDegraded(host)
    }

    private fun currentCdnBackup(stream: StreamInfo): Pair<Rendition, Rendition>? {
        if (playingFromCache || cdnBackupAttempts >= 3 ||
            ladderEpisodeId != episodeIds.getOrNull(episodeIndex)
        ) return null
        val currentKey = activeStreamKey ?: return null
        val current = ladderRenditions.firstOrNull {
            it.url == stream.url && StreamFailover.key(it) == currentKey
        } ?: return null
        val backup = StreamFailover.pickBackup(current, failedStreamKeys) ?: return null
        return current to backup
    }

    private fun tryCdnBackup(stream: StreamInfo, positionMs: Long, reason: String): Boolean {
        val (current, backup) = currentCdnBackup(stream) ?: return false
        val currentKey = StreamFailover.key(current)
        StreamFailover.cdnHostCooldown.markDegraded(stream.url)
        // Replace this one rung so selection retains quality and the decoder policy on retry.
        ladderRenditions = ladderRenditions.map { if (it === current) backup else it }
        failedStreamKeys.add(currentKey)
        cdnBackupAttempts++
        PlayerDiagLog.w("cdn backup[$reason] attempt=$cdnBackupAttempts quality=${current.quality}")
        startPositionMs = positionMs.coerceAtLeast(0L)
        loadCurrent(LoadOrigin.AUTO_RECOVERY)
        return true
    }

    private fun mediaHttpStatus(error: Throwable): Int? =
        generateSequence(error) { it.cause }.take(8).firstNotNullOfOrNull {
            when (it) {
                is HttpDataSource.InvalidResponseCodeException -> it.responseCode
                is MediaRangeHttpException -> it.statusCode
                else -> null
            }
        }

    private fun mediaFailureTag(error: Throwable): String =
        generateSequence(error) { it.cause }.take(8).firstNotNullOfOrNull {
            when (it) {
                is MediaRangeFormatException -> "range_${it.fault}"
                is MediaRangeHttpException -> "range_http"
                is EOFException -> "truncated"
                is UnknownHostException -> "dns"
                is java.net.SocketTimeoutException -> "timeout"
                is InterruptedIOException -> "interrupted_io"
                is SocketException -> "socket"
                else -> null
            }
        } ?: "other"

    private fun isMediaReadFailure(error: Throwable): Boolean {
        mediaHttpStatus(error)?.let { code ->
            return code == 200 || code == 204 || code in 300..399 ||
                code == 404 || code == 408 || code == 410 || code == 416 || code in 500..599
        }
        return generateSequence(error) { it.cause }.take(8).any {
            it is MediaRangeFormatException || it is EOFException || it is InterruptedIOException ||
                it is SocketException || it is UnknownHostException
        }
    }

    private fun isExplicitMediaRejection(code: Int?): Boolean = code == 401 || code == 403 || code == 429

    /**
     * @return true 表示已发起兼容重试。
     */
    private fun tryDecodeRecovery(
        stream: StreamInfo,
        positionMs: Long,
        reason: String,
    ): Boolean {
        if (CodecLabels.isByteVc2(stream.codec)) return false
        if (playbackFailoverAttempts >= StreamFailover.MAX_ATTEMPTS) return false
        val nextStage = blackScreenRecoveryStage + 1
        if (nextStage > 2) return false
        playbackFailoverAttempts++
        blackScreenRecoveryStage = nextStage
        when (nextStage) {
            1 -> {
                // 架构差：优先切 IJK 软解，而不是只靠 MediaCodec 重排
                if (IjkPlayerEngine.isAbiSupported()) {
                    activeKernel = PlayerKernel.IJK
                    softDecodePreferred = true
                    forceAvcOnly = false
                } else {
                    videoCodecMode = WatchDecodePolicy.VideoCodecMode.SoftwareFirst
                    forceAvcOnly = CodecLabels.isHevc(stream.codec)
                }
            }
            else -> {
                if (activeKernel == PlayerKernel.IJK) {
                    // IJK 已失败：回 Media3 仅软解 + 偏 AVC（仍非永久禁 HEVC）
                    activeKernel = PlayerKernel.MEDIA3
                    videoCodecMode = WatchDecodePolicy.VideoCodecMode.SoftwareOnly
                    softDecodePreferred = true
                    forceAvcOnly = true
                } else {
                    activeKernel = PlayerKernel.IJK
                    softDecodePreferred = true
                    forceAvcOnly = false
                    if (!IjkPlayerEngine.isAbiSupported()) {
                        videoCodecMode = WatchDecodePolicy.VideoCodecMode.SoftwareOnly
                        forceAvcOnly = true
                        activeKernel = PlayerKernel.MEDIA3
                    }
                }
            }
        }
        PlayerDiagLog.w(
            "recover[$reason] → stage=$blackScreenRecoveryStage kernel=$activeKernel " +
                "soft=$softDecodePreferred media3=$videoCodecMode avcOnly=$forceAvcOnly " +
                "attempt=$playbackFailoverAttempts prevCodec=${stream.codec.ifBlank { "?" }}",
        )
        startPositionMs = positionMs.coerceAtLeast(0L)
        Toast.makeText(this, R.string.player_retry_compat, Toast.LENGTH_SHORT).show()
        loadCurrent(LoadOrigin.AUTO_RECOVERY)
        return true
    }

    private fun updatePlayPause() {
        val playing = isActivelyPlaying()
        binding.playPauseButton.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        binding.playPauseButton.contentDescription =
            getString(if (playing) R.string.cd_pause else R.string.cd_play)
        binding.prevButton.isEnabled = episodeIndex > 0
        binding.nextButton.isEnabled = episodeIndex < episodeIds.lastIndex || nextSeasonWork != null
        binding.prevButton.alpha = if (binding.prevButton.isEnabled) 1f else 0.35f
        binding.nextButton.alpha = if (binding.nextButton.isEnabled) 1f else 0.35f
    }

    private fun hasActiveEngine(): Boolean = player != null || ijkEngine != null

    /**
     * 播放键图标应对齐「用户期望的播/停」，而不是瞬时 [Player.isPlaying]。
     * Media3 缓冲时 isPlaying=false 但 playWhenReady=true → 仍应显示暂停；
     * IJK 在 prepared 后同步 start，用引擎 isPlaying。
     */
    private fun isActivelyPlaying(): Boolean {
        val ijk = ijkEngine
        if (ijk != null) return ijk.isPlaying()
        val exo = player ?: return false
        return exo.playWhenReady && exo.playbackState != Player.STATE_ENDED
    }

    private fun activePosition(): Long =
        ijkEngine?.currentPosition() ?: player?.currentPosition?.coerceAtLeast(0L) ?: 0L

    private fun activeDuration(): Long =
        ijkEngine?.duration() ?: player?.duration?.coerceAtLeast(0L) ?: 0L

    private fun isWaitingForMedia(): Boolean =
        player?.playbackState == Player.STATE_BUFFERING || ijkEngine?.isBuffering() == true

    private fun playActive() {
        val resumeStallWatch = stallPaused
        stallPaused = false
        continuity.reset()
        ijkEngine?.play()
        player?.play()
        if (resumeStallWatch && isWaitingForMedia() && stallWatchJob?.isActive != true) {
            activeStreamInfo?.let { watchStall(true, playGeneration, it) }
        }
        if (resumeStallWatch && !videoFrameRendered &&
            (player?.playbackState == Player.STATE_READY || ijkEngine?.isPlaying() == true)
        ) {
            activeStreamInfo?.let { scheduleFirstFrameWatch(playGeneration, it) }
        }
        syncPlaybackPower()
        wakeProgressLoop()
        if (danmakuActive()) wakeDanmakuIfNeeded()
    }

    private fun pauseActive() {
        stallPaused = true
        stallWatchJob?.cancel()
        firstFrameWatchJob?.cancel()
        if (loadingWanted && loadingPhaseOverride == null && hasActiveEngine()) {
            setLoadingIndicator(visible = false, immediate = true)
        }
        speedUsage?.interrupt()
        continuity.reset()
        playbackHealth.interrupt()
        nextEpisode.stopLoading()
        reminderOverlay.pause()
        stopDanmakuDrawLoop()
        ijkEngine?.pause()
        player?.pause()
        syncPlaybackPower()
        flushTimeLockUsageAsync()
    }

    /** 同步 KEEP_SCREEN_ON / 息屏续听唤醒锁 / 音频焦点。 */
    private fun syncPlaybackPower() {
        if (!::powerController.isInitialized) return
        val playing = isActivelyPlaying()
        appContainer.prioritizeVideo(playbackToken, playing || (playerForeground && loadingWanted))
        powerController.sync(
            foreground = playerForeground,
            playing = playing,
        )
    }

    /** 弹幕时钟只在画面真实推进时走表；缓冲期间暂停，避免超前 800ms 后反复回跳/消失。 */
    private fun isClockAdvancing(): Boolean {
        val ijk = ijkEngine
        if (ijk != null) return ijk.isPlaying() && !ijk.isBuffering()
        val exo = player ?: return false
        return exo.isPlaying
    }

    private fun effectivePlaybackSpeed(): Float =
        if (gestureMode == GestureMode.BOOST) activeBoostSpeed else currentSpeed

    private fun effectivePositionMs(durationMs: Long = activeDuration()): Long =
        seekTracker.resolvePosition(activePosition(), durationMs, SystemClock.elapsedRealtime())

    private fun seekActive(positionMs: Long) {
        speedUsage?.interrupt()
        continuity.reset()
        playbackHealth.interrupt()
        val duration = activeDuration().takeIf { it > 0L } ?: 0L
        val prevPos = effectivePositionMs(duration)
        val target = seekTracker.onSeekRequested(positionMs, duration, SystemClock.elapsedRealtime())
        ijkEngine?.seekTo(target)
        player?.seekTo(target)
        applySeekWidgets(position = target, duration = duration, buffered = target, forceAll = true)
        danmakuClock.reset(target)
        danmakuClock.reconcile(target, isClockAdvancing(), effectivePlaybackSpeed())
        binding.danmakuOverlay.seekTo(target)
        if (danmakuActive()) {
            if (target < prevPos) {
                rebuildDanmakuSchedule(currentDanmakuSourceItems(), incremental = false)
            }
            tickOnlineDanmakuIfNeeded(target)
            wakeDanmakuIfNeeded()
        }
    }

    private fun setActiveSpeed(speed: Float) {
        playbackHealth.interrupt()
        ijkEngine?.setSpeed(speed)
        player?.setPlaybackSpeed(speed)
        danmakuClock.reconcile(effectivePositionMs(), isClockAdvancing(), speed)
        if (danmakuActive()) wakeDanmakuIfNeeded()
    }

    private fun wakeProgressLoop() {
        progressWake.trySend(Unit)
    }

    private fun flushTimeLockUsageAsync() {
        lifecycleScope.launch(Dispatchers.IO + NonCancellable) {
            runCatching { timeLock.flushUsage() }
        }
    }

    private fun reduceCompetingWork() {
        if (!watchGestures) return
        playbackHealth.backOff(SystemClock.elapsedRealtime())
        lowerOverlayRate = true
        if (nextEpisode.isLoading) nextEpisode.stopLoading()
    }

    /** Compare decoder output, buffering and missed progress ticks without polling on each frame. */
    @OptIn(UnstableApi::class)
    private fun samplePlayback(now: Long, delayMs: Long) {
        if (!watchGestures) return
        lowerOverlayRate = playbackHealth.busy(now)
        if (!playerForeground || !videoFrameRendered || userSeeking || seekTracker.hasPendingSeek() ||
            !isClockAdvancing()
        ) {
            playbackHealth.interrupt()
            return
        }
        if (!playbackHealth.due(now, delayMs)) return
        val exo = player
        val counters = exo?.videoDecoderCounters
        if (exo != null && counters == null) return
        counters?.ensureUpdated()
        val stats = if (exo == null) ijkEngine?.frameStats() else null
        val window = playbackHealth.sample(
            now,
            counters?.renderedOutputBufferCount ?: ijkPresented,
            counters?.droppedBufferCount ?: 0,
            exo?.totalBufferedDuration ?: stats?.videoBufferMs ?: 0L,
            positionMs = activePosition(),
            speed = effectivePlaybackSpeed(),
        ) ?: return
        if (window.busy) reduceCompetingWork()
        if (window.log) {
            val drops = if (counters != null) window.drops.toString() else "unknown"
            PlayerDiagLog.i(
                "frame sample kernel=$activeKernel local=$playingFromCache ms=${window.durationMs} " +
                    "out=${window.output} drops=$drops uiLateMs=${window.uiDelayMs} " +
                    "clockLagMs=${window.clockLagMs} bufferMs=${window.bufferMs} " +
                    "busy=${window.busy} danmaku=${danmakuActive()}",
            )
        }
    }

    private fun sampleSpeedUsage(now: Long) {
        val usage = speedUsage ?: return
        if (!playerForeground || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            !videoFrameRendered || userSeeking || scrubTarget != null || seekTracker.hasPendingSeek() ||
            gestureMode == GestureMode.BOOST || !isClockAdvancing()
        ) {
            usage.interrupt()
            return
        }
        if (usage.sample(now, activePosition(), currentSpeed, playGeneration)) flushSpeedUsage()
    }

    private fun flushSpeedUsage() {
        val elapsedMs = speedUsage?.drain() ?: return
        (application as HongguoWatchApp).saveSpeedUsage(elapsedMs)
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = lifecycleScope.launch {
            var lastLoopElapsedMs = SystemClock.elapsedRealtime()
            var lastHistorySaveElapsedMs = lastLoopElapsedMs
            var lastPreloadCheckElapsedMs = 0L
            var lastTimeLockCheckElapsedMs = 0L
            while (isActive) {
                val nowElapsedMs = SystemClock.elapsedRealtime()
                val foreground = playerForeground
                val playing = isActivelyPlaying()
                if (foreground) {
                    updateSeekUi()
                    maybePrepareSeason()
                    if (nowElapsedMs - lastPreloadCheckElapsedMs >= PlayerPowerPolicy.PRELOAD_CHECK_INTERVAL_MS) {
                        lastPreloadCheckElapsedMs = nowElapsedMs
                        maybePreloadNextEpisode()
                    }
                    if (danmakuActive()) {
                        ensureDanmakuEpisodeBound()
                        val pos = effectivePositionMs()
                        tickOnlineDanmakuIfNeeded(pos)
                        if (!danmakuChoreographerActive && !danmakuWakeScheduled &&
                            isClockAdvancing() && binding.danmakuOverlay.needsFrameAt(pos)
                        ) {
                            startDanmakuDrawLoop()
                        }
                    } else if (danmakuChoreographerActive || danmakuWakeScheduled) {
                        stopDanmakuDrawLoop()
                    }
                    reminderOverlay.tick {
                        !userSeeking && !anyPlayerSheetVisible() &&
                            binding.discussionImage.root.visibility != View.VISIBLE && isClockAdvancing()
                    }
                } else if (danmakuChoreographerActive || danmakuWakeScheduled) {
                    stopDanmakuDrawLoop()
                }

                val tickDelayMs = PlayerPowerPolicy.progressTickDelayMs(
                    foreground = foreground,
                    controlsVisible = controlsVisible,
                    locked = locked,
                    activelyPlaying = playing,
                )
                withTimeoutOrNull(tickDelayMs) { progressWake.receive() }
                val afterElapsedMs = SystemClock.elapsedRealtime()
                val deltaMs = (afterElapsedMs - lastLoopElapsedMs).coerceIn(0L, 10_000L)
                lastLoopElapsedMs = afterElapsedMs

                val stillPlaying = isActivelyPlaying()
                sampleSpeedUsage(afterElapsedMs)
                samplePlayback(afterElapsedMs, (deltaMs - tickDelayMs).coerceAtLeast(0L))
                if (stillPlaying && afterElapsedMs - lastHistorySaveElapsedMs >= PlayerPowerPolicy.HISTORY_SAVE_INTERVAL_MS && isActive) {
                    lastHistorySaveElapsedMs = afterElapsedMs
                    saveProgress(force = false)
                }
                // 时间锁 & 睡眠定时：播放中按真实经过时长累计；内存批量汇总减少写盘。
                if (stillPlaying) {
                    if (sleepTimer.isTimeExpired()) {
                        triggerSleepTimerPause(markCompleted = false)
                        continue
                    }
                    if (deltaMs > 0L) {
                        timeLock.addUsage(deltaMs)
                    }
                    if (afterElapsedMs - lastTimeLockCheckElapsedMs >= 2_000L) {
                        lastTimeLockCheckElapsedMs = afterElapsedMs
                        if (timeLock.isBlocked()) {
                            pauseActive()
                            updatePlayPause()
                            saveProgress(force = true)
                            withContext(Dispatchers.Main) {
                                TimeLockGate.showLockDialog(
                                    activity = this@PlayerActivity,
                                    timeLock = timeLock,
                                    onUnlocked = {
                                        playActive()
                                        updatePlayPause()
                                    },
                                    onCancel = { finish() },
                                )
                            }
                        }
                    }
                }
            }
        }
        wakeDanmakuIfNeeded()
    }

    private fun setupDanmaku() {
        binding.danmakuOverlay.isClickable = false
        binding.danmakuOverlay.isFocusable = false
        val onChromeLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateDanmakuControlBounds()
        }
        binding.topChrome.addOnLayoutChangeListener(onChromeLayout)
        binding.bottomBar.addOnLayoutChangeListener(onChromeLayout)
        danmakuSession = DanmakuSession(lifecycleScope) { series, episode, start, duration, cursor ->
            repo.danmakuWindow(series, episode, start, duration, cursor)
        }.also { session ->
            session.setOnItemsChanged { items ->
                if (usingOfflineDanmaku()) return@setOnItemsChanged
                if (items.isEmpty()) {
                    danmakuScheduledRevision++
                    danmakuScheduledSourceKeys.clear()
                    binding.danmakuOverlay.clearSchedule()
                } else {
                    rebuildDanmakuSchedule(items, incremental = true)
                }
            }
        }
        binding.danmakuOverlay.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left == oldRight - oldLeft && bottom - top == oldBottom - oldTop) return@addOnLayoutChangeListener
            val firstLayout = oldRight - oldLeft <= 0
            rebuildDanmakuSchedule(
                currentDanmakuSourceItems(),
                incremental = firstLayout && !usingOfflineDanmaku(),
            )
        }
    }

    private fun updateDanmakuControlBounds() {
        val visible = controlsVisible && !locked
        binding.danmakuOverlay.setControlBounds(
            if (visible) binding.topChrome.bottom else 0,
            if (visible && binding.bottomBar.top > 0) binding.bottomBar.top else Int.MAX_VALUE,
        )
    }

    private fun postNextDanmakuFrame(remainingNs: Long) {
        val choreographer = android.view.Choreographer.getInstance()
        val delayMs = PlayerPowerPolicy.danmakuNextFrameDelayMs(remainingNs)
        if (delayMs > 0L) {
            // 30fps 档跳过中间 VSync（兼容 60/90/120Hz 屏），将 UI 线程唤醒减半。
            choreographer.postFrameCallbackDelayed(danmakuFrameCallback, delayMs)
        } else {
            choreographer.postFrameCallback(danmakuFrameCallback)
        }
    }

    private fun cancelScheduledDanmakuWake() {
        if (!danmakuWakeScheduled) return
        danmakuWakeScheduled = false
        gestureHandler.removeCallbacks(danmakuWakeRunnable)
    }

    private fun scheduleDanmakuWake(delayMs: Long) {
        cancelScheduledDanmakuWake()
        if (!playerForeground || !danmakuActive() || !isClockAdvancing()) return
        danmakuWakeScheduled = true
        gestureHandler.postDelayed(danmakuWakeRunnable, delayMs)
    }

    private fun wakeDanmakuIfNeeded() {
        cancelScheduledDanmakuWake()
        if (!playerForeground || !danmakuActive() || !isClockAdvancing()) {
            stopDanmakuDrawLoop()
            return
        }
        startDanmakuDrawLoop()
    }

    private fun startDanmakuDrawLoop() {
        cancelScheduledDanmakuWake()
        if (!playerForeground || !danmakuActive()) {
            stopDanmakuDrawLoop()
            return
        }
        if (danmakuChoreographerActive) return
        danmakuChoreographerActive = true
        lastDanmakuFrameNanos = 0L
        lastDanmakuSyncMs = 0L
        android.view.Choreographer.getInstance().postFrameCallback(danmakuFrameCallback)
    }

    private fun stopDanmakuDrawLoop() {
        cancelScheduledDanmakuWake()
        if (!danmakuChoreographerActive) return
        danmakuChoreographerActive = false
        lastDanmakuFrameNanos = 0L
        android.view.Choreographer.getInstance().removeFrameCallback(danmakuFrameCallback)
    }

    private fun danmakuActive(): Boolean =
        danmakuEnabled && danmakuArea != DanmakuArea.OFF && UpstreamRoutes.isEnabled("video.danmaku")

    private fun usingOfflineDanmaku(): Boolean =
        offlineOnly || (offlineDanmakuLoaded && offlineDanmakuItems.isNotEmpty())

    private fun currentDanmakuSourceItems(): List<DanmakuItem> =
        if (usingOfflineDanmaku()) offlineDanmakuItems else danmakuSession?.currentItems().orEmpty()

    private fun danmakuPositionMs(): Long =
        if (hasActiveEngine()) effectivePositionMs() else startPositionMs

    private fun tickOnlineDanmakuIfNeeded(positionMs: Long) {
        if (!playerForeground || offlineOnly || !offlineDanmakuLoaded || offlineDanmakuItems.isNotEmpty()) return
        danmakuSession?.tick(positionMs, effectivePlaybackSpeed())
    }

    private fun applyDanmakuPreferences() {
        val active = danmakuActive()
        binding.danmakuGlyph.alpha = if (active) 1f else 0.55f
        binding.danmakuOnBadge.visibility = if (active) View.VISIBLE else View.GONE
        binding.danmakuButton.contentDescription = getString(
            if (active) R.string.danmaku_on else R.string.danmaku_off,
        )
        binding.danmakuOverlay.setDrawingEnabled(active && binding.discussion.root.visibility != View.VISIBLE)
        val baseSp = resources.getDimension(R.dimen.watch_meta)
        val textPx = baseSp * danmakuTextScale * 1.15f
        binding.danmakuOverlay.setStyle(textPx, danmakuOpacity)
        val regionChanged = updateDanmakuRegion()
        danmakuSession?.setEnabled(active && !usingOfflineDanmaku())
        if (active) {
            ensureDanmakuEpisodeBound()
            tickOnlineDanmakuIfNeeded(danmakuPositionMs())
            val items = currentDanmakuSourceItems()
            val sig = currentDanmakuLayoutSignature()
            if (items.isNotEmpty() && (regionChanged || sig != danmakuLayoutSignature ||
                    binding.danmakuOverlay.currentScheduled().isEmpty())
            ) {
                rebuildDanmakuSchedule(
                    items,
                    incremental = danmakuScheduledSourceKeys.isEmpty() && !usingOfflineDanmaku(),
                )
            }
            if (isClockAdvancing()) startDanmakuDrawLoop()
        } else {
            stopDanmakuDrawLoop()
            danmakuScheduledRevision++
            danmakuScheduledSourceKeys.clear()
            danmakuLayoutSignature = ""
            danmakuSession?.clear()
            binding.danmakuOverlay.clearSchedule()
        }
        refreshDanmakuSheetUi()
    }

    private fun currentDanmakuLayoutSignature(): String {
        val overlay = binding.danmakuOverlay
        val w = overlay.width
        val h = overlay.height
        val pad = chromeSafePad
        val topInset = (pad?.top ?: 0) + (h * 0.02f).toInt()
        val bottomInset = (pad?.bottom ?: 0) + (h * 0.08f).toInt()
        val textH = overlay.textHeightPx()
        val region = danmakuArea.region(h.coerceAtLeast(1), topInset, bottomInset, textH)
        val lanes = region.laneCount(
            textHeightPx = textH,
            lineHeightPx = overlay.lineHeightPx(),
            maxRows = danmakuArea.maxLanes(WatchUi.useRoundLayout(this)),
        )
        return "$w:$h:${region.topPx}:${region.heightPx}:$lanes:$textH:$danmakuSpeedKey:$danmakuMerge"
    }

    private fun updateDanmakuRegion(): Boolean {
        val overlay = binding.danmakuOverlay
        val h = overlay.height.takeIf { it > 0 } ?: return false
        val pad = chromeSafePad
        val topInset = (pad?.top ?: 0) + (h * 0.02f).toInt()
        val bottomInset = (pad?.bottom ?: 0) + (h * 0.08f).toInt()
        val textH = overlay.textHeightPx()
        val region = danmakuArea.region(h, topInset, bottomInset, textH)
        val lanes = region.laneCount(
            textHeightPx = textH,
            lineHeightPx = overlay.lineHeightPx(),
            maxRows = danmakuArea.maxLanes(WatchUi.useRoundLayout(this)),
        )
        return overlay.setRegion(region, lanes)
    }

    private fun ensureDanmakuEpisodeBound() {
        if (!playerForeground || !danmakuActive()) return
        val episodeId = episodeIds.getOrNull(episodeIndex) ?: return
        val duration = activeDuration().takeIf { it > 0 } ?: 90_000L
        val key = "${seriesId}::${episodeId}"
        if (offlineDanmakuEpisodeKey != key) {
            offlineDanmakuEpisodeKey = key
            offlineDanmakuLoaded = false
            offlineDanmakuItems = emptyList()
            offlineDanmakuLoadJob?.cancel()
            val targetSeries = seriesId
            val targetEpisode = episodeId
            offlineDanmakuLoadJob = lifecycleScope.launch {
                val cached = withContext(Dispatchers.IO) {
                    danmakuCache.read(targetSeries, targetEpisode)
                }
                if (offlineDanmakuEpisodeKey != key) return@launch
                offlineDanmakuLoaded = true
                val cachedItems = cached?.items.orEmpty()
                offlineDanmakuItems = cachedItems
                if (cachedItems.isNotEmpty()) {
                    danmakuSession?.setEnabled(false)
                    if (danmakuActive()) {
                        rebuildDanmakuSchedule(cachedItems, incremental = false)
                        if (isClockAdvancing()) startDanmakuDrawLoop()
                    }
                } else if (!offlineOnly && danmakuActive()) {
                    val dur = activeDuration().takeIf { it > 0 } ?: 90_000L
                    danmakuSession?.setEnabled(true)
                    danmakuSession?.bindEpisode(targetSeries, targetEpisode, dur)
                    tickOnlineDanmakuIfNeeded(danmakuPositionMs())
                }
            }
        } else if (!offlineOnly && offlineDanmakuLoaded && offlineDanmakuItems.isEmpty()) {
            danmakuSession?.bindEpisode(seriesId, episodeId, duration)
        }
    }

    private fun resetDanmakuForEpisode() {
        danmakuClock.reset(0L)
        danmakuScheduledRevision++
        danmakuScheduledSourceKeys.clear()
        danmakuLayoutSignature = ""
        offlineDanmakuLoadJob?.cancel()
        offlineDanmakuLoadJob = null
        offlineDanmakuEpisodeKey = ""
        offlineDanmakuLoaded = false
        offlineDanmakuItems = emptyList()
        danmakuSession?.clear()
        repo.clearDanmakuCache()
        binding.danmakuOverlay.clearSchedule()
        binding.danmakuOverlay.seekTo(0L)
        ensureDanmakuEpisodeBound()
        applyDanmakuPreferences()
    }

    private fun tickDanmakuFrame() {
        if (!::binding.isInitialized) return
        val speed = effectivePlaybackSpeed()
        if (!playerForeground || !danmakuActive()) {
            danmakuClock.reconcile(effectivePositionMs(), false, speed)
            stopDanmakuDrawLoop()
            return
        }
        val advancing = isClockAdvancing()
        // 走表期间靠单调时钟插值，避免每一帧都跨 JNI 读时长和进度。拖动、倍速另有即时校准。
        val now = SystemClock.elapsedRealtime()
        if (!advancing || lastDanmakuSyncMs == 0L || now - lastDanmakuSyncMs >= 200L) {
            danmakuClock.reconcile(effectivePositionMs(), advancing, speed)
            lastDanmakuSyncMs = now
        }
        val clock = danmakuClock.current()
        if (!advancing) {
            binding.danmakuOverlay.setClockPosition(clock)
            // 暂停或缓冲时停止 VSync 回调，避免空转耗电与走表超前；恢复播放时自动重启
            stopDanmakuDrawLoop()
            return
        }
        val drew = binding.danmakuOverlay.setClockPosition(clock)
        if (!drew) {
            // 无在屏弹幕且当前无到期弹幕：暂停 Choreographer 避免空转，
            // 若后续排布表中有待入场弹幕，按精确剩余时间单次定时唤醒。
            stopDanmakuDrawLoop()
            val waitMs = binding.danmakuOverlay.msUntilNextEntry(clock)
            if (waitMs != null) {
                scheduleDanmakuWake(PlayerPowerPolicy.danmakuWakeDelayMs(waitMs, speed))
            }
        }
    }

    private fun rebuildDanmakuSchedule(
        items: List<DanmakuItem>,
        incremental: Boolean = true,
    ) {
        if (!danmakuActive()) {
            danmakuScheduledRevision++
            danmakuScheduledSourceKeys.clear()
            binding.danmakuOverlay.clearSchedule()
            return
        }
        updateDanmakuRegion()
        val overlay = binding.danmakuOverlay
        val width = overlay.width.takeIf { it > 0 } ?: return
        val textH = overlay.textHeightPx()
        val pad = chromeSafePad
        val topInset = (pad?.top ?: 0) + (overlay.height * 0.02f).toInt()
        val bottomInset = (pad?.bottom ?: 0) + (overlay.height * 0.08f).toInt()
        val region = danmakuArea.region(overlay.height.coerceAtLeast(1), topInset, bottomInset, textH)
        val lanes = region.laneCount(
            textHeightPx = textH,
            lineHeightPx = overlay.lineHeightPx(),
            maxRows = danmakuArea.maxLanes(WatchUi.useRoundLayout(this)),
        )
        if (lanes <= 0 || items.isEmpty()) return
        val layoutSig = currentDanmakuLayoutSignature()
        val existingSnapshot = overlay.currentScheduled()
        val allKeys = items.mapTo(HashSet()) { DanmakuLayout.itemStableKey(it) }
        val append = incremental && layoutSig == danmakuLayoutSignature &&
            existingSnapshot.isNotEmpty() && allKeys.containsAll(danmakuScheduledSourceKeys)
        // A window eviction also discards its pending keys. Active flights belong to the overlay.
        val unseen = if (append) {
            items.filter { DanmakuLayout.itemStableKey(it) !in danmakuScheduledSourceKeys }
        } else items
        if (unseen.isEmpty()) return
        val travel = SettingsStore.danmakuTravelMs(danmakuSpeedKey)
        val gapPx = overlay.gapPx
        val measureSnapshot = overlay.createMeasureSnapshot()
        val nowMs = maxOf(danmakuClock.current(), danmakuPositionMs())
        val merge = danmakuMerge

        val revision = ++danmakuScheduledRevision
        lifecycleScope.launch(Dispatchers.Default) {
            val scheduled = if (incremental) {
                DanmakuLayout.assignIncremental(
                    existing = if (append) existingSnapshot else emptyList(),
                    incoming = unseen,
                    lanes = lanes,
                    travelMs = travel,
                    viewportWidthPx = width,
                    gapPx = gapPx,
                    nowMs = nowMs,
                    merge = merge,
                    allowOverlap = false,
                    measureText = measureSnapshot,
                )
            } else {
                DanmakuLayout.assign(
                    items = items,
                    lanes = lanes,
                    travelMs = travel,
                    viewportWidthPx = width,
                    gapPx = gapPx,
                    merge = merge,
                    allowOverlap = false,
                    measureText = measureSnapshot,
                )
            }
            withContext(Dispatchers.Main) {
                if (revision != danmakuScheduledRevision) return@withContext
                danmakuScheduledSourceKeys.clear()
                danmakuScheduledSourceKeys.addAll(allKeys)
                danmakuLayoutSignature = layoutSig
                overlay.setRegion(region, lanes)
                overlay.setScheduled(scheduled)
                if (scheduled.isNotEmpty()) wakeDanmakuIfNeeded()
            }
        }
    }

    private fun toggleDanmaku() {
        lifecycleScope.launch {
            val nextEnabled = !danmakuActive()
            danmakuEnabled = nextEnabled
            settings.setDanmakuEnabled(danmakuEnabled)
            if (nextEnabled && danmakuArea == DanmakuArea.OFF) {
                danmakuArea = DanmakuArea.TOP
                settings.setDanmakuArea(danmakuArea)
            }
            if (nextEnabled) {
                val position = danmakuPositionMs()
                danmakuClock.reset(position)
                binding.danmakuOverlay.seekTo(position)
            }
            applyDanmakuPreferences()
            if (offlineOnly && danmakuActive() && offlineDanmakuLoaded && offlineDanmakuItems.isEmpty()) {
                Toast.makeText(
                    this@PlayerActivity,
                    R.string.offline_danmaku_missing_hint,
                    Toast.LENGTH_SHORT,
                ).show()
            } else {
                showGestureHint(getString(if (danmakuActive()) R.string.danmaku_on else R.string.danmaku_off))
            }
        }
    }

    private fun currentPreloadNetwork(): Connection = runCatching {
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        when {
            caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> Connection.OFFLINE
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Connection.WIFI
            else -> Connection.DATA
        }
    }.getOrDefault(Connection.OFFLINE)

    private fun isDownloadedOrQueued(series: String, episode: String): Boolean =
        videoCache.isReady(series, episode) || videoCache.isCaching(series, episode) ||
            appContainer.downloads.tasks.value.any {
                it.status == DownloadStatus.QUEUED &&
                    it.request.seriesId == series && it.request.episodeId == episode
            }

    private fun maybePreloadNextEpisode() {
        if (!playerForeground || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            !videoFrameRendered || preloadPrompt != null
        ) return
        val episode = preloadPolicy.candidate(
            episodeIds, episodeIndex, offlineOnly, playingFromCache,
            stopAfterEpisode = sleepTimer.mode() == PlayerSleepTimer.Mode.AFTER_EPISODE,
        ) ?: return
        if (nextEpisode.hasAttempt) {
            // 预读始终让位给本集缓冲和手动下载。
            if (nextEpisode.isLoading && (loadingWanted || isDownloadedOrQueued(seriesId, episode))) {
                nextEpisode.stopLoading()
            }
            return
        }
        if (userSeeking || loadingWanted || !isClockAdvancing() ||
            playbackHealth.busy(SystemClock.elapsedRealtime()) || SystemClock.elapsedRealtime() < nextNetworkCheckMs ||
            !NextEpisodePolicy.inWindow(activePosition(), activeDuration()) ||
            isDownloadedOrQueued(seriesId, episode)
        ) return
        val connection = currentPreloadNetwork()
        when (preloadPolicy.decide(connection)) {
            Decision.SKIP -> {
                // 正常由状态栏的网络回调立即唤醒，精简 ROM 无回调时才需兜底检查。
                nextNetworkCheckMs = SystemClock.elapsedRealtime() + 10_000L
                return
            }
            Decision.ASK -> {
                if (!locked && gestureMode == GestureMode.NONE && !anyPlayerSheetVisible() && hasWindowFocus()) {
                    askForPreloadData()
                }
                return
            }
            Decision.LOAD -> Unit
        }

        // 下一集重新按设备配置选流，不能把本集的越级授权、降档或故障回退带过去。
        val (kernel, soft) = initialPlaybackPlan()
        val cap = WatchDecodePolicy.effectiveMaxQuality(this, currentQuality, soft)
        val avcOnly = WatchDecodePolicy.shouldForceAvcOnlyInitially(kernel)
        val mode = if (soft) WatchDecodePolicy.VideoCodecMode.SoftwareFirst else WatchDecodePolicy.VideoCodecMode.Default
        val path = HevcFrameHistory.Path(kernel, soft, mode)
        val search = hevcFrames.search(path, cap, recovering = avcOnly, automaticWatch = automaticWatch)
        val target = NextEpisodePreloader.Target(seriesId, episode, cap, avcOnly)
        val generation = playGeneration
        preloadNetwork = connection
        nextEpisode.start(target, connection == Connection.WIFI, stillAllowed = {
            generation == playGeneration && playerForeground && isClockAdvancing() &&
                connection == currentPreloadNetwork() && preloadPolicy.decide(connection) == Decision.LOAD &&
                !isDownloadedOrQueued(target.series, episode)
        }) {
            repo.streamSelection(
                seriesId = target.series, episodeId = target.episode,
                preferAvc = true, avcOnly = avcOnly, maxHeight = cap,
                allowAboveCap = false, allowByteVc2 = true, hevcSearch = search,
            )
        }
    }

    private fun askForPreloadData() {
        val token = playGeneration
        val panel = WatchPanel(this, getText(R.string.next_preload_data_title), showBack = false)
        preloadPrompt = panel
        pauseActive()
        updatePlayPause()
        fun choose(mode: NextEpisodeMode) {
            preloadPolicy = preloadPolicy.copy(mode = mode)
            lifecycleScope.launch {
                withContext(NonCancellable) { settings.setNextEpisodeMode(mode) }
            }
            if (token == playGeneration && playerForeground && !isFinishing &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                playActive()
                updatePlayPause()
            }
        }
        panel.message(getString(R.string.next_preload_data_message, NextEpisodePolicy.DATA_BYTES / 1024))
        panel.actions(getText(R.string.next_preload_data_allow), getText(R.string.next_preload_wifi)) {
            panel.dismiss()
            choose(NextEpisodeMode.ALL)
        }
        panel.setOnCancelListener { choose(NextEpisodeMode.WIFI) }
        panel.setOnDismissListener { preloadPrompt = null }
        panel.show()
    }

    /** 末集过半程：只预取下一季元数据（对照 hongguoTV offerNextSeason）。 */
    private fun maybePrepareSeason() {
        if (!hasActiveEngine() || !playerForeground || offlineOnly) return
        if (episodeIndex != episodeIds.lastIndex) return
        if (seasonPrepared) return
        val duration = activeDuration().takeIf { it > 0 } ?: return
        if (activePosition() < duration / 2) return
        if (!isActivelyPlaying()) return
        seasonPrepared = true
        val token = ++seasonGeneration
        seasonJob?.cancel()
        seasonJob = lifecycleScope.launch {
            val next = runCatching { repo.resolveNextSeason(seriesId, seriesTitle) }.getOrNull()
            if (token != seasonGeneration) return@launch
            nextSeasonWork = next
            if (next != null) {
                binding.seasonBanner.text =
                    getString(R.string.next_season_banner, next.series.title)
                binding.seasonBanner.visibility = if (controlsVisible && !locked) View.VISIBLE else View.GONE
            } else {
                binding.seasonBanner.visibility = View.GONE
            }
            updatePlayPause()
        }
    }

    private fun finishSeasonOrStop() {
        val next = nextSeasonWork
        if (next == null) {
            if (!locked) showControls(autoHide = false)
            return
        }
        val token = seasonGeneration
        setLoadingIndicator(
            visible = true,
            immediate = true,
            phaseOverride = PlayerLoadingPolicy.Phase.NEXT_SEASON,
        )
        showGestureHint(getString(R.string.next_season_loading))
        seasonJob?.cancel()
        seasonJob = lifecycleScope.launch {
            try {
                val detail = repo.detail(next.series.id)
                if (token != seasonGeneration) return@launch
                seriesId = detail.series.id
                seriesTitle = detail.series.title
                seriesTotal = detail.series.episodeCount
                cover = detail.series.cover
                source = detail.series.source
                episodeIds = detail.episodes.map { it.id }
                episodeNumbers = detail.episodes.map { it.number }
                episodeIndex = 0
                startPositionMs = 0L
                nextSeasonWork = null
                seasonPrepared = false
                binding.seasonBanner.visibility = View.GONE
                resetPlaybackRecoveryState()
                resetDanmakuForEpisode()
                resetSeekUi()
                refreshEpisodePicker()
                // loadCurrent 会立刻显示起播「加载中…」
                loadCurrent(LoadOrigin.AUTO_ADVANCE)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (token != seasonGeneration) return@launch
                setLoadingIndicator(visible = false, immediate = true)
                Toast.makeText(
                    this@PlayerActivity,
                    e.message ?: getString(R.string.next_season_failed),
                    Toast.LENGTH_LONG,
                ).show()
                if (!locked) showControls(autoHide = false)
            }
        }
    }

    private fun updateSeekUi(forceAll: Boolean = false) {
        if (!::binding.isInitialized || !hasActiveEngine()) return
        if (userSeeking || scrubTarget != null) return
        val updateFull = forceAll || PlayerPowerPolicy.shouldUpdateFullSeekWidgets(
            foreground = playerForeground,
            controlsVisible = controlsVisible,
            locked = locked,
        )
        val updateMini = forceAll || PlayerPowerPolicy.shouldUpdateMiniProgress(
            foreground = playerForeground,
            controlsVisible = controlsVisible,
            locked = locked,
        )
        if (!updateFull && !updateMini) return
        val duration = activeDuration().takeIf { it > 0L } ?: 0L
        val position = effectivePositionMs(duration)
        val buffered = player?.bufferedPosition?.coerceAtLeast(0L) ?: position
        applySeekWidgets(position = position, duration = duration, buffered = buffered, forceAll = forceAll)
        if (controlsVisible && ijkEngine != null) {
            // IJK 无 isPlaying 回调：进度循环顺带校正播放键，避免偶发不同步
            updatePlayPause()
        }
    }

    private fun resetSeekUi() {
        if (!::binding.isInitialized) return
        applySeekWidgets(position = 0L, duration = 0L, buffered = 0L, forceAll = true)
    }

    private fun markSeekCompleted() {
        if (!::binding.isInitialized) return
        val duration = activeDuration().takeIf { it > 0L } ?: return
        applySeekWidgets(position = duration, duration = duration, buffered = duration, forceAll = true)
    }

    private fun applySeekWidgets(
        position: Long,
        duration: Long,
        buffered: Long,
        forceAll: Boolean = false,
    ) {
        val progress = PlayerSeekTracker.progressPermille(position, duration)
        val secondary = PlayerSeekTracker.progressPermille(maxOf(buffered, position), duration)
        val updateFull = forceAll || PlayerPowerPolicy.shouldUpdateFullSeekWidgets(
            foreground = playerForeground,
            controlsVisible = controlsVisible,
            locked = locked,
        )
        val updateMini = forceAll || PlayerPowerPolicy.shouldUpdateMiniProgress(
            foreground = playerForeground,
            controlsVisible = controlsVisible,
            locked = locked,
        )
        if (updateFull) {
            if (binding.seekBar.progress != progress) binding.seekBar.progress = progress
            if (binding.seekBar.secondaryProgress != secondary) {
                binding.seekBar.secondaryProgress = secondary
            }
            val totalText = formatTime(duration)
            if (binding.timeTotal.text != totalText) binding.timeTotal.text = totalText
            val curText = formatTime(position)
            if (binding.timeCurrent.text != curText) binding.timeCurrent.text = curText
        }
        if (updateMini || updateFull) {
            binding.miniProgress.durationKnown = duration > 0
            if (binding.miniProgress.progress != progress) binding.miniProgress.progress = progress
            if (binding.miniProgress.secondaryProgress != secondary) {
                binding.miniProgress.secondaryProgress = secondary
            }
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val m = totalSec / 60
        val s = totalSec % 60
        return "%d:%02d".format(m, s)
    }

    private fun showGestureHint(text: String, autoHide: Boolean = true) {
        if (gestureMode == GestureMode.BOOST && autoHide) return
        hintJob?.cancel()
        binding.gestureHint.text = text
        binding.gestureHint.visibility = View.VISIBLE
        if (!autoHide) return
        hintJob = lifecycleScope.launch {
            delay(700)
            binding.gestureHint.visibility = View.GONE
        }
    }

    private fun hideGestureHint() {
        hintJob?.cancel()
        binding.gestureHint.visibility = View.GONE
    }

    private var lastHistoryWriteMs = 0L

    /**
     * @param blocking 同步落本地库。返回下层页时 onResume 早于本页 onStop，
     * 必须在 onPause 阻塞写完，否则详情/历史会读到旧进度。
     */
    private fun saveProgress(force: Boolean = false, blocking: Boolean = false) {
        // 投屏进度由投屏服务写入，后台换集时不能用旧播放器的进度覆盖。
        if (casting?.progress != null || !hasActiveEngine()) return
        val episodeId = episodeIds.getOrNull(episodeIndex) ?: return
        val episodeNumber = episodeNumbers.getOrNull(episodeIndex) ?: (episodeIndex + 1)
        val now = System.currentTimeMillis()
        if (!force && now - lastHistoryWriteMs < 5_000L) return
        lastHistoryWriteMs = now
        val duration = activeDuration()
        val position = effectivePositionMs(duration)
        val write: suspend () -> Unit = {
            repo.saveProgress(
                seriesId = seriesId,
                seriesTitle = seriesTitle,
                cover = cover,
                episodeId = episodeId,
                episodeNumber = episodeNumber,
                positionMs = position,
                durationMs = duration,
                source = source,
                episodeCount = knownSeriesTotal(),
                forceCloudSync = force,
            )
        }
        if (blocking) {
            runBlocking {
                runCatching { write() }
            }
        } else {
            lifecycleScope.launch {
                runCatching { write() }
            }
        }
    }

    private fun isWifi(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun releasePlayer(save: Boolean = true) {
        speedUsage?.interrupt()
        continuity.reset()
        playbackHealth.reset()
        lowerOverlayRate = false
        ijkPresented = 0
        if (::reminderOverlay.isInitialized) reminderOverlay.pause()
        cancelGesture()
        userSeeking = false
        scrubTarget = null
        seekTracker.clear()
        progressJob?.cancel()
        progressJob = null
        stopDanmakuDrawLoop()
        flushTimeLockUsageAsync()
        firstFrameWatchJob?.cancel()
        stallWatchJob?.cancel()
        if (save) saveProgress(force = true)
        decodedVideoQuality = 0
        binding.playerView.player = null
        val exo = player
        player = null
        exo?.release()
        val ijk = ijkEngine
        ijkEngine = null
        if (ijk != null) {
            // IJK 引擎拥有并关闭 RemoteVideo
            ijk.release()
            remoteVideo = null
        } else {
            remoteVideo?.close()
            remoteVideo = null
        }
        // 清掉 IJK 矩阵；Media3 缩放由 applyVideoTransform 维持
        binding.ijkTexture.setTransform(android.graphics.Matrix())
        applyVideoTransform()
    }

    override fun onStart() {
        super.onStart()
        playerForeground = true
        casting?.foreground()
        lifecycleScope.launch {
            screenOffContinue = settings.screenOffContinueNow()
            powerController.setContinueEnabled(screenOffContinue)
            syncPlaybackPower()
        }
        syncPlaybackPower()
        if (reloadOnStart && !isFinishing) {
            reloadOnStart = false
            loadCurrent()
            return
        }
        if (hasActiveEngine()) {
            if (isWaitingForMedia() && !stallPaused && stallWatchJob?.isActive != true) {
                activeStreamInfo?.let { watchStall(true, playGeneration, it) }
            }
            if (resumeDanmakuAtPlayback) {
                resumeDanmakuAtPlayback = false
                val position = effectivePositionMs()
                danmakuClock.reset(position)
                binding.danmakuOverlay.seekTo(position)
                binding.danmakuOverlay.setDrawingEnabled(danmakuActive() && binding.discussion.root.visibility != View.VISIBLE)
                if (danmakuActive()) {
                    ensureDanmakuEpisodeBound()
                    tickOnlineDanmakuIfNeeded(position)
                }
            }
            if (progressJob?.isActive != true) startProgressLoop() else wakeProgressLoop()
            updatePlayPause()
            updateSeekUi(forceAll = true)
            wakeDanmakuIfNeeded()
        }
    }

    override fun onPause() {
        if (::volumeSession.isInitialized) volumeSession.cancelGesture()
        speedUsage?.interrupt()
        flushSpeedUsage()
        playbackHealth.interrupt()
        nextEpisode.clear()
        if (::reminderOverlay.isInitialized) reminderOverlay.pause()
        flushTimeLockUsageAsync()
        // 下层 Activity.onResume 早于本页 onStop；此处同步落盘，详情/历史才能读到最新进度。
        saveProgress(force = true, blocking = true)
        super.onPause()
    }

    override fun onStop() {
        continuity.reset()
        val continuePlay = ScreenOffPlaybackPolicy.shouldContinueWhenStopping(
            continueEnabled = screenOffContinue,
            isFinishing = isFinishing,
            isActivelyPlaying = isActivelyPlaying(),
        )
        playerForeground = false
        casting?.background()
        hevcFrames.clear()
        stopDanmakuDrawLoop()
        danmakuSession?.stopFetching()
        resumeDanmakuAtPlayback = continuePlay
        if (continuePlay) binding.danmakuOverlay.setDrawingEnabled(false)
        cancelGesture()
        if (continuePlay) {
            // 息屏续听：不停播、不取消取流；清亮屏锁、持有 PARTIAL_WAKE_LOCK，进度循环切至 2s 低频
            saveProgress(force = true)
            syncPlaybackPower()
            wakeProgressLoop()
            PlayerDiagLog.i("screen-off continue playing")
        } else {
            // 非息屏续听：立即停掉进度轮询，彻底消除退后台/息屏空转耗电
            if (!PlayerPowerPolicy.shouldRunProgressLoopInStop(continuePlay)) {
                progressJob?.cancel()
                progressJob = null
            }
            // 只作废被打断的启动，保留已就绪内核的首帧、缓冲和播完回调。
            val interrupted = ScreenOffPlaybackPolicy.interruptedStart(
                lookupActive = playJob?.isActive == true,
                waitingForFrame = loadingWanted && !videoFrameRendered,
                switchingSeason = loadingPhaseOverride == PlayerLoadingPolicy.Phase.NEXT_SEASON,
            )
            if (interrupted) {
                reloadOnStart = !isFinishing
                playGeneration++
                playJob?.cancel()
                if (!videoFrameRendered && hasActiveEngine()) releasePlayer(save = false)
            }
            playJob = null
            pauseActive()
            saveProgress(force = true)
            // 退后台取消未完成跨季
            seasonGeneration++
            seasonJob?.cancel()
            if (loadingPhaseOverride == PlayerLoadingPolicy.Phase.NEXT_SEASON) {
                setLoadingIndicator(visible = false, immediate = true)
            }
            syncPlaybackPower()
        }
        super.onStop()
    }

    override fun onDestroy() {
        playerForeground = false
        appContainer.prioritizeVideo(playbackToken, false)
        casting?.detach(isFinishing && !isChangingConfigurations)
        nextEpisode.clear()
        cancelLongPressArm()
        playGeneration++
        playJob?.cancel()
        hideControlsJob?.cancel()
        hideUnlockJob?.cancel()
        hintJob?.cancel()
        seasonJob?.cancel()
        offlineDanmakuLoadJob?.cancel()
        loadingShowJob?.cancel()
        loadingProlongedJob?.cancel()
        if (::powerController.isInitialized) powerController.release()
        releasePlayer()
        super.onDestroy()
    }

    companion object {
        private const val WHEEL_LOG_TAG = "HgwWheelScroll"

        private fun unmeteredWifi(manager: ConnectivityManager?): Boolean {
            if (manager == null) return false
            return runCatching {
                val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }.getOrDefault(false)
        }
        private const val EPISODE_WHEEL_DEBOUNCE_MS = 500L

        private const val TAG = PlayerDiagLog.TAG
        /** 锁定后小解锁钮自动隐藏（与普通控件栏相近）。 */
        private const val UNLOCK_CHIP_AUTO_HIDE_MS = 3_200L
        /** 长按临时加速倍率（松手恢复用户倍速）。 */
        private const val LONG_PRESS_BOOST_SPEED = 2.0f
        private const val STATE_LANDSCAPE = "landscape_preferred"
        private const val STATE_RESIZE_MODE = "session_resize_mode"

        const val EXTRA_SERIES_ID = "series_id"
        const val EXTRA_SERIES_TITLE = "series_title"
        const val EXTRA_SERIES_TOTAL = "series_total"
        const val EXTRA_COVER = "cover"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_EPISODE_ID = "episode_id"
        const val EXTRA_EPISODE_NUMBER = "episode_number"
        const val EXTRA_EPISODE_IDS = "episode_ids"
        const val EXTRA_EPISODE_NUMBERS = "episode_numbers"
        const val EXTRA_START_POSITION_MS = "start_position_ms"
        const val EXTRA_OFFLINE_ONLY = "offline_only"
        /** DEBUG：启动后自动打开评论 sheet（仅 BuildConfig.DEBUG）。 */
        const val EXTRA_DEBUG_OPEN_COMMENTS = "debug_open_comments"
        /** DEBUG：评论加载后自动打开首张附图/贴纸全屏（仅 BuildConfig.DEBUG）。 */
        const val EXTRA_DEBUG_OPEN_COMMENT_IMAGE = "debug_open_comment_image"

        private val mediaHttp: OkHttpClient = SharedHttpClients.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
}
