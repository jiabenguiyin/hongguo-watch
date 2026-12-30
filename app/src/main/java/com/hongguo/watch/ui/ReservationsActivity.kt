package com.hongguo.watch.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguo.watch.HongguoWatchApp
import com.hongguo.watch.R
import com.hongguo.watch.data.ReservationNotificationCenter
import com.hongguo.watch.data.ReservationNotificationPolicy
import com.hongguo.watch.data.redfruit.RedfruitCloudException
import com.hongguo.watch.data.redfruit.RedfruitCloudLibrary
import com.hongguo.watch.data.redfruit.RedfruitReservation
import com.hongguo.watch.data.redfruit.RedfruitReservationTab
import com.hongguo.watch.databinding.ActivityReservationsBinding
import com.hongguo.watch.databinding.ItemReservationBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.EnumMap

/**
 * 新剧预约通道（圆表 / 方表全适配）。
 *
 * 三段视图完全对齐官方「我的 → 预约」与「新剧可预约广场」协议：
 * - [Tab.DISCOVER]：官方可预约新剧广场（`NewSubscribable(2)` / 降级 `EditorCanSubscribe(8)`）
 * - [Tab.COMING]：我的待上线预约（`MySubscribedClient(13), is_online=false` + 本机追踪回退）
 * - [Tab.ONLINE]：我的已上线预约（`MySubscribedClient(13), is_online=true` + 本机已上线记录）
 */
class ReservationsActivity : WatchDisplayActivity() {
    private enum class Tab { DISCOVER, COMING, ONLINE }

    private data class ReservationItemUi(
        val seriesId: String,
        val subscribeItemId: String,
        val title: String,
        val cover: String,
        val description: String,
        val meta: String,
        val online: Boolean,
        val subscribed: Boolean,
        val itemType: Int,
        val expectedText: String,
        val expectedPublishTimeSec: Long,
        val cloudBacked: Boolean,
        val busy: Boolean = false,
    )

    private data class TabSnapshot(
        val items: List<ReservationItemUi>,
        val hasMore: Boolean,
        val nextOffset: Int,
        val sessionId: String,
        val discoverUsesEditorFallback: Boolean,
        val guestMode: Boolean,
        val fetchedAtMs: Long,
        val dirty: Boolean = false,
    )

    private sealed class ListEntry {
        data class Row(val item: ReservationItemUi) : ListEntry()
        data class Footer(val loading: Boolean) : ListEntry()
    }

    private lateinit var binding: ActivityReservationsBinding
    private val container get() = (application as HongguoWatchApp).container
    private var currentTab = Tab.DISCOVER
    private var prefetchBootstrapJob: Job? = null
    private var loadMoreJob: Job? = null
    private val tabFetchJobs = EnumMap<Tab, Job>(Tab::class.java)
    private val tabScrollPositions = EnumMap<Tab, Pair<Int, Int>>(Tab::class.java)
    private var skipNextResumeRefresh = false
    private var items: List<ReservationItemUi> = emptyList()
    private var hasMore = false
    private var nextOffset = 0
    private var sessionId = ""
    private var loadingMore = false
    private var discoverUsesEditorFallback = false
    private var promptedNotificationPermission = false
    private val busyIds = mutableSetOf<String>()

