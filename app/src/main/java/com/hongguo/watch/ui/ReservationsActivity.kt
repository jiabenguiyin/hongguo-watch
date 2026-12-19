package com.hongguo.watch.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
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
import androidx.recyclerview.widget.ListAdapter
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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

    private sealed class ListEntry {
        data class Row(val item: ReservationItemUi) : ListEntry()
        data class Footer(val loading: Boolean) : ListEntry()
    }

    private lateinit var binding: ActivityReservationsBinding
    private val container get() = (application as HongguoWatchApp).container
    private var currentTab = Tab.DISCOVER
    private var loadJob: Job? = null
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

    private val adapter = ReservationAdapter(
        onRowClick = ::openItemDetail,
        onRowLongClick = ::onItemLongClicked,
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
        if (WatchUi.useRoundLayout(this)) binding.reservationList.itemAnimator = null
        binding.reservationList.adapter = adapter
        binding.reservationList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0 || !hasMore || loadingMore) return
                if (!recyclerView.canScrollVertically(1)) {
                    loadMore()
                }
            }
        })

        binding.backButton.setOnClickListener { finish() }
        binding.tabDiscover.setOnClickListener { selectTab(Tab.DISCOVER) }
        binding.tabComing.setOnClickListener { selectTab(Tab.COMING) }
        binding.tabOnline.setOnClickListener { selectTab(Tab.ONLINE) }
        binding.swipeRefresh.setColorSchemeResources(R.color.accent)
        binding.swipeRefresh.setDistanceToTriggerSync(WatchUi.dp(this, 104f))
        binding.swipeRefresh.setOnRefreshListener { reload(fromSwipe = true) }

        highlightTabs()
        reload(fromSwipe = false)
    }

    override fun onResume() {
        super.onResume()
        if (recreateForDisplaySizeChange()) return
        if (WatchUi.isCompactWatch(this)) WatchUi.applyImmersive(this)
        applyChrome()
        // 从登录页或详情页返回后刷新当前分段状态
        reload(fromSwipe = false)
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

    private fun selectTab(tab: Tab) {
        if (currentTab == tab && items.isNotEmpty()) return
        currentTab = tab
        highlightTabs()
        reload(fromSwipe = false)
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

    private fun reload(fromSwipe: Boolean) {
        loadJob?.cancel()
        loadingMore = false
        hasMore = false
        nextOffset = 0
        sessionId = ""
        discoverUsesEditorFallback = false
        val tab = currentTab
        if (!fromSwipe) {
            binding.loading.isVisible = items.isEmpty()
            binding.emptyContainer.isVisible = false
        }
        loadJob = lifecycleScope.launch {
            try {
                container.redfruitAccount.awaitRestored()
                val loggedIn = container.redfruitAccount.hasCloudSession()
                if (!loggedIn) {
                    renderGuestTab(tab)
                    return@launch
                }
                when (tab) {
                    Tab.DISCOVER -> {
                        val result = container.redfruitAccount.discoverReservations(offset = 0)
                        if (currentTab != tab) return@launch
                        if (result == null) {
                            renderGuestTab(tab)
                            return@launch
                        }
                        discoverUsesEditorFallback = result.first == RedfruitReservationTab.EDITOR_DISCOVER
                        val page = result.second
                        hasMore = page.hasMore
                        nextOffset = page.nextOffset
                        sessionId = page.sessionId
                        items = page.items.map { it.toUi(forceOnline = false, cloudBacked = true) }
                        renderItems(emptyRes = R.string.reservations_empty_discover)
                    }
                    Tab.COMING -> {
                        val page = container.redfruitAccount.libraryReservationPage(
                            tab = RedfruitReservationTab.COMING,
                            offset = 0,
                        )
                        if (currentTab != tab) return@launch
                        if (page == null) {
                            renderGuestTab(tab)
                            return@launch
                        }
                        hasMore = page.hasMore
                        nextOffset = page.nextOffset
                        sessionId = page.sessionId
                        container.reservationMonitor.absorbCloudComing(page.items)
                        if (page.onlineUnreadCountText.isNotBlank()) {
                            container.reservationMonitor.recordUnreadSummary(page.onlineUnreadCountText)
                        }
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
                        items = cloudItems + localOnly
                        renderItems(emptyRes = R.string.reservations_empty_coming)
                    }
                    Tab.ONLINE -> {
                        val page = container.redfruitAccount.libraryReservationPage(
                            tab = RedfruitReservationTab.ONLINE,
                            offset = 0,
                        )
                        if (currentTab != tab) return@launch
                        if (page == null) {
                            renderGuestTab(tab)
                            return@launch
                        }
                        hasMore = page.hasMore
                        nextOffset = page.nextOffset
                        sessionId = page.sessionId
                        // 进入「已上线」后刷新未读摘要，避免旧红点残留
                        container.reservationMonitor.recordUnreadSummary("")
                        items = page.items.map { it.toUi(forceOnline = true, cloudBacked = true) }
                        renderItems(emptyRes = R.string.reservations_empty_online)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                if (currentTab != tab) return@launch
                if (err is RedfruitCloudException && err.authenticationRejected) {
                    renderGuestTab(tab)
                } else {
                    items = emptyList()
                    submitList()
                    showEmpty(
                        message = err.message?.takeIf { it.isNotBlank() }
                            ?: getString(R.string.reservations_load_failed),
                        actionLabel = getString(R.string.reservations_retry_action),
                    ) { reload(fromSwipe = false) }
                }
            } finally {
                binding.loading.isVisible = false
                binding.swipeRefresh.isRefreshing = false
            }
        }
    }

    private fun renderGuestTab(tab: Tab) {
        hasMore = false
        nextOffset = 0
        sessionId = ""
        when (tab) {
            Tab.DISCOVER -> {
                items = emptyList()
                submitList()
                showEmpty(
                    message = getString(R.string.reservations_discover_need_login),
                    actionLabel = getString(R.string.reservations_login_action),
                ) {
                    startActivity(Intent(this, AccountSyncActivity::class.java))
                }
            }
            Tab.COMING -> {
                items = container.reservationMonitor.trackedPending().map { tracked ->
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
                if (items.isEmpty()) {
                    submitList()
                    showEmpty(
                        message = getString(R.string.reservations_empty_coming_guest),
                        actionLabel = getString(R.string.reservations_login_action),
                    ) {
                        startActivity(Intent(this, AccountSyncActivity::class.java))
                    }
                } else {
                    binding.emptyContainer.isVisible = false
                    submitList()
                }
            }
            Tab.ONLINE -> {
                items = container.reservationMonitor.releasedHistory().map { released ->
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
                if (items.isEmpty()) {
                    submitList()
                    showEmpty(
                        message = getString(R.string.reservations_empty_online_guest),
                        actionLabel = getString(R.string.reservations_login_action),
                    ) {
                        startActivity(Intent(this, AccountSyncActivity::class.java))
                    }
                } else {
                    binding.emptyContainer.isVisible = false
                    submitList()
                }
            }
        }
    }

    private fun loadMore() {
        if (!hasMore || loadingMore) return
        val tab = currentTab
        loadingMore = true
        submitList()
        lifecycleScope.launch {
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
                    if (tab == Tab.COMING) container.reservationMonitor.absorbCloudComing(page.items)
                    hasMore = page.hasMore
                    nextOffset = page.nextOffset
                    sessionId = page.sessionId
                    val existing = items.mapTo(HashSet()) { it.seriesId }
                    val appended = page.items
                        .map { it.toUi(forceOnline = tab == Tab.ONLINE, cloudBacked = true) }
                        .filter { it.seriesId !in existing }
                    items = items + appended
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                hasMore = false
            } finally {
                loadingMore = false
                if (currentTab == tab) submitList()
            }
        }
    }

    private fun renderItems(emptyRes: Int) {
        if (items.isEmpty()) {
            submitList()
            showEmpty(message = getString(emptyRes))
        } else {
            binding.emptyContainer.isVisible = false
            submitList()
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

    private fun submitList() {
        val entries = buildList<ListEntry>(items.size + 1) {
            for (item in items) {
                add(ListEntry.Row(item.copy(busy = item.seriesId in busyIds)))
            }
            if (hasMore) {
                add(ListEntry.Footer(loading = loadingMore))
            }
        }
        adapter.submitList(entries)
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
        submitList()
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
                items = if (currentTab == Tab.COMING && !subscribe) {
                    items.filterNot { it.seriesId == item.seriesId }
                } else {
                    items.map {
                        if (it.seriesId == item.seriesId) it.copy(subscribed = subscribe) else it
                    }
                }
                if (items.isEmpty() && currentTab == Tab.COMING) {
                    renderItems(
                        if (container.redfruitAccount.hasCloudSession()) R.string.reservations_empty_coming
                        else R.string.reservations_empty_coming_guest,
                    )
                }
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
                submitList()
            }
        }
    }

    private fun performDeleteOnlineRecord(item: ReservationItemUi) {
        busyIds += item.seriesId
        submitList()
        lifecycleScope.launch {
            try {
                if (item.cloudBacked && container.redfruitAccount.hasCloudSession()) {
                    container.redfruitAccount.deleteReservations(
                        itemIds = listOf(item.subscribeItemId),
                        isOnline = true,
                    )
                }
                container.reservationMonitor.removeLocalReleased(item.seriesId)
                items = items.filterNot { it.seriesId == item.seriesId }
                Toast.makeText(this@ReservationsActivity, R.string.reservations_delete_success, Toast.LENGTH_SHORT).show()
                if (items.isEmpty()) {
                    renderItems(
                        if (container.redfruitAccount.hasCloudSession()) R.string.reservations_empty_online
                        else R.string.reservations_empty_online_guest,
                    )
                }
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
                submitList()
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
        private val onActionClick: (ReservationItemUi) -> Unit,
        private val onLoadMore: () -> Unit,
    ) : ListAdapter<ListEntry, RecyclerView.ViewHolder>(Diff) {
        override fun getItemViewType(position: Int): Int = when (getItem(position)) {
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
            when (val entry = getItem(position)) {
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
                btn.setOnClickListener { onActionClick(item) }
                binding.root.setOnClickListener { onRowClick(item) }
                binding.root.setOnLongClickListener { onRowLongClick(item) }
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

        private object Diff : DiffUtil.ItemCallback<ListEntry>() {
            override fun areItemsTheSame(oldItem: ListEntry, newItem: ListEntry): Boolean = when {
                oldItem is ListEntry.Row && newItem is ListEntry.Row -> oldItem.item.seriesId == newItem.item.seriesId
                oldItem is ListEntry.Footer && newItem is ListEntry.Footer -> true
                else -> false
            }

            override fun areContentsTheSame(oldItem: ListEntry, newItem: ListEntry): Boolean = oldItem == newItem
        }

        private companion object {
            const val TYPE_ROW = 0
            const val TYPE_FOOTER = 1
        }
    }

    companion object {
        const val EXTRA_INITIAL_TAB = "initial_tab"
        private const val STATE_TAB = "reservation_tab"
    }
}
