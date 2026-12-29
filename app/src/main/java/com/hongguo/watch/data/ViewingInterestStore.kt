// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.hongguo.watch.data.redfruit.RedfruitAccountManager
import com.hongguo.watch.player.PlayerDiagLog
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Only selections are cached. The selectable tags come from this account's latest response. */
internal data class ViewingInterestPage(
    val value: ViewingInterests,
    val options: Map<InterestGroup, List<String>> = emptyMap(),
)

internal data class ViewingState(
    val scope: String = "",
    val value: ViewingInterests = ViewingInterests(),
    val source: Source = Source.LOADING,
    val loading: Boolean = false,
    val failed: Boolean = false,
    val options: Map<InterestGroup, List<String>> = emptyMap(),
) {
    enum class Source { LOADING, GUEST, CLOUD, CACHED, UNKNOWN }
    val signedIn get() = scope.isNotEmpty() && scope != "guest"

    fun choices(group: InterestGroup, draft: ViewingInterests): List<String> {
        val offered = if (options.isEmpty()) group.filters else options[group].orEmpty()
        val extras = draft.labels.filter { (label, section) ->
            section == group && label !in offered && options.values.none { label in it }
        }.keys
        return extras.toList() + offered
    }

    fun unavailable(draft: ViewingInterests): String? =
        if (options.isEmpty()) null else draft.labels.keys.firstOrNull { tag -> options.values.none { tag in it } }

    fun canSubmit(draft: ViewingInterests): Boolean =
        scope.isNotEmpty() && (signedIn || source == Source.GUEST) && draft != value &&
            draft.labels.size <= ViewingInterests.MAX_LABELS
}