    private val requestNotifyPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, R.string.settings_reservation_permission_denied, Toast.LENGTH_SHORT).show()
        }
    }

    private lateinit var rowSwipe: SwipeRevealTouchListener

    private val adapter = ReservationAdapter(
        onRowClick = ::openItemDetail,
        onRowLongClick = ::onItemLongClicked,
        onRowSwipeDelete = { item -> onItemLongClicked(item) },
        onActionClick = ::onItemActionClicked,
        onLoadMore = ::loadMore,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReservationsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        applyChrome()
        WatchToolbarClock(this, binding.toolbarClock)
        if (!WatchUi.useRoundLayout(this) && WatchUi.availableWidthDp(this) < 212) {
            binding.toolbarClock.visibility = View.GONE
        }

        currentTab = savedInstanceState?.getString(STATE_TAB)?.let { saved ->
            Tab.entries.firstOrNull { it.name == saved }
        } ?: intent.getStringExtra(EXTRA_INITIAL_TAB)?.let { extra ->
            Tab.entries.firstOrNull { it.name == extra }
        } ?: Tab.DISCOVER

        binding.reservationList.layoutManager = watchListLayout(binding.root)
        binding.reservationList.enableRectangularMotion()
        // 三段切换需要 0ms 瞬切，关闭默认淡入淡出动画避免列表切换发黏
        binding.reservationList.itemAnimator = null
        binding.reservationList.adapter = adapter
        rowSwipe = SwipeRevealTouchListener(binding.reservationList)
        binding.reservationList.addOnItemTouchListener(rowSwipe)
        binding.reservationList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0) rowSwipe.closeOpenRow(animate = false)
                if (dy <= 0 || !hasMore || loadingMore) return
                if (!recyclerView.canScrollVertically(1)) {
                    loadMore()
                }
            }
        })

        binding.backButton.setOnClickListener { finish() }
        binding.tabDiscover.setOnClickListener { rowSwipe.closeOpenRow(animate = false); selectTab(Tab.DISCOVER) }
        binding.tabComing.setOnClickListener { rowSwipe.closeOpenRow(animate = false); selectTab(Tab.COMING) }
        binding.tabOnline.setOnClickListener { rowSwipe.closeOpenRow(animate = false); selectTab(Tab.ONLINE) }
        binding.swipeRefresh.setColorSchemeResources(R.color.accent)
        binding.swipeRefresh.setDistanceToTriggerSync(WatchUi.dp(this, 104f))
        binding.swipeRefresh.setOnRefreshListener {
            ensureTabFetch(currentTab, force = true, silent = tabCacheFor(currentTab) != null, fromSwipe = true)
        }

        highlightTabs()
        skipNextResumeRefresh = true
        startInitialLoadAndPrefetch()
    }

    override fun onResume() {
        super.onResume()
        if (recreateForDisplaySizeChange()) return
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        applyChrome()
        if (skipNextResumeRefresh) {
            skipNextResumeRefresh = false
            return
        }
        // 从登录页或详情页返回后：先保留已渲染画面，再静默校准当前及关联分段
        refreshAfterResume()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_TAB, currentTab.name)
    }

    private fun applyChrome() {
        WatchUi.applySafePadding(
            binding.reservationsRoot,
            topChrome = binding.reservationsTopChrome,
            scrollBodies = listOf(binding.reservationList),
        )
    }

    private fun startInitialLoadAndPrefetch() {
        val currentKey = container.redfruitAccount.currentAccountKey()
        if (cachedAccountKey == currentKey) {
            val cached = tabCacheFor(currentTab)
            if (cached != null) {
                applySnapshot(currentTab, cached, restoreScroll = false, resetAll = true)
                binding.loading.isVisible = false
            } else {
                binding.loading.isVisible = true
                binding.emptyContainer.isVisible = false
            }
        } else {
            binding.loading.isVisible = true
            binding.emptyContainer.isVisible = false
        }

        prefetchBootstrapJob?.cancel()
        prefetchBootstrapJob = lifecycleScope.launch {
            container.redfruitAccount.awaitRestored()
            syncAccountCacheBoundary()
            val nowCached = tabCacheFor(currentTab)
            if (nowCached != null) {
                applySnapshot(currentTab, nowCached, restoreScroll = false, resetAll = false)
                binding.loading.isVisible = false
                if (isSnapshotStale(nowCached) || needsOnlineRead(currentTab)) {
                    ensureTabFetch(currentTab, force = true, silent = true)
                }
            } else {
                ensureTabFetch(currentTab, force = false, silent = false)
            }
            if (container.redfruitAccount.hasCloudSession()) {
                prefetchSiblingTabs(exclude = currentTab)
            }
        }
    }

    private fun refreshAfterResume() {
        prefetchBootstrapJob?.cancel()
        prefetchBootstrapJob = lifecycleScope.launch {
            container.redfruitAccount.awaitRestored()
            val accountChanged = syncAccountCacheBoundary()
            if (accountChanged) {
                items = emptyList()
                hasMore = false
                nextOffset = 0
                sessionId = ""
                loadingMore = false
                discoverUsesEditorFallback = false
                submitList(resetAll = true)
                binding.emptyContainer.isVisible = false
                binding.loading.isVisible = true
                ensureTabFetch(currentTab, force = true, silent = false)
                if (container.redfruitAccount.hasCloudSession()) {
                    prefetchSiblingTabs(exclude = currentTab, force = true)
                }
                return@launch
            }
            if (!container.redfruitAccount.hasCloudSession()) {
                val snap = buildGuestSnapshot(currentTab)
                putTabCache(currentTab, snap)
                applySnapshot(currentTab, snap, restoreScroll = false, resetAll = false)
                binding.loading.isVisible = false
                return@launch
            }
            ensureTabFetch(currentTab, force = true, silent = tabCacheFor(currentTab) != null)
            for (other in Tab.entries) {
                if (other != currentTab && other != Tab.ONLINE) {
                    markTabDirty(other)
                    ensureTabFetch(other, force = true, silent = true)
                }
            }
        }
    }

    // A cached frame or a sibling tab prefetch cannot acknowledge a cloud badge.
    private fun needsOnlineRead(tab: Tab) = tab == Tab.ONLINE &&
        container.reservationMonitor.badgeState.value.onlineUnreadText.isNotBlank()

    private fun prefetchSiblingTabs(exclude: Tab, force: Boolean = false) {
        for (other in Tab.entries) {
            if (other == exclude || other == Tab.ONLINE) continue
            val cached = tabCacheFor(other)
            if (force || cached == null || isSnapshotStale(cached)) {
                ensureTabFetch(other, force = force, silent = true)
            }
        }
    }

    private fun selectTab(tab: Tab) {
        if (currentTab == tab && (items.isNotEmpty() || tabCacheFor(tab) != null)) return
        captureCurrentTabScroll()
        loadMoreJob?.cancel()
        loadingMore = false
        currentTab = tab
        highlightTabs()
        binding.reservationList.stopScroll()
        binding.swipeRefresh.isRefreshing = false

        // 未登录态全本机秒算，不走协程等待
        if (!container.redfruitAccount.status.value.restoring && !container.redfruitAccount.hasCloudSession()) {
            syncAccountCacheBoundary()
            val snap = buildGuestSnapshot(tab)
            putTabCache(tab, snap)
            applySnapshot(tab, snap, restoreScroll = true, resetAll = true)
            binding.loading.isVisible = false
            return
        }

        val cached = tabCacheFor(tab)
        if (cached != null) {
            applySnapshot(tab, cached, restoreScroll = true, resetAll = true)
            binding.loading.isVisible = false
            if (isSnapshotStale(cached) || needsOnlineRead(tab)) {
                ensureTabFetch(tab, force = true, silent = true)
            }
            return
        }

        // 首次冷命中：立刻清空旧分段并显示加载态，绝不让旧列表僵住造成点击延迟感；
        // 若后台预取已在途，直接复用同一请求，避免取消重发。
        items = emptyList()
        hasMore = false
        nextOffset = 0
        sessionId = ""
        discoverUsesEditorFallback = false
        binding.emptyContainer.isVisible = false
        binding.loading.isVisible = true
        submitList(resetAll = true)
        ensureTabFetch(tab, force = false, silent = false)
    }

    private fun highlightTabs() {
        val activeColor = ContextCompat.getColor(this, R.color.text_primary)
        val idleColor = ContextCompat.getColor(this, R.color.text_secondary)
        fun style(view: TextView, selected: Boolean) {
            view.setBackgroundResource(if (selected) R.drawable.bg_watch_primary else 0)
            view.setTextColor(if (selected) activeColor else idleColor)
            view.paint.isFakeBoldText = selected
            view.invalidate()
        }
        style(binding.tabDiscover, currentTab == Tab.DISCOVER)
        style(binding.tabComing, currentTab == Tab.COMING)
        style(binding.tabOnline, currentTab == Tab.ONLINE)
    }

    private fun ensureTabFetch(
        tab: Tab,
        force: Boolean,
        silent: Boolean,
        fromSwipe: Boolean = false,
    ) {
        val existing = tabFetchJobs[tab]
        if (!force && existing?.isActive == true) {
            if (currentTab == tab && !silent && tabCacheFor(tab) == null) {
                binding.loading.isVisible = true
                binding.emptyContainer.isVisible = false
            }
            return
        }
        existing?.cancel()
        if (currentTab == tab && !fromSwipe && !silent && tabCacheFor(tab) == null) {
            binding.loading.isVisible = true
            binding.emptyContainer.isVisible = false
        }
        val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                container.redfruitAccount.awaitRestored()
                syncAccountCacheBoundary(excludeJob = self)
                val owner = container.redfruitAccount.currentAccountKey()
                val snapshot = fetchTabSnapshot(tab)
                if (owner != container.redfruitAccount.currentAccountKey()) return@launch
                putTabCache(tab, snapshot)
                if (currentTab == tab) {
                    applySnapshot(tab, snapshot, restoreScroll = false, resetAll = items.isEmpty())
                    if (tab == Tab.ONLINE && !snapshot.guestMode) {
                        container.reservationMonitor.markOnlineSeen(snapshot.items.map { it.seriesId })
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                if (err is RedfruitCloudException && err.authenticationRejected) {
                    val guestSnapshot = buildGuestSnapshot(tab)
                    putTabCache(tab, guestSnapshot)
                    if (currentTab == tab) {
                        applySnapshot(tab, guestSnapshot, restoreScroll = false, resetAll = true)
                    }
                } else if (currentTab == tab) {
                    val hasVisibleCache = tabCacheFor(tab) != null && items.isNotEmpty()
                    if (!hasVisibleCache) {
                        items = emptyList()
                        hasMore = false
                        submitList(resetAll = true)
                        showEmpty(
                            message = err.message?.takeIf { it.isNotBlank() }
                                ?: getString(R.string.reservations_load_failed),
                            actionLabel = getString(R.string.reservations_retry_action),
                        ) { ensureTabFetch(tab, force = true, silent = false) }
                    } else if (fromSwipe) {
                        val msg = err.message?.takeIf { it.isNotBlank() }
                            ?: getString(R.string.reservations_load_failed)
                        Toast.makeText(this@ReservationsActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                if (tabFetchJobs[tab] === self) {
                    tabFetchJobs.remove(tab)
                    if (currentTab == tab) {
                        binding.loading.isVisible = false
                        binding.swipeRefresh.isRefreshing = false
                    }
                }
            }
        }
        tabFetchJobs[tab] = job
        job.start()
    }

    private suspend fun fetchTabSnapshot(tab: Tab): TabSnapshot {
        val loggedIn = container.redfruitAccount.hasCloudSession()
        if (!loggedIn) return buildGuestSnapshot(tab)
        return when (tab) {
            Tab.DISCOVER -> {
                val result = container.redfruitAccount.discoverReservations(offset = 0)
                    ?: return buildGuestSnapshot(tab)
                val page = result.second
                TabSnapshot(
                    items = page.items.map { it.toUi(forceOnline = false, cloudBacked = true) },
                    hasMore = page.hasMore,
                    nextOffset = page.nextOffset,
                    sessionId = page.sessionId,
                    discoverUsesEditorFallback = result.first == RedfruitReservationTab.EDITOR_DISCOVER,
                    guestMode = false,
                    fetchedAtMs = SystemClock.elapsedRealtime(),
                )
            }
            Tab.COMING -> {
                val page = container.redfruitAccount.libraryReservationPage(
                    tab = RedfruitReservationTab.COMING,
                    offset = 0,
                ) ?: return buildGuestSnapshot(tab)
                container.reservationMonitor.absorbCloudComing(page.items)
                if (page.items.isNotEmpty()) container.reservationMonitor.syncSchedule()
                val cloudItems = page.items.map { it.toUi(forceOnline = false, cloudBacked = true) }
                val cloudIds = cloudItems.flatMap { listOf(it.seriesId, it.subscribeItemId) }.toSet()
                val localOnly = container.reservationMonitor.trackedPending()
                    .filter { !it.cloudSynced && it.seriesId !in cloudIds }
                    .map { tracked ->
                        ReservationItemUi(
                            seriesId = tracked.seriesId,
                            subscribeItemId = tracked.subscribeItemId,
                            title = tracked.title,
                            cover = tracked.cover,
                            description = "",
                            meta = ReservationNotificationPolicy.buildCardMeta(
                                online = false,
                                episodeCount = 0,
                                expectedText = tracked.expectedText,
                                expectedPublishTimeSec = tracked.expectedPublishTimeSec,
                                hotText = "",
                                subInfo = "",
                            ),
                            online = false,
                            subscribed = true,
                            itemType = tracked.itemType,
                            expectedText = tracked.expectedText,
                            expectedPublishTimeSec = tracked.expectedPublishTimeSec,
                            cloudBacked = false,
                        )
                    }
                TabSnapshot(
                    items = cloudItems + localOnly,
                    hasMore = page.hasMore,
                    nextOffset = page.nextOffset,
                    sessionId = page.sessionId,
                    discoverUsesEditorFallback = false,
                    guestMode = false,
                    fetchedAtMs = SystemClock.elapsedRealtime(),
                )
            }
            Tab.ONLINE -> {
                val page = container.redfruitAccount.libraryReservationPage(
                    tab = RedfruitReservationTab.ONLINE,
                    offset = 0,
                ) ?: return buildGuestSnapshot(tab)
                TabSnapshot(
                    items = page.items.map { it.toUi(forceOnline = true, cloudBacked = true) },
                    hasMore = page.hasMore,
                    nextOffset = page.nextOffset,
                    sessionId = page.sessionId,
                    discoverUsesEditorFallback = false,
                    guestMode = false,
                    fetchedAtMs = SystemClock.elapsedRealtime(),
                )
            }
        }
    }

    private fun buildGuestSnapshot(tab: Tab): TabSnapshot {
        val list = when (tab) {
            Tab.DISCOVER -> emptyList()
            Tab.COMING -> container.reservationMonitor.trackedPending().map { tracked ->
                ReservationItemUi(
                    seriesId = tracked.seriesId,
                    subscribeItemId = tracked.subscribeItemId,
                    title = tracked.title,
                    cover = tracked.cover,
                    description = "",
                    meta = ReservationNotificationPolicy.buildCardMeta(
                        online = false,
                        episodeCount = 0,
                        expectedText = tracked.expectedText,
                        expectedPublishTimeSec = tracked.expectedPublishTimeSec,
                        hotText = "",
                        subInfo = "",
                    ),
                    online = false,
                    subscribed = true,
                    itemType = tracked.itemType,
                    expectedText = tracked.expectedText,
                    expectedPublishTimeSec = tracked.expectedPublishTimeSec,
                    cloudBacked = false,
                )
            }
            Tab.ONLINE -> container.reservationMonitor.releasedHistory().map { released ->
                ReservationItemUi(
                    seriesId = released.seriesId,
                    subscribeItemId = released.seriesId,
                    title = released.title,
                    cover = released.cover,
                    description = "",
                    meta = ReservationNotificationPolicy.buildCardMeta(
                        online = true,
                        episodeCount = released.episodeCount,
                        expectedText = "",
                        expectedPublishTimeSec = 0L,
                        hotText = "",
                        subInfo = "",
                    ),
                    online = true,
                    subscribed = true,
                    itemType = RedfruitCloudLibrary.DEFAULT_SUBSCRIBE_ITEM_TYPE,
                    expectedText = "",
                    expectedPublishTimeSec = 0L,
                    cloudBacked = false,
                )
            }
        }
        return TabSnapshot(
            items = list,
            hasMore = false,
            nextOffset = 0,
            sessionId = "",
            discoverUsesEditorFallback = false,
            guestMode = true,
            fetchedAtMs = SystemClock.elapsedRealtime(),
        )
    }

    private fun applySnapshot(
        tab: Tab,
        snapshot: TabSnapshot,
        restoreScroll: Boolean,
        resetAll: Boolean,
    ) {
        items = snapshot.items
        hasMore = snapshot.hasMore
        nextOffset = snapshot.nextOffset
        sessionId = snapshot.sessionId
        discoverUsesEditorFallback = snapshot.discoverUsesEditorFallback
        loadingMore = false
        renderCurrentState(tab = tab, guestMode = snapshot.guestMode, resetAll = resetAll)
        if (restoreScroll) {
            restoreTabScroll(tab)
        }
    }

    private fun renderCurrentState(tab: Tab, guestMode: Boolean, resetAll: Boolean) {
        if (items.isEmpty()) {
            submitList(resetAll = resetAll)
            if (guestMode) {
                val emptyRes = when (tab) {
                    Tab.DISCOVER -> R.string.reservations_discover_need_login
                    Tab.COMING -> R.string.reservations_empty_coming_guest
                    Tab.ONLINE -> R.string.reservations_empty_online_guest
                }
                showEmpty(
                    message = getString(emptyRes),
                    actionLabel = getString(R.string.reservations_login_action),
                ) {
                    startActivity(Intent(this, AccountSyncActivity::class.java))
                }
            } else {
                val emptyRes = when (tab) {
                    Tab.DISCOVER -> R.string.reservations_empty_discover
                    Tab.COMING -> R.string.reservations_empty_coming
                    Tab.ONLINE -> R.string.reservations_empty_online
                }
                showEmpty(message = getString(emptyRes))
            }
        } else {
            binding.emptyContainer.isVisible = false
            submitList(resetAll = resetAll)
        }
    }

    private fun captureCurrentTabScroll() {
        val lm = binding.reservationList.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return
        val top = lm.findViewByPosition(first)?.top?.minus(binding.reservationList.paddingTop) ?: 0
        tabScrollPositions[currentTab] = first to top
    }

    private fun restoreTabScroll(tab: Tab) {
        val lm = binding.reservationList.layoutManager as? LinearLayoutManager ?: return
        val saved = tabScrollPositions[tab]
        if (saved != null && saved.first in items.indices) {
            lm.scrollToPositionWithOffset(saved.first, saved.second)
        } else {
            lm.scrollToPositionWithOffset(0, 0)
        }
    }

    private fun syncAccountCacheBoundary(excludeJob: Job? = null): Boolean {
        val key = container.redfruitAccount.currentAccountKey()
        if (key == cachedAccountKey) return false
        cachedAccountKey = key
        cachedTabs.clear()
        tabScrollPositions.clear()
        val iter = tabFetchJobs.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value !== excludeJob) {
                entry.value.cancel()
                iter.remove()
            }
        }
        loadMoreJob?.cancel()
        return true
    }

    private fun tabCacheFor(tab: Tab): TabSnapshot? {
        val currentKey = container.redfruitAccount.currentAccountKey()
        if (!container.redfruitAccount.status.value.restoring && cachedAccountKey != currentKey) {
            return null
        }
        val snap = cachedTabs[tab] ?: return null
        if (SystemClock.elapsedRealtime() - snap.fetchedAtMs > CACHE_MAX_AGE_MS) {
            cachedTabs.remove(tab)
            return null
        }
        return snap
    }

    private fun putTabCache(tab: Tab, snapshot: TabSnapshot) {
        cachedAccountKey = container.redfruitAccount.currentAccountKey()
        cachedTabs[tab] = snapshot
    }

    private fun markTabDirty(tab: Tab) {
        val snap = cachedTabs[tab] ?: return
        cachedTabs[tab] = snap.copy(dirty = true)
    }

    private fun isSnapshotStale(snapshot: TabSnapshot): Boolean =
        snapshot.dirty || (SystemClock.elapsedRealtime() - snapshot.fetchedAtMs >= STALE_REFRESH_MS)

    private fun loadMore() {
        if (!hasMore || loadingMore) return
        val tab = currentTab
        loadingMore = true
        submitList(resetAll = false)
        loadMoreJob?.cancel()
        loadMoreJob = lifecycleScope.launch {
            try {
                val page = when (tab) {
                    Tab.DISCOVER -> container.redfruitAccount.discoverReservations(
                        offset = nextOffset,
                        sessionId = sessionId,
                        useEditorFallback = discoverUsesEditorFallback,
                    )?.second
                    Tab.COMING -> container.redfruitAccount.libraryReservationPage(
                        tab = RedfruitReservationTab.COMING,
                        offset = nextOffset,
                        sessionId = sessionId,
                    )
                    Tab.ONLINE -> container.redfruitAccount.libraryReservationPage(
                        tab = RedfruitReservationTab.ONLINE,
                        offset = nextOffset,
                        sessionId = sessionId,
                    )
                }
                if (currentTab != tab) return@launch
                if (page == null) {
                    hasMore = false
                } else {
                    if (tab == Tab.COMING) {
                        container.reservationMonitor.absorbCloudComing(page.items)
                        if (page.items.isNotEmpty()) container.reservationMonitor.syncSchedule()
                    }
                    hasMore = page.hasMore
                    nextOffset = page.nextOffset
                    sessionId = page.sessionId
                    val existing = items.mapTo(HashSet()) { it.seriesId }
                    val appended = page.items
                        .map { it.toUi(forceOnline = tab == Tab.ONLINE, cloudBacked = true) }
                        .filter { it.seriesId !in existing }
                    items = items + appended
                    putTabCache(
                        tab,
                        TabSnapshot(
                            items = items,
                            hasMore = hasMore,
                            nextOffset = nextOffset,
                            sessionId = sessionId,
                            discoverUsesEditorFallback = discoverUsesEditorFallback,
                            guestMode = !container.redfruitAccount.hasCloudSession(),
                            fetchedAtMs = SystemClock.elapsedRealtime(),
                        ),
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                hasMore = false
            } finally {
                loadingMore = false
                if (currentTab == tab) submitList(resetAll = false)
            }
        }
    }

    private fun showEmpty(
        message: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
    ) {
        binding.emptyText.text = message
        binding.emptyAction.isVisible = !actionLabel.isNullOrBlank() && onAction != null
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            binding.emptyAction.text = actionLabel
            binding.emptyAction.setOnClickListener { onAction() }
        }
        binding.emptyContainer.isVisible = true
    }

    private fun submitList(resetAll: Boolean = false) {
        val entries = buildList<ListEntry>(items.size + 1) {
            for (item in items) {
                add(ListEntry.Row(item.copy(busy = item.seriesId in busyIds)))
            }
            if (hasMore) {
                add(ListEntry.Footer(loading = loadingMore))
            }
        }
        adapter.submit(entries, resetAll = resetAll)
    }

    private fun openItemDetail(item: ReservationItemUi) {
        startActivity(
            Intent(this, DetailActivity::class.java).apply {
                putExtra(DetailActivity.EXTRA_SERIES_ID, item.seriesId)
                putExtra(DetailActivity.EXTRA_SERIES_TITLE, item.title)
                putExtra(DetailActivity.EXTRA_COVER, item.cover)
                putExtra(DetailActivity.EXTRA_INTRO, item.description)
                putExtra(DetailActivity.EXTRA_EXPLICITLY_UPCOMING, !item.online)
                putExtra(DetailActivity.EXTRA_SUBSCRIBE_ITEM_ID, item.subscribeItemId)
                putExtra(DetailActivity.EXTRA_SUBSCRIBE_ITEM_TYPE, item.itemType)
                putExtra(DetailActivity.EXTRA_RESERVED, item.subscribed)
                putExtra(DetailActivity.EXTRA_UPCOMING_HINT, item.meta)
            },
        )
    }

    private fun onItemActionClicked(item: ReservationItemUi) {
        if (item.seriesId in busyIds) return
        if (item.online) {
            openItemDetail(item)
            return
        }
        if (item.subscribed) {
            confirmWatchAction(
                title = R.string.reservations_cancel_confirm_title,
                detail = getString(R.string.reservations_cancel_confirm_body, item.title),
                positive = R.string.reservations_cancel_confirm_action,
            ) {
                performSetReservation(item, subscribe = false)
            }
        } else {
            performSetReservation(item, subscribe = true)
        }
    }

    private fun onItemLongClicked(item: ReservationItemUi): Boolean {
        if (!item.online || item.seriesId in busyIds) return false
        confirmWatchAction(
            title = R.string.reservations_delete_confirm_title,
            detail = getString(R.string.reservations_delete_confirm_body, item.title),
            positive = R.string.reservations_delete_confirm_action,
        ) {
            performDeleteOnlineRecord(item)
        }
        return true
    }

    private fun performSetReservation(item: ReservationItemUi, subscribe: Boolean) {
        busyIds += item.seriesId
        submitList(resetAll = false)
        lifecycleScope.launch {
            try {
                if (item.cloudBacked && container.redfruitAccount.hasCloudSession()) {
                    container.redfruitAccount.setReservation(
                        seriesId = item.subscribeItemId,
                        subscribe = subscribe,
                        itemType = item.itemType,
                    )
                }
                if (subscribe) {
                    container.reservationMonitor.recordPending(
                        seriesId = item.seriesId,
                        subscribeItemId = item.subscribeItemId,
                        title = item.title,
                        cover = item.cover,
                        expectedText = item.expectedText,
                        expectedPublishTimeSec = item.expectedPublishTimeSec,
                        itemType = item.itemType,
                        cloudSynced = item.cloudBacked && container.redfruitAccount.hasCloudSession(),
                    )
                    container.reservationMonitor.syncSchedule()
                    maybeRequestNotifyPermission()
                    Toast.makeText(this@ReservationsActivity, R.string.reservations_subscribe_success, Toast.LENGTH_SHORT).show()
                } else {
                    container.reservationMonitor.recordUntracked(item.seriesId)
                    Toast.makeText(this@ReservationsActivity, R.string.reservations_cancel_success, Toast.LENGTH_SHORT).show()
                }
                syncReservationChangeToCache(item, subscribe)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                val msg = err.message?.takeIf { it.isNotBlank() } ?: getString(R.string.error_generic)
                Toast.makeText(
                    this@ReservationsActivity,
                    getString(R.string.reservations_op_failed, msg),
                    Toast.LENGTH_SHORT,
                ).show()
            } finally {
                busyIds -= item.seriesId
                val activeSnap = tabCacheFor(currentTab)
                if (activeSnap != null) {
                    applySnapshot(currentTab, activeSnap, restoreScroll = false, resetAll = false)
                } else {
                    submitList(resetAll = false)
                }
            }
        }
    }

    private fun syncReservationChangeToCache(item: ReservationItemUi, subscribe: Boolean) {
        // 同步更新「广场」缓存中的预约按钮态
        cachedTabs[Tab.DISCOVER]?.let { snap ->
            cachedTabs[Tab.DISCOVER] = snap.copy(
                items = snap.items.map {
                    if (it.seriesId == item.seriesId) it.copy(subscribed = subscribe) else it
                },
            )
        }
        // 同步更新「待上线」缓存，切过去 0ms 立刻看到变更
        cachedTabs[Tab.COMING]?.let { snap ->
            val updated = if (subscribe) {
                if (snap.items.any { it.seriesId == item.seriesId }) {
                    snap.items.map { if (it.seriesId == item.seriesId) it.copy(subscribed = true) else it }
                } else {
                    listOf(item.copy(subscribed = true, online = false, busy = false)) + snap.items
                }
            } else {
                snap.items.filterNot { it.seriesId == item.seriesId }
            }
            cachedTabs[Tab.COMING] = snap.copy(items = updated, dirty = subscribe)
        }
        if (currentTab == Tab.COMING && cachedTabs[Tab.COMING] == null) {
            items = if (!subscribe) {
                items.filterNot { it.seriesId == item.seriesId }
            } else {
                items.map { if (it.seriesId == item.seriesId) it.copy(subscribed = true) else it }
            }
            renderCurrentState(
                tab = Tab.COMING,
                guestMode = !container.redfruitAccount.hasCloudSession(),
                resetAll = false,
            )
        } else if (currentTab == Tab.DISCOVER && cachedTabs[Tab.DISCOVER] == null) {
            items = items.map { if (it.seriesId == item.seriesId) it.copy(subscribed = subscribe) else it }
        }
    }

    private fun performDeleteOnlineRecord(item: ReservationItemUi) {
        busyIds += item.seriesId
        submitList(resetAll = false)
        lifecycleScope.launch {
            try {
                if (item.cloudBacked && container.redfruitAccount.hasCloudSession()) {
                    container.redfruitAccount.deleteReservations(
                        itemIds = listOf(item.subscribeItemId),
                        isOnline = true,
                    )
                }
                container.reservationMonitor.removeLocalReleased(item.seriesId)
                cachedTabs[Tab.ONLINE]?.let { snap ->
                    cachedTabs[Tab.ONLINE] = snap.copy(
                        items = snap.items.filterNot { it.seriesId == item.seriesId },
                    )
                }
                if (currentTab == Tab.ONLINE) {
                    items = items.filterNot { it.seriesId == item.seriesId }
                }
                Toast.makeText(this@ReservationsActivity, R.string.reservations_delete_success, Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                val msg = err.message?.takeIf { it.isNotBlank() } ?: getString(R.string.error_generic)
                Toast.makeText(
                    this@ReservationsActivity,
                    getString(R.string.reservations_op_failed, msg),
                    Toast.LENGTH_SHORT,
                ).show()
            } finally {
                busyIds -= item.seriesId
                val activeSnap = tabCacheFor(currentTab)
                if (activeSnap != null) {
                    applySnapshot(currentTab, activeSnap, restoreScroll = false, resetAll = false)
                } else {
                    renderCurrentState(
                        tab = currentTab,
                        guestMode = !container.redfruitAccount.hasCloudSession(),
                        resetAll = false,
                    )
                }
            }
        }
    }

    private fun maybeRequestNotifyPermission() {
        if (promptedNotificationPermission) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ReservationNotificationCenter.hasRuntimePermission(this)) return
        lifecycleScope.launch {
            if (!container.settings.reservationNotifyEnabledNow()) return@launch
            promptedNotificationPermission = true
            requestNotifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun RedfruitReservation.toUi(forceOnline: Boolean, cloudBacked: Boolean): ReservationItemUi {
        val isOnline = if (forceOnline) true else (online == true)
        val localTracked = container.reservationMonitor.isTracked(seriesId)
        val subscribed = if (isOnline) true else (hasSubscribed || localTracked)
        val meta = ReservationNotificationPolicy.buildCardMeta(
            online = isOnline,
            episodeCount = episodeCount,
            expectedText = expectedText,
            expectedPublishTimeSec = expectedPublishTimeSec,
            hotText = hotText,
            subInfo = subInfo,
        )
        return ReservationItemUi(
            seriesId = seriesId,
            subscribeItemId = subscribeItemId,
            title = seriesTitle.ifBlank { "剧集 $seriesId" },
            cover = cover,
            description = description,
            meta = meta,
            online = isOnline,
            subscribed = subscribed,
            itemType = itemType,
            expectedText = expectedText,
            expectedPublishTimeSec = expectedPublishTimeSec,
            cloudBacked = cloudBacked,
        )
    }

    private class ReservationAdapter(
        private val onRowClick: (ReservationItemUi) -> Unit,
        private val onRowLongClick: (ReservationItemUi) -> Boolean,
        private val onRowSwipeDelete: (ReservationItemUi) -> Unit,
        private val onActionClick: (ReservationItemUi) -> Unit,
        private val onLoadMore: () -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var entries: List<ListEntry> = emptyList()

        @SuppressLint("NotifyDataSetChanged")
        fun submit(newEntries: List<ListEntry>, resetAll: Boolean = false) {
            val oldEntries = entries
            entries = newEntries
            if (resetAll || oldEntries.isEmpty() || newEntries.isEmpty()) {
                notifyDataSetChanged()
                return
            }
            val diff = DiffUtil.calculateDiff(
                object : DiffUtil.Callback() {
                    override fun getOldListSize(): Int = oldEntries.size
                    override fun getNewListSize(): Int = newEntries.size
                    override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                        val oldItem = oldEntries[oldItemPosition]
                        val newItem = newEntries[newItemPosition]
                        return when {
                            oldItem is ListEntry.Row && newItem is ListEntry.Row ->
                                oldItem.item.seriesId == newItem.item.seriesId
                            oldItem is ListEntry.Footer && newItem is ListEntry.Footer -> true
                            else -> false
                        }
                    }

                    override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                        oldEntries[oldItemPosition] == newEntries[newItemPosition]
                },
                false,
            )
            diff.dispatchUpdatesTo(this)
        }

        override fun getItemCount(): Int = entries.size

        override fun getItemViewType(position: Int): Int = when (entries[position]) {
            is ListEntry.Row -> TYPE_ROW
            is ListEntry.Footer -> TYPE_FOOTER
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
            when (viewType) {
                TYPE_FOOTER -> {
                    val view = TextView(parent.context).apply {
                        layoutParams = RecyclerView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            topMargin = WatchUi.dp(context, 4f)
                            bottomMargin = WatchUi.dp(context, 6f)
                        }
                        gravity = Gravity.CENTER
                        minHeight = WatchUi.dp(context, 36f)
                        textSize = 12f
                        setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                        setBackgroundResource(R.drawable.bg_watch_quiet)
                    }
                    FooterHolder(view)
                }
                else -> RowHolder(
                    ItemReservationBinding.inflate(LayoutInflater.from(parent.context), parent, false),
                )
            }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val entry = entries[position]) {
                is ListEntry.Row -> (holder as RowHolder).bind(entry.item)
                is ListEntry.Footer -> (holder as FooterHolder).bind(entry)
            }
        }

        inner class RowHolder(
            private val binding: ItemReservationBinding,
        ) : RecyclerView.ViewHolder(binding.root) {
            fun bind(item: ReservationItemUi) {
                val context = binding.root.context
                val coverW = WatchUi.dp(context, 38f)
                val coverH = WatchUi.dp(context, 52f)
                binding.cover.loadCoverFast(
                    url = item.cover,
                    width = coverW,
                    height = coverH,
                    radiusDp = 6f,
                )
                binding.title.text = item.title
                binding.meta.text = item.meta
                binding.meta.isVisible = item.meta.isNotBlank()

                val btn = binding.actionButton
                btn.isEnabled = !item.busy
                btn.alpha = if (item.busy) 0.6f else 1f
                when {
                    item.busy -> {
                        btn.setText(R.string.reservations_action_working)
                        btn.setBackgroundResource(R.drawable.bg_watch_quiet)
                        btn.setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
                    }
                    item.online -> {
                        btn.setText(R.string.reservations_action_watch)
                        btn.setBackgroundResource(R.drawable.bg_watch_primary)
                        btn.setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    }
                    item.subscribed -> {
                        btn.setText(R.string.reservations_action_subscribed)
                        btn.setBackgroundResource(R.drawable.bg_watch_quiet)
                        btn.setTextColor(ContextCompat.getColor(context, R.color.watch_label))
                    }
                    else -> {
                        btn.setText(R.string.reservations_action_subscribe)
                        btn.setBackgroundResource(R.drawable.bg_watch_primary)
                        btn.setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                    }
                }
                val swipeAction: (() -> Unit)? = when {
                    item.busy -> null
                    item.online -> ({ onRowSwipeDelete(item) })
                    item.subscribed -> ({ onActionClick(item) })
                    else -> null
                }
                binding.root.bindSwipeAction(
                    label = if (item.online) {
                        R.string.reservations_delete_confirm_title
                    } else {
                        R.string.reservations_cancel_confirm_title
                    },
                    onDelete = swipeAction,
                    pillText = if (item.online) {
                        R.string.reservations_delete_confirm_action
                    } else {
                        R.string.update_cancel
                    },
                    itemKey = item.seriesId,
                )
                btn.setOnClickListener {
                    if (binding.root.dismissAction()) return@setOnClickListener
                    onActionClick(item)
                }
                binding.rowContent.setOnClickListener {
                    if (binding.root.dismissAction()) return@setOnClickListener
                    onRowClick(item)
                }
                binding.rowContent.setOnLongClickListener {
                    binding.root.dismissAction()
                    onRowLongClick(item)
                }
            }
        }

        inner class FooterHolder(private val view: TextView) : RecyclerView.ViewHolder(view) {
            fun bind(footer: ListEntry.Footer) {
                view.setText(
                    if (footer.loading) R.string.reservations_loading_more
                    else R.string.reservations_load_more,
                )
                view.isEnabled = !footer.loading
                view.setOnClickListener { if (!footer.loading) onLoadMore() }
            }
        }

        private companion object {
            const val TYPE_ROW = 0
            const val TYPE_FOOTER = 1
        }
    }

    companion object {
        const val EXTRA_INITIAL_TAB = "initial_tab"
        private const val STATE_TAB = "reservation_tab"
        private const val STALE_REFRESH_MS = 30_000L
        private const val CACHE_MAX_AGE_MS = 180_000L
        private var cachedAccountKey: String = ""
        private val cachedTabs = EnumMap<Tab, TabSnapshot>(Tab::class.java)

        internal fun invalidateCache() {
            cachedTabs.clear()
        }
    }
}
