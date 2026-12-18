package com.hongguo.watch.player

import android.os.SystemClock

/** Bounded process-memory ring of coarse panel events; no touch or layout coordinates are stored. */
internal object PanelTouchTrace {
    enum class Panel { DOWNLOAD_TASK, DOWNLOAD_BATCH_CONFIRM, DOWNLOAD_QUALITY_CONFIRM, APP_NOTICE, WELCOME_NOTICE }
    enum class Event { OPEN, CLOSE, FOCUS, DOWN, UP, CANCEL, CLICK, BACK_KEY }
    enum class Button { BACK, PAUSE, RESUME, RETRY, CANCEL_DOWNLOAD, QUALITY, APPROVE, DECLINE, ACKNOWLEDGE }
    enum class Region { TOP, MIDDLE, BOTTOM, OUTSIDE }

    data class Entry(
        val time: Long, val panel: Panel, val event: Event, val focused: Boolean,
        val button: Button?, val region: Region?,
    )

    internal class Buffer(private val capacity: Int = 96, private val ttlMs: Long = 600_000) {
        private data class Timed(val elapsed: Long, val entry: Entry)
        private val entries = ArrayDeque<Timed>()
        @Synchronized fun add(now: Long, entry: Entry) {
            prune(now)
            while (entries.size >= capacity) entries.removeFirst()
            entries.addLast(Timed(now, entry))
        }
        @Synchronized fun snapshot(now: Long): List<Entry> {
            prune(now)
            return entries.map { it.entry }
        }
        private fun prune(now: Long) {
            while (entries.firstOrNull()?.let { now - it.elapsed >= ttlMs } == true) entries.removeFirst()
        }
    }

    private val buffer = Buffer()
    fun record(
        panel: Panel, event: Event, focused: Boolean, button: Button? = null, region: Region? = null,
    ) {
        buffer.add(SystemClock.elapsedRealtime(),
            Entry(System.currentTimeMillis(), panel, event, focused, button, region))
    }
    fun snapshot() = buffer.snapshot(SystemClock.elapsedRealtime())

    fun region(position: Float, height: Int): Region = when {
        !position.isFinite() || height <= 0 || position < 0 || position >= height -> Region.OUTSIDE
        position < height / 3f -> Region.TOP
        position < height * 2f / 3f -> Region.MIDDLE
        else -> Region.BOTTOM
    }
}
