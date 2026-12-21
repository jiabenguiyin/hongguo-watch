// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

/** A numeric summary is not a read receipt. Use the online feed the user actually saw. */
internal object ReservationBadgePolicy {
    private val count = Regex("[0-9]+")

    fun visible(text: String): String {
        val clean = text.trim()
        return if (count.find(clean)?.value?.toIntOrNull() == 0) "" else clean
    }

    fun resolve(
        previous: String,
        summary: String?,
        seen: List<String>?,
        online: List<String>?,
        stale: Boolean,
    ): String {
        if (stale) return previous
        if (online != null && online.isEmpty()) return ""
        if (seen == null) return visible(summary ?: previous)
        if (online == null) return if (summary != null && visible(summary).isEmpty()) "" else previous
        // Only new releases ahead of the previously viewed feed count. Older rows can
        // enter the tail when a subscription is removed or page sizes differ.
        val known = seen.toHashSet()
        val newCount = online.distinct().takeWhile { it !in known }.size
        if (newCount == 0 || (summary != null && visible(summary).isEmpty())) return ""
        val reported = summary?.let { count.find(it)?.value?.toIntOrNull() }
        return minOf(reported ?: newCount, newCount).toString()
    }
}
