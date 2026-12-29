// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.ui

import android.os.SystemClock
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.hongguo.watch.R
import com.hongguo.watch.data.AppContainer
import com.hongguo.watch.data.ContentRepository.FavoriteTarget
import com.hongguo.watch.data.model.Series
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Observe one show only while its menu is open. No polling or network lookups on the player path. */
internal class PlayerFavoriteButton(
    private val owner: LifecycleOwner,
    private val button: MaterialButton,
    private val container: AppContainer,
    private val canChange: (String) -> Boolean,
) {
    private val repo = container.repository
    private val selection = MutableStateFlow<Series?>(null)
    private var target: FavoriteTarget? = null
    private var pending: FavoriteTarget? = null
    private var lastTap = -1L

    init {
        button.setOnClickListener { change() }
        owner.lifecycleScope.launch {
            owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(selection, container.redfruitAccount.status, container.accountSync.status) { show, account, _ ->
                    if (show == null || account.restoring) null else repo.favoriteTarget(show.id)
                }.distinctUntilChanged().collectLatest { next ->
                    target = null
                    button.isEnabled = false
                    if (next == null) return@collectLatest
                    try {
                        next.observe().distinctUntilChanged().collect { added ->
                            if (selection.value?.id == next.seriesId) {
                                target = next
                                render(added)
                            }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        target = null
                        button.isEnabled = false
                        if (canChange(next.seriesId)) failure()
                    }
                }
            }
        }
    }

    fun bind(series: Series?) {
        if (selection.value?.id != series?.id) {
            target = null
            lastTap = -1L
            render(false)
        }
        selection.value = series
    }

    private fun render(added: Boolean) {
        button.isSelected = added
        button.setText(if (added) R.string.favorite_added else R.string.favorite)
        button.setIconResource(if (added) R.drawable.ic_favorite else R.drawable.ic_watch_heart)
        val color = if (added) R.color.accent else R.color.text_primary
        button.setIconTintResource(color)
        button.setTextColor(button.context.getColor(color))
        button.contentDescription = button.context.getString(
            if (added) R.string.player_favorite_remove else R.string.player_favorite_add,
        )
        button.isEnabled = target != null && pending == null
    }

    private fun change() {
        val show = selection.value ?: return
        val current = target ?: return
        if (current.seriesId != show.id || pending != null || !canChange(show.id)) return
        val now = SystemClock.elapsedRealtime()
        if (lastTap >= 0 && now - lastTap < 400L) return
        lastTap = now
        val added = !button.isSelected
        pending = current
        button.isEnabled = false
        owner.lifecycleScope.launch {
            try {
                // Finish an accepted local transaction even if the user immediately returns to details.
                val saved = withContext(NonCancellable) {
                    val count = repo.setPlayerFavorite(current, show, added) ?: return@withContext false
                    if (added) container.chaseUpdates.seedIfAbsent(show.id, count)
                    else container.chaseUpdates.clear(show.id)
                    true
                }
                if (target == current && canChange(show.id)) {
                    if (saved) render(added) else failure()
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                if (target == current && canChange(show.id)) failure()
            } finally {
                pending = null
                button.isEnabled = target != null
            }
        }
    }

    private fun failure() {
        lastTap = -1L
        Toast.makeText(button.context, R.string.player_favorite_failed, Toast.LENGTH_SHORT).show()
    }
}