/** Foreground only. A guest choice and each account's last confirmed cloud copy are separate. */
internal class ViewingInterestStore(context: Context, private val account: RedfruitAccountManager) {
    private val prefs = context.getSharedPreferences("watch_interests", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(ViewingState())
    val state = mutable.asStateFlow()
    private var serial = 0
    private var refreshedAt: Long? = null

    fun bind(screen: LifecycleOwner) {
        screen.lifecycleScope.launch {
            screen.repeatOnLifecycle(Lifecycle.State.STARTED) {
                account.status.map { if (it.restoring) null else account.readerOwner() }
                    .distinctUntilChanged().collectLatest { owner ->
                        if (owner != null) load(owner, force = false)
                    }
            }
        }
    }

    private fun matches(request: Int, owner: String) =
        serial == request && account.readerOwner() == owner

    fun isCurrent(snapshot: ViewingState): Boolean =
        !account.status.value.restoring && snapshot.scope.isNotEmpty() && snapshot.scope == key(account.readerOwner())

    suspend fun inherit(scope: String) {
        val owner = account.readerOwner()
        if (owner != "guest" && scope == key(owner)) load(owner, force = true)
    }

    private suspend fun load(owner: String, force: Boolean) {
        val slot = key(owner)
        val current = state.value
        if (!force && current.scope == slot) {
            if (current.source == ViewingState.Source.GUEST) return
            val age = refreshedAt?.let { SystemClock.elapsedRealtime() - it }
            if (age != null && age in 0 until 10 * 60_000L && !current.failed) return
        }
        val id = ++serial
        if (current.scope != slot) {
            mutable.value = ViewingState(scope = slot, loading = true)
            refreshedAt = null
        }
        val previous = withContext(Dispatchers.IO) {
            val location = if (owner == "guest") "local_guest" else "cloud_$slot"
            ViewingInterests.decode(prefs.getString(location, null))
        }
        if (!matches(id, owner)) return
        val fallback = when {
            owner == "guest" -> ViewingState(slot, previous ?: ViewingInterests(), ViewingState.Source.GUEST)
            previous != null -> ViewingState(slot, previous, ViewingState.Source.CACHED)
            else -> ViewingState(slot, source = ViewingState.Source.UNKNOWN)
        }
        if (owner == "guest") {
            mutable.value = fallback
            return
        }
        mutable.value = fallback.copy(loading = true)
        val cloud = try {
            checkCloud(saving = false, budgetMs = 12_000L) { account.readViewingInterests(owner) }
        } catch (cancel: CancellationException) {
            if (matches(id, owner)) mutable.value = fallback
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (!matches(id, owner)) return
        if (cloud == null) {
            mutable.value = fallback.copy(failed = true)
            return
        }
        prefs.edit().putString("cloud_$slot", cloud.value.encode()).apply()
        refreshedAt = SystemClock.elapsedRealtime()
        mutable.value = ViewingState(slot, cloud.value, ViewingState.Source.CLOUD, options = cloud.options)
    }

    fun saveGuest(scope: String, value: ViewingInterests): Boolean {
        if (scope != "guest" || account.status.value.restoring || account.isLoggedIn() ||
            state.value.scope != scope || state.value.source != ViewingState.Source.GUEST
        ) return false
        ++serial
        prefs.edit().putString("local_$scope", value.encode()).apply()
        mutable.value = ViewingState(scope, value, ViewingState.Source.GUEST)
        return true
    }

    suspend fun saveToCloud(original: ViewingState, target: ViewingInterests): Boolean {
        val owner = account.readerOwner()
        if (owner == "guest" || original.scope != key(owner) || state.value.scope != original.scope ||
            !original.canSubmit(target)
        ) return false
        val id = ++serial
        val previous = state.value
        mutable.value = previous.copy(loading = true)
        try {
            val result = checkCloud(saving = true, budgetMs = 25_000L) {
                val baseline = when {
                    original.source == ViewingState.Source.CLOUD -> original.value
                    previous.source == ViewingState.Source.CLOUD -> previous.value
                    else -> account.readViewingInterests(owner).value
                }
                if (!matches(id, owner)) throw CancellationException("账号已切换")
                val changes = baseline.withEdits(original.value, target)
                if (changes == baseline) baseline else account.saveViewingInterests(owner, baseline, changes)
            } ?: return false
            if (!matches(id, owner)) return false
            prefs.edit().putString("cloud_${original.scope}", result.encode()).apply()
            refreshedAt = SystemClock.elapsedRealtime()
            mutable.value = ViewingState(original.scope, result, ViewingState.Source.CLOUD, options = previous.options)
            return true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return false
        } finally {
            if (matches(id, owner) && mutable.value.loading) {
                refreshedAt = null
                val source = if (previous.source == ViewingState.Source.UNKNOWN ||
                    previous.source == ViewingState.Source.LOADING
                ) ViewingState.Source.UNKNOWN else ViewingState.Source.CACHED
                mutable.value = previous.copy(source = source, loading = false, failed = true)
            }
        }
    }

    private suspend fun <T : Any> checkCloud(
        saving: Boolean, budgetMs: Long, block: suspend () -> T,
    ): T? {
        val start = SystemClock.elapsedRealtime()
        val operation = if (saving) "save" else "read"
        var outcome = "ok"
        try {
            return withTimeoutOrNull(budgetMs) { block() }
                ?: run { outcome = "timeout"; null }
        } catch (cancel: CancellationException) {
            outcome = "cancelled"
            throw cancel
        } catch (error: Exception) {
            outcome = when (error) {
                is java.net.SocketTimeoutException -> "timeout"
                is java.net.SocketException, is java.net.UnknownHostException -> "network"
                else -> "unconfirmed"
            }
            throw error
        } finally {
            if (outcome != "cancelled") {
                val line = "ViewingInterests op=$operation result=$outcome ms=${SystemClock.elapsedRealtime() - start}"
                if (outcome == "ok") PlayerDiagLog.i(line) else PlayerDiagLog.w(line)
            }
        }
    }

    companion object {
        internal fun key(owner: String): String {
            if (owner == "guest") return owner
            val bytes = MessageDigest.getInstance("SHA-256").digest("watch-interests:$owner".toByteArray())
            return bytes.take(16).joinToString("") { "%02x".format(it) }
        }
    }
}
