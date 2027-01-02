// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.CancelReservationHint
import com.hongguo.watch.data.FavoriteSyncOutcome
import com.hongguo.watch.data.PendingReservationCandidate
import com.hongguo.watch.data.ReservationSyncOutcome
import com.hongguo.watch.data.XiaoguoAccountBridge
import com.hongguo.watch.data.XiaoguoAccountQueryIntent
import com.hongguo.watch.data.XiaoguoActionPolicy
import com.hongguo.watch.data.XiaoguoGuide
import com.hongguo.watch.data.XiaoguoHistory
import com.hongguo.watch.data.XiaoguoService
import com.hongguo.watch.data.model.AiAnswerSegment
import com.hongguo.watch.data.model.AiRecommendedSeries
import com.hongguo.watch.data.model.AiSearchState
import com.hongguo.watch.data.model.RankReservation
import com.hongguo.watch.data.model.Series
import com.hongguo.watch.data.model.SeriesSource
import com.hongguo.watch.databinding.ActivityXiaoguoBinding
import com.hongguo.watch.upstream.AiSearchPhase
import com.hongguo.watch.upstream.XiaoguoToolAction
import com.hongguo.watch.upstream.XiaoguoToolKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Only user actions submit questions or read past answers. */
class XiaoguoActivity : WatchDisplayActivity() {
    private val container get() = (application as HongguoWatchApp).container
    private lateinit var ui: ActivityXiaoguoBinding
    private val messages = SeriesListAdapter(onClick = ::openTitle)
    private val subject by lazy {
        val title = intent.getStringExtra(TITLE).orEmpty().trim().take(120)
        val episode = intent.getIntExtra(EPISODE, 0)
        if (title.isNotEmpty() && episode > 0) getString(R.string.xiaoguo_context, title, episode) else ""
    }
    private var job: Job? = null
    private var generation = 0
    private var listResetVersion = 0
    private var answerIndex = -1
    private var partial = ""
    private var turnStart = -1
    private var retryQuestion: String? = null
    private var retryActions = -1
    private var localDialogue = false
    private var awaitingPreferenceReply = false
    private var userMoved = false
    private var owner = ""
    private var dialogue: XiaoguoService.Dialogue? = null
    private var lastTitles: List<String> = emptyList()
    private var guideJob: Job? = null
    private var panels: XiaoguoPanels? = null
    private val bridge by lazy {
        XiaoguoAccountBridge(
            account = container.redfruitAccount,
            monitor = container.reservationMonitor,
            repository = container.repository,
            invalidateReservationCache = ReservationsActivity::invalidateCache,
            viewingInterests = container.viewingInterests,
        )
    }
    private fun dp(n: Int) = WatchUi.dp(this, n.toFloat())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityXiaoguoBinding.inflate(layoutInflater)
        setContentView(ui.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        WatchUi.applySafePadding(ui.root, topChrome = ui.toolbar, bottomChrome = ui.composer,
            pillHeight = ui.question.layoutParams.height)
        if (WatchUi.isCompactWatch(this)) fitInputAboveKeyboard()
        WatchToolbarClock(this, ui.toolbarClock)
        WatchUi.fitButtonLabel(ui.title)
        ui.welcome.useWatchScroll(ui.root, cards = WatchUi.useRoundLayout(this),
            roundGroups = listOf(ui.shortcuts, ui.guideCards))
        ui.back.setOnClickListener { leavePage() }
        onBackPressedDispatcher.addCallback(this) { leavePage() }
        ui.history.setOnClickListener { panels?.history() }
        ui.daily.setOnClickListener { ask(getString(R.string.xiaoguo_daily_question)) }
        ui.notify.setOnClickListener { panels?.reminders() }
        ui.recent.setOnClickListener { panels?.recent() }
        ui.preferences.setOnClickListener { startActivity(Intent(this, ViewingInterestsActivity::class.java)) }
        listOf(ui.daily, ui.notify, ui.recent, ui.preferences, ui.send).forEach(WatchUi::fitButtonLabel)
        ui.messages.apply {
            adapter = messages
            layoutManager = watchListLayout(ui.root, conversation = true)
            enableRectangularMotion()
            itemAnimator = null
            addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(view: androidx.recyclerview.widget.RecyclerView, state: Int) {
                    if (state == androidx.recyclerview.widget.RecyclerView.SCROLL_STATE_DRAGGING) userMoved = true
                }
            })
        }
        ui.question.doAfterTextChanged { updateComposer() }
        ui.question.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEND) false else {
                if (job?.isActive != true) ask(ui.question.text.toString())
                true
            }
        }
        ui.send.setOnClickListener {
            if (job?.isActive == true) stopAnswer() else ask(ui.question.text.toString())
        }
        if (!WatchUi.isCompactWatch(this)) {
            ui.greeting.orientation = LinearLayout.VERTICAL
            ui.mark.updateLayoutParams { width = dp(76); height = dp(76) }
            ui.greetingTitle.textSize = 20f
        }
        // In the player the current title and the first prompt should both fit without a swipe.
        ui.greeting.isVisible = subject.isBlank()
        ui.guideMessage.text = if (subject.isBlank()) getString(R.string.xiaoguo_welcome)
            else subject + "\n" + getString(R.string.xiaoguo_context_notice)
        renderGuide(emptyList(), emptyList())
        lifecycleScope.launch {
            container.redfruitAccount.awaitRestored()
            owner = container.redfruitAccount.readerOwner()
            panels = XiaoguoPanels(this@XiaoguoActivity, container, owner, ::openTitle) {
                ui.question.setText(it)
                ui.question.setSelection(ui.question.length())
            }
            val suggest = savedInstanceState == null && intent.getBooleanExtra(SUGGEST, false)
            if (suggest) ask(getString(R.string.xiaoguo_daily_question))
            if (ui.welcome.isVisible) loadGuide()
            container.redfruitAccount.status.collect {
                if (owner != container.redfruitAccount.readerOwner()) finish()
            }
        }
        updateComposer()
    }

    /** Immersive watches draw behind the IME. Some keyboards leave only one line at the top. */
    private fun fitInputAboveKeyboard() {
        val normal = ui.question.layoutParams.height
        val normalSend = ui.send.layoutParams.width
        val location = IntArray(2)
        var keyboard = 0
        var editing = false
        var navigation = 0
        var radius = 0
        fun position() {
            val bar = ui.composer
            if (!bar.isLaidOut) return
            ui.root.getLocationInWindow(location)
            // On Android 11 some full-height IMEs report only the navigation inset.
            // Keep the draft on the remaining top line even when adjustResize did nothing.
            val overlay = editing && keyboard <= maxOf(navigation, dp(56))
            val edge = if (overlay) dp(24) else ui.root.rootView.height - keyboard - location[1]
            val raised = editing && edge in dp(16) until bar.bottom
            ui.toolbar.visibility = if (raised && edge - normal < ui.toolbar.bottom) View.INVISIBLE else View.VISIBLE
            // When raised, the top corners replace the usual bottom safe area. Fit the
            // entire input row on the available chord, including the send button.
            val line = if (raised) minOf(normal, (edge - dp(6)).coerceAtLeast(dp(16))) else normal
            val inset = if (raised) WatchDisplayGeometry.cornerSideInset(radius, edge - line) + dp(2) else 0
            val left = (inset - bar.left - location[0]).coerceAtLeast(0)
            val right = (bar.right + location[0] + inset - ui.root.rootView.width).coerceAtLeast(0)
            if (bar.paddingLeft != left || bar.paddingRight != right) {
                bar.setPadding(left, bar.paddingTop, right, bar.paddingBottom)
            }
            val buttonWidth = if (raised && bar.width - left - right < dp(130)) dp(32) else normalSend
            if (ui.question.layoutParams.height != line) {
                ui.question.updateLayoutParams { height = line }
            }
            if (ui.send.layoutParams.height != line || ui.send.layoutParams.width != buttonWidth) {
                ui.send.updateLayoutParams {
                    height = line
                    width = buttonWidth
                }
            }
            // 欢迎页和消息列表共用向两侧展开的圆屏容器。收起键盘时仍要保留卡片的绘制宽度。
            ui.root.clipToPadding = !raised && !ui.messages.hasRoundCards()
            bar.translationY = if (raised) (edge - bar.bottom).toFloat() else 0f
        }
        ui.composer.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> position() }
        ViewCompat.setOnApplyWindowInsetsListener(ui.composer) { _, insets ->
            val wasEditing = editing
            editing = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (wasEditing && !editing) {
                // A dismissed keyboard must not reopen when the task returns from Home.
                // Keep the user's draft and let the next tap reopen the editor.
                if (ui.question.hasFocus() && hasWindowFocus()) ui.question.clearFocus()
                WatchUi.restoreImmersiveOnFocus(window)
            }
            val size = WatchUi.windowSize(this)
            val shortEdge = minOf(size.x, size.y)
            radius = when {
                WatchUi.useRoundLayout(this) -> shortEdge / 2
                else -> WatchUi.roundedCornerRadius(insets, upper = true).takeIf { it > 0 }
                    ?: maxOf(WatchDisplayGeometry.fallbackCornerRadius(size.x, size.y, false, true),
                        WatchDisplayGeometry.rectangularRadius(shortEdge, 0))
            }
            navigation = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars()).bottom
            keyboard = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            position()
            insets
        }
        ViewCompat.requestApplyInsets(ui.composer)
    }

    private fun leavePage() {
        if (ui.messages.isVisible && subject.isEmpty() && !intent.getBooleanExtra(SUGGEST, false)) {
            stopAnswer()
            listResetVersion++
            ui.messages.isVisible = false
            ui.welcome.isVisible = true
            turnStart = -1
            retryQuestion = null
            retryActions = -1
            localDialogue = false
            awaitingPreferenceReply = false
            lastTitles = emptyList()
            dialogue = null
            ui.question.setHint(R.string.xiaoguo_hint)
        } else finish()
    }

    private fun loadGuide() {
        if (guideJob?.isActive == true || subject.isNotBlank()) return
        guideJob = lifecycleScope.launch {
            val local = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val cache = container.homeFeedCache
                (cache.read("recommend")?.items.orEmpty() + cache.readPicks()).distinctBy { it.id }.take(3)
            }
            renderGuide(emptyList(), local)
            if (isNetworkOffline()) return@launch
            val thread = XiaoguoService.Dialogue(owner).also { dialogue = it }
            val sections = try {
                withTimeoutOrNull(12_000) { container.xiaoguo.guide(thread) }.orEmpty()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) { emptyList() }
            if (sections.isNotEmpty() && ui.welcome.isVisible && ui.welcome.scrollY == 0) renderGuide(sections, local)
        }
    }

    private fun renderGuide(sections: List<XiaoguoGuide>, local: List<Series>) {
        ui.guideCards.removeAllViews()
        fun section(title: String, labels: List<String>, action: (Int) -> Unit) {
            if (labels.isEmpty()) return
            val inset = dp(4)
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_watch_surface)
                setPadding(inset, dp(5), inset, dp(3))
            }
            card.addView(TextView(this).apply {
                text = title
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(getColor(R.color.watch_rose))
                setPadding(inset, dp(2), inset, dp(3))
            }, -1, -2)
            labels.take(4).forEachIndexed { i, label ->
                card.addView(TextView(this).apply {
                    text = label
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    minHeight = dp(34)
                    includeFontPadding = false
                    gravity = Gravity.CENTER_VERTICAL
                    textSize = 12f
                    setTextColor(getColor(R.color.text_primary))
                    setBackgroundResource(R.drawable.bg_watch_action_press)
                    setPadding(inset, inset, inset, inset)
                    isFocusable = true
                    setOnClickListener { action(i) }
                }, -1, -2)
            }
            ui.guideCards.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        }
        if (subject.isNotBlank()) {
            ui.shortcuts.isVisible = false
            val prompts = listOf("这集讲了什么？", "主要人物是什么关系？", "结局是什么？（含剧透）", "还有哪些相似的剧？")
            section(getString(R.string.xiaoguo_about_show), prompts) { ask(prompts[it]) }
            return
        }
        val defaultPrompts = listOf("推荐三部古装悬疑短剧", "想看轻松一点的喜剧", "找一部主角重生的漫剧")
        val quickAccountPrompts = listOf(
            "我预约的剧有没有新上线的",
            "找回我最近在看的短剧",
            "帮我调整我的偏好",
            "给我推荐三部新热剧",
        )
        section(getString(R.string.xiaoguo_quick_tools), quickAccountPrompts) { ask(quickAccountPrompts[it]) }
        if (sections.isEmpty()) {
            section(getString(R.string.xiaoguo_picks), defaultPrompts) { ask(defaultPrompts[it]) }
        }
        sections.forEach { group ->
            section(group.title, group.questions) { i ->
                // A server suggestion is inert text. The user can inspect/edit it before sending.
                ui.question.setText(group.questions[i])
                ui.question.setSelection(ui.question.length())
            }
        }
        if (sections.none { it.title.contains("速递") }) {
            section(getString(R.string.xiaoguo_hot), local.map { it.title }) { openTitle(local[it]) }
        }
    }

    private fun openTitle(series: Series) {
        lifecycleScope.launch {
            if (container.timeLock.isBlocked()) {
                TimeLockGate.showLockDialog(this@XiaoguoActivity, container.timeLock)
                return@launch
            }
            val reservation = series.rankReservation
            startActivity(Intent(this@XiaoguoActivity, DetailActivity::class.java).apply {
                putExtra(DetailActivity.EXTRA_SERIES_ID, series.id)
                putExtra(DetailActivity.EXTRA_SERIES_TITLE, series.title)
                if (series.cover.isNotBlank()) putExtra(DetailActivity.EXTRA_COVER, series.cover)
                if (series.description.isNotBlank()) putExtra(DetailActivity.EXTRA_INTRO, series.description)
                if (reservation != null) {
                    putExtra(DetailActivity.EXTRA_EXPLICITLY_UPCOMING, true)
                    putExtra(DetailActivity.EXTRA_SUBSCRIBE_ITEM_ID, reservation.itemId)
                    reservation.itemType?.let { putExtra(DetailActivity.EXTRA_SUBSCRIBE_ITEM_TYPE, it) }
                    putExtra(DetailActivity.EXTRA_RESERVED, container.reservationMonitor.isTracked(series.id))
                    if (reservation.hint.isNotBlank()) {
                        putExtra(DetailActivity.EXTRA_UPCOMING_HINT, reservation.hint)
                    }
                }
            })
        }
    }

    private fun openReservationsComing() {
        startActivity(
            Intent(this, ReservationsActivity::class.java)
                .putExtra(ReservationsActivity.EXTRA_INITIAL_TAB, "COMING"),
        )
    }

    private fun updateComposer() {
        val running = job?.isActive == true
        ui.send.setText(if (running) R.string.xiaoguo_stop else R.string.xiaoguo_send)
        ui.send.isEnabled = running || ui.question.text.isNotBlank()
        ui.send.alpha = if (ui.send.isEnabled) 1f else .5f
    }

    private fun ask(raw: String) {
        val question = raw.trim().take(300)
        if (question.isEmpty() || job?.isActive == true) return
        if (owner.isEmpty() || owner != container.redfruitAccount.readerOwner()) {
            Toast.makeText(this, R.string.xiaoguo_preparing, Toast.LENGTH_SHORT).show()
            return
        }
        if (isNetworkOffline()) {
            Toast.makeText(this, R.string.watch_no_network, Toast.LENGTH_SHORT).show()
            return
        }
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(ui.question.windowToken, 0)
        ui.question.clearFocus()
        if (ui.question.text.toString().trim() == question) ui.question.setText("")
        ui.question.setHint(R.string.xiaoguo_continue)
        guideJob?.cancel()
        ui.welcome.isVisible = false
        ui.messages.isVisible = true
        val replace = retryQuestion == question && turnStart >= 0 && answerIndex == turnStart + 1
        if (replace) messages.removeAnswerTail(answerIndex)
        else if (retryActions >= 0) messages.removeAnswerTail(retryActions)
        retryQuestion = null
        retryActions = -1
        // Bound the number of retained views/cover references during lengthy watch sessions.
        if (turnStart < 0) {
            listResetVersion++
            messages.submit(emptyList())
        } else if (!replace && messages.itemCount >= 100) {
            val recent = messages.snapshotRows().takeLast(50)
            val start = recent.indexOfFirst { it is HomeRow.AiSummary && it.question }
            listResetVersion++
            messages.submit(if (start < 0) emptyList() else recent.drop(start))
        }
        val token = ++generation
        val resetVersion = listResetVersion
        if (!replace) turnStart = messages.itemCount
        answerIndex = turnStart + 1
        userMoved = false
        partial = ""
        messages.appendRows(buildList {
            if (!replace) add(HomeRow.AiSummary(getString(R.string.xiaoguo_question), question,
                expanded = true, question = true))
            add(HomeRow.AiSummary(getString(R.string.xiaoguo_thinking), "", loading = true, expanded = true))
        })
        scrollTo(turnStart)
        val prompt = when {
            subject.isNotEmpty() -> XiaoQuestion.forEpisode(subject, question)
            else -> XiaoQuestion.followUp(lastTitles, question)
        }
        val thread = dialogue ?: XiaoguoService.Dialogue(owner).also { dialogue = it }
        localDialogue = owner != "guest" && thread.visitorFallback
        val accountIntent = if (owner != "guest") {
            XiaoguoActionPolicy.detectAccountQueryIntent(question, awaitingPreferenceReply)
        } else null
        job = lifecycleScope.launch {
            var latest: AiSearchState? = null
            try {
                if (accountIntent != null && owner != "guest") {
                    val isVisitorFallback = try {
                        withTimeoutOrNull(10_000L) { container.xiaoguo.ensureSession(thread) } ?: thread.visitorFallback
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        thread.visitorFallback
                    }
                    if (token != generation) return@launch
                    localDialogue = owner != "guest" && isVisitorFallback
                    if (isVisitorFallback) {
                        answerFromRealAccount(accountIntent, question, token, resetVersion)
                        return@launch
                    }
                }
                awaitingPreferenceReply = false
                val finished = withTimeoutOrNull(34_000L) {
                    container.xiaoguo.ask(thread, prompt).collect { update ->
                        if (token != generation) return@collect
                        localDialogue = owner != "guest" && thread.visitorFallback
                        latest = update
                        if (update.summary.isNotBlank()) partial = update.summary
                        if (update.phase == AiSearchPhase.STREAMING && partial.isNotBlank()) {
                            messages.updateAnswer(answerIndex, answer(loading = true))
                        }
                    }
                    true
                } == true
                if (token != generation) return@launch
                localDialogue = owner != "guest" && thread.visitorFallback
                val state = latest
                val items = state?.items.orEmpty()
                val toolActions = state?.toolActions.orEmpty()
                val segments = state?.segments.orEmpty()
                val error = when {
                    !finished -> getString(R.string.xiaoguo_timelimit)
                    !state?.errorMessage.isNullOrBlank() -> state?.errorMessage.orEmpty()
                    partial.isBlank() && items.isEmpty() && toolActions.isEmpty() -> getString(R.string.xiaoguo_unavailable)
                    else -> ""
                }
                if (partial.isBlank() && items.isNotEmpty()) {
                    partial = getString(R.string.xiaoguo_card_heading, items.size)
                } else if (partial.isBlank() && toolActions.isNotEmpty()) {
                    partial = getString(R.string.xiaoguo_action_heading)
                }
                if (error.isBlank() && items.isNotEmpty()) lastTitles = items.map { it.series.title }
                val interleaved = error.isBlank() &&
                    segments.any { it is AiAnswerSegment.Cards } &&
                    (segments.count { it is AiAnswerSegment.Text } >= 2 ||
                        segments.any { it is AiAnswerSegment.Cards && it.heading.isNotBlank() })
                val firstText = if (interleaved) {
                    (segments.firstOrNull() as? AiAnswerSegment.Text)?.text.orEmpty()
                } else ""
                if (interleaved && firstText.isNotBlank()) {
                    messages.updateAnswer(answerIndex, answer(bodyOverride = firstText))
                } else {
                    messages.updateAnswer(answerIndex, answer(note = error))
                }
                val handledReserveIds = mutableSetOf<String>()
                if (error.isBlank()) {
                    appendToolActionRows(
                        actions = toolActions,
                        visitorFallback = owner != "guest" && thread.visitorFallback,
                        resetVersion = resetVersion,
                        handledReserveIds = handledReserveIds,
                    )
                    if (owner != "guest" && thread.visitorFallback &&
                        XiaoguoActionPolicy.hasUnbridgedCloudClaim(partial, toolActions)
                    ) {
                        messages.appendRows(
                            listOf(
                                HomeRow.AiSummary(
                                    title = getString(R.string.xiaoguo_sync_reserve_failed_title),
                                    summary = getString(R.string.xiaoguo_unbridged_notice_body),
                                    actionLabel = getString(R.string.xiaoguo_sync_action_open_reservations),
                                    onAction = ::openReservationsComing,
                                    expanded = true,
                                ),
                            ),
                        )
                    }
                }
                if (interleaved) {
                    val startIdx = if (firstText.isNotBlank()) 1 else 0
                    var prevText = firstText
                    for (seg in segments.drop(startIdx)) {
                        when (seg) {
                            is AiAnswerSegment.Text -> {
                                prevText = seg.text
                                messages.appendRows(
                                    listOf(HomeRow.AiSummary(title = "", summary = seg.text, expanded = true)),
                                )
                            }
                            is AiAnswerSegment.Cards -> {
                                if (seg.heading.isNotBlank()) {
                                    messages.appendRows(listOf(HomeRow.Header(title = seg.heading)))
                                }
                                for (item in seg.items) {
                                    val dupInProse = item.reason.isNotBlank() && (
                                        prevText.contains(item.series.title) ||
                                            prevText.contains(item.reason.take(16))
                                        )
                                    val cardReason = if (dupInProse) "" else item.reason
                                    messages.appendRows(listOf(HomeRow.AiResult(item.series, cardReason)))
                                    if (item.upcoming && item.series.id !in handledReserveIds) {
                                        handledReserveIds += item.series.id
                                        appendUpcomingReserveRow(item, question, resetVersion)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    for (item in items) {
                        messages.appendRows(listOf(HomeRow.AiResult(item.series, item.reason)))
                        if (error.isBlank() && item.upcoming && item.series.id !in handledReserveIds) {
                            handledReserveIds += item.series.id
                            appendUpcomingReserveRow(item, question, resetVersion)
                        }
                    }
                }
                if (error.isBlank() && handledReserveIds.isEmpty()) {
                    XiaoguoActionPolicy.detectCancelReservationIntent(question, partial)?.let { hint ->
                        appendCancelFallbackRow(hint, resetVersion)
                    }
                }
                if (error.isNotEmpty()) {
                    dialogue = null
                    showRetry(question, token)
                } else {
                    messages.appendRows(state?.suggestions.orEmpty().map { HomeRow.AiPrompt(it, ::ask) })
                }
                if (!userMoved) scrollTo(answerIndex)
                if (error.isBlank() && thread.usesVisitorChat && partial.isNotBlank()) {
                    val history = XiaoguoHistory.Entry(if (subject.isEmpty()) question else "$subject · $question", partial)
                    lifecycleScope.launch {
                        try {
                            container.xiaoguoHistory.add(owner, history)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            Toast.makeText(this@XiaoguoActivity, R.string.xiaoguo_history_save_error, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                if (token == generation && !isFinishing && !isDestroyed) {
                    messages.updateAnswer(answerIndex, answer(note = getString(R.string.xiaoguo_stopped)))
                    showRetry(question, token)
                }
                throw cancel
            } finally {
                if (token == generation) {
                    job = null
                    updateComposer()
                }
            }
        }
        updateComposer()
    }

    private fun appendToolActionRows(
        actions: List<XiaoguoToolAction>,
        visitorFallback: Boolean,
        resetVersion: Int,
        handledReserveIds: MutableSet<String>,
    ) {
        for (action in actions) {
            if (action.autoExecuted) {
                if (!action.serverSucceeded) continue
                when (action.kind) {
                    XiaoguoToolKind.RESERVE_SERIES, XiaoguoToolKind.UNRESERVE_SERIES -> {
                        if (action.seriesId.isBlank()) continue
                        handledReserveIds += action.seriesId
                        val subscribe = action.kind == XiaoguoToolKind.RESERVE_SERIES
                        val rowIndex = messages.itemCount
                        val label = action.title.ifBlank { "剧集 ${action.seriesId}" }
                        messages.appendRows(
                            listOf(
                                HomeRow.AiSummary(
                                    title = getString(R.string.xiaoguo_sync_reserve_working_title),
                                    summary = getString(
                                        if (subscribe) R.string.xiaoguo_sync_reserve_working_body
                                        else R.string.xiaoguo_sync_unreserve_working_body,
                                        label,
                                    ),
                                    loading = true,
                                    expanded = true,
                                ),
                            ),
                        )
                        runReservationBridge(
                            rowIndex = rowIndex,
                            resetVersion = resetVersion,
                            seriesId = action.seriesId,
                            title = label,
                            cover = action.cover,
                            expectedText = "",
                            preferredItemType = action.subscribeItemType,
                            subscribe = subscribe,
                            alreadyExecutedOnAccount = owner != "guest" && !visitorFallback,
                        )
                    }
                    XiaoguoToolKind.COLLECT_SERIES, XiaoguoToolKind.UNCOLLECT_SERIES -> {
                        if (action.seriesId.isBlank() || !visitorFallback) continue
                        val add = action.kind == XiaoguoToolKind.COLLECT_SERIES
                        val rowIndex = messages.itemCount
                        val label = action.title.ifBlank { "剧集 ${action.seriesId}" }
                        messages.appendRows(
                            listOf(
                                HomeRow.AiSummary(
                                    title = if (add) "同步收藏" else "同步取消收藏",
                                    summary = "正在处理《$label》…",
                                    loading = true,
                                    expanded = true,
                                ),
                            ),
                        )
                        runFavoriteBridge(rowIndex, resetVersion, action.seriesId, label, action.cover, add)
                    }
                    XiaoguoToolKind.ADJUST_PREFERENCE -> {
                        if (!visitorFallback) continue
                        messages.appendRows(
                            listOf(
                                HomeRow.AiSummary(
                                    title = "偏好未同步",
                                    summary = "网页扫码本机对话无法自动修改云端偏好，点右侧可直接调整。",
                                    actionLabel = getString(R.string.xiaoguo_preferences),
                                    onAction = { startActivity(Intent(this, ViewingInterestsActivity::class.java)) },
                                    expanded = true,
                                ),
                            ),
                        )
                    }
                    XiaoguoToolKind.FOLLOW_ACTOR, XiaoguoToolKind.LIKE_EPISODE, XiaoguoToolKind.OTHER -> {
                        if (!visitorFallback) continue
                        messages.appendRows(
                            listOf(
                                HomeRow.AiSummary(
                                    title = getString(R.string.xiaoguo_sync_reserve_failed_title),
                                    summary = "当前为网页扫码本机对话，该操作不会同步到红果账号；如需云端联动可改用手机号登录。",
                                    actionLabel = getString(R.string.account_sync_title),
                                    onAction = { startActivity(Intent(this, AccountSyncActivity::class.java)) },
                                    expanded = true,
                                ),
                            ),
                        )
                    }
                }
            } else {
                // Interactive button (`tool_info`)
                when (action.kind) {
                    XiaoguoToolKind.RESERVE_SERIES, XiaoguoToolKind.UNRESERVE_SERIES -> {
                        if (action.seriesId.isBlank()) continue
                        handledReserveIds += action.seriesId
                        val subscribe = action.kind == XiaoguoToolKind.RESERVE_SERIES
                        val label = action.title.ifBlank { "剧集 ${action.seriesId}" }
                        val rowIndex = messages.itemCount
                        messages.appendRows(
                            listOf(
                                HomeRow.AiSummary(
                                    title = if (subscribe) "预约新剧" else "取消预约",
                                    summary = "《$label》",
                                    actionLabel = if (subscribe) getString(R.string.reservations_action_subscribe) else "取消预约",
                                    onAction = {
                                        updateRowIfCurrent(
                                            rowIndex,
                                            resetVersion,
                                            HomeRow.AiSummary(
                                                title = getString(R.string.xiaoguo_sync_reserve_working_title),
                                                summary = getString(
                                                    if (subscribe) R.string.xiaoguo_sync_reserve_working_body
                                                    else R.string.xiaoguo_sync_unreserve_working_body,
                                                    label,
                                                ),
                                                loading = true,
                                                expanded = true,
                                            ),
                                        )
                                        runReservationBridge(
                                            rowIndex = rowIndex,
                                            resetVersion = resetVersion,
                                            seriesId = action.seriesId,
                                            title = label,
                                            cover = action.cover,
                                            expectedText = "",
                                            preferredItemType = action.subscribeItemType,
                                            subscribe = subscribe,
                                            alreadyExecutedOnAccount = false,
                                        )
                                    },
                                    expanded = true,
                                ),
                            ),
                        )
                    }
                    XiaoguoToolKind.COLLECT_SERIES, XiaoguoToolKind.UNCOLLECT_SERIES -> {
                        if (action.seriesId.isBlank()) continue
                        val add = action.kind == XiaoguoToolKind.COLLECT_SERIES
                        val label = action.title.ifBlank { "剧集 ${action.seriesId}" }
                        val rowIndex = messages.itemCount
                        messages.appendRows(
                            listOf(
                                HomeRow.AiSummary(
                                    title = if (add) "收藏短剧" else "取消收藏",
                                    summary = "《$label》",
                                    actionLabel = if (add) "收藏" else "取消收藏",
                                    onAction = {
                                        updateRowIfCurrent(
                                            rowIndex,
                                            resetVersion,
                                            HomeRow.AiSummary(
                                                title = if (add) "正在收藏" else "正在取消收藏",
                                                summary = "《$label》",
                                                loading = true,
                                                expanded = true,
                                            ),
                                        )
                                        runFavoriteBridge(rowIndex, resetVersion, action.seriesId, label, action.cover, add)
                                    },
                                    expanded = true,
                                ),
                            ),
                        )
                    }
                    XiaoguoToolKind.ADJUST_PREFERENCE -> {
                        messages.appendRows(
                            listOf(
                                HomeRow.AiSummary(
                                    title = getString(R.string.interests_title),
                                    summary = "前往看剧偏好页面调整你的推荐标签",
                                    actionLabel = action.buttonText.ifBlank { getString(R.string.xiaoguo_preferences) },
                                    onAction = { startActivity(Intent(this, ViewingInterestsActivity::class.java)) },
                                    expanded = true,
                                ),
                            ),
                        )
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun appendUpcomingReserveRow(item: AiRecommendedSeries, question: String, resetVersion: Int) {
        val series = item.series
        val reservation = series.rankReservation
        val rowIndex = messages.itemCount
        val initialReserved = container.reservationMonitor.isTracked(series.id) ||
            (question.contains("取消预约") && item.subscribed)
        fun renderToggleRow(currentlyReserved: Boolean, statusNote: String = "") {
            val nextSubscribe = !currentlyReserved
            val detail = listOf(
                "《${series.title}》",
                reservation?.hint.orEmpty(),
                statusNote,
            ).filter { it.isNotBlank() }.joinToString(" · ")
            updateRowOrAppend(
                rowIndex = rowIndex,
                resetVersion = resetVersion,
                row = HomeRow.AiSummary(
                    title = if (currentlyReserved) "已预约" else "预约新剧",
                    summary = detail,
                    actionLabel = if (currentlyReserved) "取消预约" else getString(R.string.reservations_action_subscribe),
                    onAction = {
                        updateRowIfCurrent(
                            rowIndex,
                            resetVersion,
                            HomeRow.AiSummary(
                                title = getString(R.string.xiaoguo_sync_reserve_working_title),
                                summary = getString(
                                    if (nextSubscribe) R.string.xiaoguo_sync_reserve_working_body
                                    else R.string.xiaoguo_sync_unreserve_working_body,
                                    series.title,
                                ),
                                loading = true,
                                expanded = true,
                            ),
                        )
                        runReservationBridge(
                            rowIndex = rowIndex,
                            resetVersion = resetVersion,
                            seriesId = series.id,
                            title = series.title,
                            cover = series.cover,
                            expectedText = reservation?.hint.orEmpty(),
                            preferredItemType = reservation?.itemType ?: 0,
                            subscribe = nextSubscribe,
                            alreadyExecutedOnAccount = false,
                        )
                    },
                    expanded = true,
                ),
            )
        }
        renderToggleRow(initialReserved)
    }

    private fun appendCancelFallbackRow(hint: CancelReservationHint, resetVersion: Int) {
        fun cancelActionRow(rowIndex: Int, candidate: PendingReservationCandidate): HomeRow.AiSummary {
            val detail = listOf("《${candidate.title}》", candidate.expectedText)
                .filter { it.isNotBlank() }
                .joinToString(" · ")
            return HomeRow.AiSummary(
                title = "取消预约",
                summary = detail,
                actionLabel = "取消预约",
                onAction = {
                    updateRowIfCurrent(
                        rowIndex,
                        resetVersion,
                        HomeRow.AiSummary(
                            title = getString(R.string.xiaoguo_sync_reserve_working_title),
                            summary = getString(R.string.xiaoguo_sync_unreserve_working_body, candidate.title),
                            loading = true,
                            expanded = true,
                        ),
                    )
                    runReservationBridge(
                        rowIndex = rowIndex,
                        resetVersion = resetVersion,
                        seriesId = candidate.seriesId,
                        title = candidate.title,
                        cover = candidate.cover,
                        expectedText = candidate.expectedText,
                        preferredItemType = candidate.itemType,
                        subscribe = false,
                        alreadyExecutedOnAccount = false,
                    )
                },
                expanded = true,
            )
        }

        val localMatch = bridge.findLocalPendingReservation(hint.targetTitle)
        if (localMatch != null) {
            val rowIndex = messages.itemCount
            messages.appendRows(listOf(cancelActionRow(rowIndex, localMatch)))
            return
        }

        val currentOwner = owner
        if (hint.targetTitle.isNotBlank() && currentOwner != "guest" && container.redfruitAccount.hasCloudSession()) {
            val rowIndex = messages.itemCount
            messages.appendRows(
                listOf(
                    HomeRow.AiSummary(
                        title = "核对预约",
                        summary = "正在待上线预约中查找《${hint.targetTitle}》…",
                        loading = true,
                        expanded = true,
                    ),
                ),
            )
            lifecycleScope.launch {
                val cloudMatch = withTimeoutOrNull(6_000L) {
                    bridge.findCloudPendingReservation(currentOwner, hint.targetTitle)
                }
                if (isFinishing || isDestroyed || currentOwner != container.redfruitAccount.readerOwner()) return@launch
                val replacement = if (cloudMatch != null) {
                    cancelActionRow(rowIndex, cloudMatch)
                } else {
                    HomeRow.AiSummary(
                        title = "我的预约",
                        summary = "待上线预约中未找到《${hint.targetTitle}》，可前往「我的 → 预约」核对",
                        actionLabel = getString(R.string.xiaoguo_sync_action_open_reservations),
                        onAction = ::openReservationsComing,
                        expanded = true,
                    )
                }
                updateRowIfCurrent(rowIndex, resetVersion, replacement)
            }
            return
        }

        if (hint.promisesButton) {
            val summary = if (hint.targetTitle.isNotBlank()) {
                "待上线预约中未找到《${hint.targetTitle}》，可前往「我的 → 预约」核对"
            } else {
                "可前往「我的 → 预约」管理已预约剧集"
            }
            messages.appendRows(
                listOf(
                    HomeRow.AiSummary(
                        title = "我的预约",
                        summary = summary,
                        actionLabel = getString(R.string.xiaoguo_sync_action_open_reservations),
                        onAction = ::openReservationsComing,
                        expanded = true,
                    ),
                ),
            )
        }
    }

    private fun runReservationBridge(
        rowIndex: Int,
        resetVersion: Int,
        seriesId: String,
        title: String,
        cover: String,
        expectedText: String,
        preferredItemType: Int,
        subscribe: Boolean,
        alreadyExecutedOnAccount: Boolean,
    ) {
        val currentOwner = owner
        lifecycleScope.launch {
            val outcome = try {
                withTimeoutOrNull(20_000L) {
                    bridge.syncReservation(
                        owner = currentOwner,
                        seriesId = seriesId,
                        title = title,
                        cover = cover,
                        expectedText = expectedText,
                        preferredItemType = preferredItemType,
                        subscribe = subscribe,
                        alreadyExecutedOnAccount = alreadyExecutedOnAccount,
                    )
                } ?: ReservationSyncOutcome.Unverified("核对超时，请到「新剧预约」刷新确认")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                ReservationSyncOutcome.Failed(error.message?.takeIf { it.isNotBlank() } ?: getString(R.string.error_generic))
            }
            if (isFinishing || isDestroyed || currentOwner != container.redfruitAccount.readerOwner()) return@launch
            val row = when (outcome) {
                is ReservationSyncOutcome.ConfirmedCloud -> HomeRow.AiSummary(
                    title = getString(
                        if (outcome.subscribed) R.string.xiaoguo_sync_reserve_ok_title
                        else R.string.xiaoguo_sync_unreserve_ok_title,
                    ),
                    summary = getString(
                        if (outcome.subscribed) R.string.xiaoguo_sync_reserve_ok_body
                        else R.string.xiaoguo_sync_unreserve_ok_body,
                        title,
                    ),
                    actionLabel = getString(R.string.xiaoguo_sync_action_open_reservations),
                    onAction = ::openReservationsComing,
                    expanded = true,
                )
                is ReservationSyncOutcome.LocalOnly -> HomeRow.AiSummary(
                    title = getString(
                        if (outcome.subscribed) R.string.xiaoguo_sync_reserve_local_title
                        else R.string.xiaoguo_sync_unreserve_local_title,
                    ),
                    summary = getString(
                        if (outcome.subscribed) R.string.xiaoguo_sync_reserve_local_body
                        else R.string.xiaoguo_sync_unreserve_local_body,
                        title,
                    ),
                    actionLabel = getString(R.string.xiaoguo_sync_action_open_reservations),
                    onAction = ::openReservationsComing,
                    expanded = true,
                )
                is ReservationSyncOutcome.Unverified -> HomeRow.AiSummary(
                    title = getString(R.string.xiaoguo_sync_reserve_unverified_title),
                    summary = "《$title》：${outcome.reason}",
                    actionLabel = getString(R.string.xiaoguo_sync_action_retry),
                    onAction = {
                        updateRowIfCurrent(
                            rowIndex,
                            resetVersion,
                            HomeRow.AiSummary(
                                title = getString(R.string.xiaoguo_sync_reserve_working_title),
                                summary = getString(
                                    if (subscribe) R.string.xiaoguo_sync_reserve_working_body
                                    else R.string.xiaoguo_sync_unreserve_working_body,
                                    title,
                                ),
                                loading = true,
                                expanded = true,
                            ),
                        )
                        runReservationBridge(
                            rowIndex, resetVersion, seriesId, title, cover, expectedText, preferredItemType,
                            subscribe, alreadyExecutedOnAccount = false,
                        )
                    },
                    expanded = true,
                )
                is ReservationSyncOutcome.Failed -> HomeRow.AiSummary(
                    title = getString(R.string.xiaoguo_sync_reserve_failed_title),
                    summary = "《$title》：${outcome.reason}",
                    actionLabel = getString(
                        if (outcome.authRequired) R.string.xiaoguo_sync_action_login
                        else R.string.xiaoguo_sync_action_retry,
                    ),
                    onAction = if (outcome.authRequired) {
                        { startActivity(Intent(this@XiaoguoActivity, AccountSyncActivity::class.java)) }
                    } else {
                        {
                            updateRowIfCurrent(
                                rowIndex,
                                resetVersion,
                                HomeRow.AiSummary(
                                    title = getString(R.string.xiaoguo_sync_reserve_working_title),
                                    summary = getString(
                                        if (subscribe) R.string.xiaoguo_sync_reserve_working_body
                                        else R.string.xiaoguo_sync_unreserve_working_body,
                                        title,
                                    ),
                                    loading = true,
                                    expanded = true,
                                ),
                            )
                            runReservationBridge(
                                rowIndex, resetVersion, seriesId, title, cover, expectedText, preferredItemType,
                                subscribe, alreadyExecutedOnAccount = false,
                            )
                        }
                    },
                    expanded = true,
                )
            }
            updateRowIfCurrent(rowIndex, resetVersion, row)
        }
    }

    private fun runFavoriteBridge(
        rowIndex: Int,
        resetVersion: Int,
        seriesId: String,
        title: String,
        cover: String,
        add: Boolean,
    ) {
        val currentOwner = owner
        lifecycleScope.launch {
            val outcome = try {
                bridge.syncFavorite(currentOwner, seriesId, title, cover, add)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                FavoriteSyncOutcome.Failed(error.message?.takeIf { it.isNotBlank() } ?: getString(R.string.error_generic))
            }
            if (isFinishing || isDestroyed || currentOwner != container.redfruitAccount.readerOwner()) return@launch
            val row = when (outcome) {
                is FavoriteSyncOutcome.Done -> HomeRow.AiSummary(
                    title = if (outcome.added) "已收藏" else "已取消收藏",
                    summary = when {
                        outcome.cloudAutoSync -> "《$title》已更新，将同步到红果账号收藏"
                        currentOwner == "guest" -> "《$title》已更新到本机收藏"
                        else -> "《$title》已更新到本机收藏（未开启自动同步）"
                    },
                    actionLabel = "打开详情",
                    onAction = { openTitle(Series(seriesId, title, cover)) },
                    expanded = true,
                )
                is FavoriteSyncOutcome.Failed -> HomeRow.AiSummary(
                    title = if (add) "收藏失败" else "取消收藏失败",
                    summary = "《$title》：${outcome.reason}",
                    actionLabel = getString(R.string.xiaoguo_sync_action_retry),
                    onAction = { runFavoriteBridge(rowIndex, resetVersion, seriesId, title, cover, add) },
                    expanded = true,
                )
            }
            updateRowIfCurrent(rowIndex, resetVersion, row)
        }
    }

    private fun updateRowOrAppend(rowIndex: Int, resetVersion: Int, row: HomeRow.AiSummary) {
        if (resetVersion != listResetVersion) return
        if (rowIndex == messages.itemCount) {
            messages.appendRows(listOf(row))
        } else {
            messages.updateAnswer(rowIndex, row)
        }
    }

    private fun updateRowIfCurrent(rowIndex: Int, resetVersion: Int, row: HomeRow.AiSummary) {
        if (resetVersion == listResetVersion && !isFinishing && !isDestroyed && rowIndex in 0 until messages.itemCount) {
            messages.updateAnswer(rowIndex, row)
        }
    }

    private fun showRetry(question: String, token: Int) {
        retryQuestion = question
        retryActions = messages.itemCount
        messages.appendRows(listOf(
            HomeRow.AiPrompt(getString(R.string.xiaoguo_again)) {
                if (token == generation && retryQuestion == question) ask(question)
            },
        ))
    }

    private suspend fun answerFromRealAccount(
        intent: XiaoguoAccountQueryIntent,
        question: String,
        token: Int,
        resetVersion: Int,
    ) {
        val currentOwner = owner
        val accountTitle = getString(R.string.xiaoguo_account_data_title)
        try {
            when (intent) {
                is XiaoguoAccountQueryIntent.Reservations -> {
                    awaitingPreferenceReply = false
                    val snap = withTimeoutOrNull(14_000L) { bridge.queryAccountReservations(currentOwner) }
                        ?: throw java.io.IOException("读取红果账号预约超时，请重试")
                    if (token != generation || resetVersion != listResetVersion) return
                    val online = snap.online
                    val coming = snap.coming
                    val summary = when {
                        snap.moreOnline ->
                            "这里展示最近上线的预约，另有 ${coming.size} 部待上线。点「查看预约」可浏览更多。"
                        online.isNotEmpty() && coming.isNotEmpty() ->
                            "已查到你的红果账号预约：有 ${online.size} 部已上线，另有 ${coming.size} 部待上线，可直接点击观看："
                        online.isNotEmpty() ->
                            "已查到你的红果账号预约：有 ${online.size} 部已上线，可直接点击观看："
                        coming.isNotEmpty() ->
                            "你预约的 ${coming.size} 部剧暂未上线，以下为待上线预约："
                        else ->
                            "当前红果账号暂未查到预约剧集，你可以直接告诉我剧名来预约。"
                    }
                    partial = summary
                    messages.updateAnswer(
                        answerIndex,
                        HomeRow.AiSummary(
                            title = accountTitle,
                            summary = summary,
                            actionLabel = getString(R.string.xiaoguo_sync_action_open_reservations),
                            onAction = {
                                startActivity(
                                    Intent(this@XiaoguoActivity, ReservationsActivity::class.java)
                                        .putExtra(
                                            ReservationsActivity.EXTRA_INITIAL_TAB,
                                            if (online.isNotEmpty() && (intent.focusOnline || coming.isEmpty())) "ONLINE" else "COMING",
                                        ),
                                )
                            },
                            expanded = true,
                        ),
                    )
                    val shownOnline = online.take(8)
                    val shownComing = if (online.isEmpty() || !intent.focusOnline) coming.take(6) else emptyList()
                    val allShownTitles = mutableListOf<String>()
                    if (shownOnline.isNotEmpty()) {
                        for (row in shownOnline) {
                            allShownTitles += row.seriesTitle
                            val hint = listOfNotNull(
                                "已上线",
                                row.subInfo.takeIf { it.isNotBlank() },
                            ).joinToString(" · ")
                            val series = Series(
                                id = row.seriesId,
                                title = row.seriesTitle,
                                cover = row.cover,
                                description = row.description,
                                episodeCount = row.episodeCount,
                                source = SeriesSource.APP,
                                heatText = row.hotText,
                            )
                            messages.appendRows(listOf(HomeRow.AiResult(series, hint)))
                        }
                    }
                    if (shownComing.isNotEmpty()) {
                        if (shownOnline.isNotEmpty()) {
                            messages.appendRows(listOf(HomeRow.Header(title = "待上线预约")))
                        }
                        for (row in shownComing) {
                            allShownTitles += row.seriesTitle
                            val hint = listOfNotNull(
                                "待上线",
                                row.expectedText.takeIf { it.isNotBlank() },
                                row.hotText.takeIf { it.isNotBlank() },
                            ).joinToString(" · ")
                            val series = Series(
                                id = row.seriesId,
                                title = row.seriesTitle,
                                cover = row.cover,
                                description = row.description,
                                episodeCount = row.episodeCount,
                                source = SeriesSource.APP,
                                heatText = row.hotText,
                                rankReservation = RankReservation(
                                    itemId = row.subscribeItemId.ifBlank { row.seriesId },
                                    itemType = row.itemType.takeIf { it > 0 },
                                    hint = row.expectedText.ifBlank { row.hotText },
                                ),
                            )
                            messages.appendRows(listOf(HomeRow.AiResult(series, hint)))
                        }
                    }
                    if (allShownTitles.isNotEmpty()) lastTitles = allShownTitles
                    saveLocalTurnHistory(question, summary)
                }

                XiaoguoAccountQueryIntent.RecentHistory -> {
                    awaitingPreferenceReply = false
                    val snap = withTimeoutOrNull(14_000L) { bridge.queryAccountRecentHistory(currentOwner) }
                        ?: throw java.io.IOException("读取红果账号观看历史超时，请重试")
                    if (token != generation || resetVersion != listResetVersion) return
                    val rows = snap.records.take(8)
                    val summary = if (rows.isEmpty()) {
                        "当前红果账号暂未查到最近观看记录，看完剧后会自动同步到这里。"
                    } else {
                        val srcLabel = if (snap.fromCloud) "红果账号云端" else "本机历史"
                        "已从${srcLabel}查到你最近观看的 ${rows.size} 部短剧，点击即可继续看："
                    }
                    partial = summary
                    messages.updateAnswer(
                        answerIndex,
                        HomeRow.AiSummary(
                            title = accountTitle,
                            summary = summary,
                            actionLabel = "最近在看",
                            onAction = { panels?.recent() },
                            expanded = true,
                        ),
                    )
                    lastTitles = rows.map { it.seriesTitle }
                    for (row in rows) {
                        val progress = XiaoguoActionPolicy.formatWatchProgress(row.episodeNumber, row.episodeCount)
                        val series = Series(
                            id = row.seriesId,
                            title = row.seriesTitle,
                            cover = row.cover,
                            episodeCount = row.episodeCount,
                            source = SeriesSource.APP,
                        )
                        messages.appendRows(listOf(HomeRow.AiResult(series, progress)))
                    }
                    saveLocalTurnHistory(question, summary)
                }

                XiaoguoAccountQueryIntent.Favorites -> {
                    awaitingPreferenceReply = false
                    val favs = withTimeoutOrNull(14_000L) { bridge.queryAccountFavorites(currentOwner) }
                        ?: throw java.io.IOException("读取红果账号收藏超时，请重试")
                    if (token != generation || resetVersion != listResetVersion) return
                    val shown = favs.take(8)
                    val summary = if (shown.isEmpty()) {
                        "当前红果账号暂未查到收藏剧集。"
                    } else {
                        "你的红果账号共收藏了 ${favs.size} 部短剧，最近收藏如下："
                    }
                    partial = summary
                    messages.updateAnswer(
                        answerIndex,
                        HomeRow.AiSummary(
                            title = accountTitle,
                            summary = summary,
                            expanded = true,
                        ),
                    )
                    lastTitles = shown.map { it.seriesTitle }
                    for (row in shown) {
                        val detail = row.episodeCount.takeIf { it > 0 }?.let { "全${it}集 · 已收藏" } ?: "已收藏"
                        val series = Series(
                            id = row.seriesId,
                            title = row.seriesTitle,
                            cover = row.cover,
                            episodeCount = row.episodeCount,
                            source = SeriesSource.APP,
                        )
                        messages.appendRows(listOf(HomeRow.AiResult(series, detail)))
                    }
                    saveLocalTurnHistory(question, summary)
                }

                is XiaoguoAccountQueryIntent.Preferences -> {
                    awaitingPreferenceReply = true
                    val page = withTimeoutOrNull(14_000L) { bridge.queryAccountPreferences(currentOwner) }
                        ?: throw java.io.IOException("读取红果账号看剧偏好超时，请重试")
                    if (token != generation || resetVersion != listResetVersion) return
                    val current = page.value
                    val currentTags = current.labels.keys.toList()
                    val currentText = buildString {
                        current.audience?.let { append("频道：${it.label}；") }
                        if (currentTags.isNotEmpty()) {
                            append("已选标签：${currentTags.joinToString("、")}")
                        } else {
                            append("云端暂未选择偏好标签")
                        }
                    }
                    val plan = XiaoguoActionPolicy.planPreferenceEdit(intent.rawMessage, page)
                    if (plan.hasChanges) {
                        val changeParts = buildList {
                            plan.audienceChangedTo?.let { add("频道→${it.label}") }
                            if (plan.addedLabels.isNotEmpty()) add("新增：${plan.addedLabels.joinToString("、")}")
                            if (plan.removedLabels.isNotEmpty()) add("移除：${plan.removedLabels.joinToString("、")}")
                        }.joinToString("；")
                        val extraNote = if (plan.unmappedHints.isNotEmpty()) {
                            "\n（红果偏好标签库暂不包含「${plan.unmappedHints.joinToString("、")}」，已为你保留可同步标签）"
                        } else ""
                        val summary = "当前红果账号$currentText。\n准备更新为：$changeParts$extraNote"
                        partial = summary
                        messages.updateAnswer(
                            answerIndex,
                            HomeRow.AiSummary(
                                title = accountTitle,
                                summary = summary,
                                expanded = true,
                            ),
                        )
                        val syncRowIdx = messages.itemCount
                        messages.appendRows(
                            listOf(
                                HomeRow.AiSummary(
                                    title = "同步偏好",
                                    summary = "确认将上述偏好写入你的红果官方账号（手机端同步生效）",
                                    actionLabel = "同步到红果",
                                    onAction = {
                                        runPreferenceSync(syncRowIdx, resetVersion, page.value, plan.target, changeParts)
                                    },
                                    expanded = true,
                                ),
                            ),
                        )
                        saveLocalTurnHistory(question, summary)
                    } else {
                        val hintLines = buildString {
                            append("当前红果账号$currentText。\n")
                            if (plan.unmappedHints.isNotEmpty()) {
                                append("「${plan.unmappedHints.joinToString("、")}」不在红果云端偏好标签库中，")
                            }
                            append("你可以直接回复「多推悬疑、仙侠」或「少推古言」让我同步到账号，也可以点右侧打开偏好页勾选。")
                        }
                        partial = hintLines
                        messages.updateAnswer(
                            answerIndex,
                            HomeRow.AiSummary(
                                title = accountTitle,
                                summary = hintLines,
                                actionLabel = getString(R.string.xiaoguo_preferences),
                                onAction = { startActivity(Intent(this@XiaoguoActivity, ViewingInterestsActivity::class.java)) },
                                expanded = true,
                            ),
                        )
                        saveLocalTurnHistory(question, hintLines)
                    }
                }
            }
            if (!userMoved) scrollTo(answerIndex)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (token != generation || resetVersion != listResetVersion) return
            val note = error.message?.takeIf { it.isNotBlank() } ?: getString(R.string.xiaoguo_unavailable)
            messages.updateAnswer(answerIndex, answer(note = note))
            showRetry(question, token)
        }
    }

    private fun runPreferenceSync(
        rowIndex: Int,
        resetVersion: Int,
        original: com.hongguo.watch.data.ViewingInterests,
        target: com.hongguo.watch.data.ViewingInterests,
        changeSummary: String,
    ) {
        val currentOwner = owner
        updateRowIfCurrent(
            rowIndex,
            resetVersion,
            HomeRow.AiSummary(
                title = "同步偏好",
                summary = "正在与红果云端核对偏好更新…",
                loading = true,
                expanded = true,
            ),
        )
        lifecycleScope.launch {
            try {
                val saved = withTimeoutOrNull(20_000L) {
                    bridge.saveAccountPreferences(currentOwner, original, target)
                } ?: throw java.io.IOException("云端核对超时，请稍后重试")
                if (isFinishing || isDestroyed || currentOwner != container.redfruitAccount.readerOwner()) return@launch
                val nowTags = saved.labels.keys.joinToString("、").ifBlank { "未选标签" }
                updateRowIfCurrent(
                    rowIndex,
                    resetVersion,
                    HomeRow.AiSummary(
                        title = "已同步偏好",
                        summary = "已核对同步到红果账号（$changeSummary）。当前标签：$nowTags",
                        actionLabel = getString(R.string.xiaoguo_preferences),
                        onAction = { startActivity(Intent(this@XiaoguoActivity, ViewingInterestsActivity::class.java)) },
                        expanded = true,
                    ),
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                if (isFinishing || isDestroyed || currentOwner != container.redfruitAccount.readerOwner()) return@launch
                updateRowIfCurrent(
                    rowIndex,
                    resetVersion,
                    HomeRow.AiSummary(
                        title = "同步未确认",
                        summary = error.message?.takeIf { it.isNotBlank() } ?: "云端未确认偏好更新，请重试",
                        actionLabel = getString(R.string.xiaoguo_sync_action_retry),
                        onAction = { runPreferenceSync(rowIndex, resetVersion, original, target, changeSummary) },
                        expanded = true,
                    ),
                )
            }
        }
    }

    private fun saveLocalTurnHistory(question: String, answerText: String) {
        if (answerText.isBlank()) return
        val currentOwner = owner
        val history = XiaoguoHistory.Entry(if (subject.isEmpty()) question else "$subject · $question", answerText)
        lifecycleScope.launch {
            try {
                container.xiaoguoHistory.add(currentOwner, history)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                Toast.makeText(this@XiaoguoActivity, R.string.xiaoguo_history_save_error, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun answer(loading: Boolean = false, note: String = "", bodyOverride: String? = null) = HomeRow.AiSummary(
        getString(when {
            note.isNotEmpty() -> R.string.xiaoguo_incomplete
            localDialogue -> R.string.xiaoguo_local_chat_title
            else -> R.string.xiaoguo_disclaimer
        }),
        listOf(bodyOverride ?: partial, note).filter { it.isNotBlank() }.joinToString("\n"),
        loading = loading,
        expanded = true,
    )

    private fun scrollTo(index: Int) {
        (ui.messages.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(index, 0)
    }

    private fun stopAnswer() {
        val running = job ?: return
        ++generation
        job = null
        running.cancel()
        dialogue = null
        messages.updateAnswer(answerIndex, answer(note = getString(R.string.xiaoguo_stopped)))
        updateComposer()
    }

    override fun onStop() {
        stopAnswer()
        guideJob?.cancel()
        super.onStop()
    }

    companion object {
        private const val TITLE = "title"
        private const val EPISODE = "episode"
        private const val SUGGEST = "suggest"
        fun suggest(context: Context) {
            context.startActivity(Intent(context, XiaoguoActivity::class.java).putExtra(SUGGEST, true))
        }
        fun open(context: Context, title: String = "", episode: Int = 0) {
            context.startActivity(Intent(context, XiaoguoActivity::class.java)
                .putExtra(TITLE, title).putExtra(EPISODE, episode))
        }
    }
}

internal object XiaoQuestion {
    private val reference = Regex(
        """第[一二三四五六七八九十两0-9]+[部个条]|上[面次轮]|刚[才刚]|其[中它他]|这[一几两三部个些]|那[一几两三部个些]|再推|换一批|\b(first|second|third|above|previous)\b""",
        RegexOption.IGNORE_CASE,
    )
    // Refer only to the last visible list, never to account history or a different chat.
    fun followUp(titles: List<String>, question: String): String {
        if (titles.isEmpty() || !reference.containsMatchIn(question)) return question
        val names = titles.take(5).mapIndexed { n, title ->
            "${n + 1}《${title.lineSequence().first().take(48)}》"
        }.joinToString("、")
        return "上一轮推荐依次为$names。$question"
    }

    fun forEpisode(subject: String, question: String): String {
        val limit = if (listOf("结局", "剧透", "最后怎么样").any(question::contains) &&
            !Regex("(不|别|勿|无|禁止).{0,9}(剧透|结局)").containsMatchIn(question)
        ) "可以说明结局，先标注剧透。" else "只讲到这一集，避免透露之后的剧情。"
        return "正在看$subject。$question $limit 如果没有可靠信息，请明确说明，不要编造。"
    }
}
