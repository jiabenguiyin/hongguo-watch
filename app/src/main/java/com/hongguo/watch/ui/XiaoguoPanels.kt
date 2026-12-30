// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.content.Intent
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.hongguo.watch.R
import com.hongguo.watch.data.AppContainer
import com.hongguo.watch.data.AssistantTask
import com.hongguo.watch.data.XiaoguoFailure
import com.hongguo.watch.data.XiaoguoHistory
import com.hongguo.watch.data.model.Series
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

internal class XiaoguoPanels(
    private val host: XiaoguoActivity,
    private val container: AppContainer,
    private val owner: String,
    private val openTitle: (Series) -> Unit,
    private val fillDraft: (String) -> Unit,
) {
    private data class HistoryPayload(
        val entries: List<XiaoguoHistory.Entry>,
        val local: Boolean,
        val webSessionFallback: Boolean = false,
    )

    private sealed interface SubscriptionPayload {
        data class Ready(val tasks: List<AssistantTask>) : SubscriptionPayload
        data object WebSessionRestricted : SubscriptionPayload
    }

    private fun note(text: String) = Toast.makeText(host, text, Toast.LENGTH_SHORT).show()
    private fun valid() = owner == container.redfruitAccount.readerOwner() &&
        host.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !host.isFinishing

    private fun <T> load(title: String, fetch: suspend () -> T, render: (T) -> Unit) {
        if (!valid()) return
        val progress = WatchPanel(host, title).apply { message(host.getText(R.string.loading)) }
        val request = host.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = withTimeout(18_000L) { fetch() }
                progress.dismiss()
                if (valid()) render(result)
            } catch (_: TimeoutCancellationException) {
                if (valid()) note("加载超时，请稍后重试")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (valid()) note("暂时无法核对，请稍后刷新")
            } finally {
                progress.dismiss()
            }
        }
        progress.setOnCancelListener { request.cancel() }
        progress.show()
        request.start()
    }

    fun recent() {
        val title = host.getString(R.string.xiaoguo_recent)
        load(title, {
            if (owner == "guest") {
                container.repository.recentHistory() to false
            } else {
                try {
                    container.redfruitAccount.assistantRecent(owner) to true
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    val local = container.repository.recentHistory()
                    if (local.isNotEmpty()) local to false else throw error
                }
            }
        }) { (records, cloud) ->
            WatchPanel(host, title).apply {
                if (owner != "guest") {
                    message(if (cloud) "红果账号 · 云端最近在看" else "红果账号 · 本机已同步记录", 11f)
                }
                if (records.isEmpty()) message(host.getText(R.string.empty_history))
                for (row in records.take(20)) {
                    option(row.seriesTitle + " · 第 " + row.episodeNumber + " 集") {
                        if (valid()) openTitle(Series(row.seriesId, row.seriesTitle, row.cover, episodeCount = row.episodeCount))
                    }
                }
                show()
            }
        }
    }

    fun history() {
        val title = host.getString(R.string.xiaoguo_history)
        load(title, {
            if (owner == "guest") {
                HistoryPayload(container.xiaoguoHistory.read(owner), local = true)
            } else {
                try {
                    HistoryPayload(container.xiaoguo.history(owner), local = false)
                } catch (failure: XiaoguoFailure) {
                    if (!failure.isWebSessionRestricted) throw failure
                    HistoryPayload(container.xiaoguoHistory.read(owner), local = true, webSessionFallback = true)
                }
            }
        }) { payload ->
            WatchPanel(host, title).apply {
                val subtitle = when {
                    payload.webSessionFallback -> host.getString(R.string.xiaoguo_history_web_qr_note)
                    payload.local -> host.getString(R.string.xiaoguo_history_note)
                    else -> "红果账号 · 最近的云端回答"
                }
                message(subtitle, 11f)
                if (payload.entries.isEmpty()) {
                    message(if (payload.local) host.getString(R.string.xiaoguo_history_empty) else "云端暂无历史回答")
                }
                payload.entries.forEach { row ->
                    option(row.question.take(52)) {
                        if (valid()) WatchPanel(host, title).apply {
                            message(row.question)
                            message(row.answer)
                            show()
                        }
                    }
                }
                if (payload.local && payload.entries.isNotEmpty()) option(host.getString(R.string.xiaoguo_history_clear)) {
                    host.confirmWatchAction(R.string.xiaoguo_history_clear, host.getText(R.string.xiaoguo_history_clear_note),
                        R.string.interests_reset) {
                        host.lifecycleScope.launch {
                            try {
                                container.xiaoguoHistory.clear(owner)
                                note("已清空本机回答")
                            } catch (_: java.io.IOException) {
                                note("未能清空本机回答")
                            }
                        }
                    }
                }
                show()
            }
        }
    }

    fun reminders() {
        WatchPanel(host, host.getText(R.string.xiaoguo_notify)).apply {
            option(host.getText(R.string.mine_reservation_title)) {
                host.startActivity(Intent(host, ReservationsActivity::class.java))
            }
            if (owner == "guest") {
                message("登录红果账号后可管理小果的云端订阅。")
                option("登录红果账号") { host.startActivity(Intent(host, AccountSyncActivity::class.java)) }
            } else {
                option("我的订阅") { subscriptions(1) }
                option("推荐订阅") { subscriptions(0) }
                option("已失效") { subscriptions(2) }
                option("已完成") { subscriptions(3) }
            }
            show()
        }
    }

    private fun subscriptions(status: Int) {
        val title = listOf("推荐订阅", "我的订阅", "已失效", "已完成")[status]
        load(title, {
            try {
                SubscriptionPayload.Ready(container.xiaoguo.subscriptions(owner, status))
            } catch (failure: XiaoguoFailure) {
                if (!failure.isWebSessionRestricted) throw failure
                SubscriptionPayload.WebSessionRestricted
            }
        }) { payload ->
            WatchPanel(host, title).apply {
                when (payload) {
                    is SubscriptionPayload.WebSessionRestricted -> {
                        message(host.getString(R.string.xiaoguo_subscriptions_web_qr_note))
                        option(host.getText(R.string.mine_reservation_title)) {
                            host.startActivity(Intent(host, ReservationsActivity::class.java))
                        }
                        option(host.getText(R.string.account_sync_title)) {
                            host.startActivity(Intent(host, AccountSyncActivity::class.java))
                        }
                    }
                    is SubscriptionPayload.Ready -> {
                        if (payload.tasks.isEmpty()) message("红果云端暂无此类订阅")
                        payload.tasks.forEach { task -> option(task.title) { if (valid()) detail(status, task) } }
                    }
                }
                show()
            }
        }
    }

    private fun detail(status: Int, task: AssistantTask) {
        WatchPanel(host, task.title).apply {
            if (task.detail.isNotBlank()) message(task.detail)
            if (status == 0 && task.create.isNotBlank()) {
                message(task.create)
                option("填入提问框") { if (valid()) fillDraft(task.create) }
            } else if (task.status == status && status in 1..2 && task.id.isNotBlank()) {
                val action = if (status == 1) "取消订阅" else "恢复订阅"
                message("在红果账号中" + action + "？此操作也会影响手机端。")
                actions(action) {
                    dismiss()
                    load(action, { container.xiaoguo.changeSubscription(owner, task) }) { confirmed ->
                        note(if (confirmed) "云端已确认" else "云端未确认，请刷新核对")
                        subscriptions(status)
                    }
                }
            }
            show()
        }
    }
}
