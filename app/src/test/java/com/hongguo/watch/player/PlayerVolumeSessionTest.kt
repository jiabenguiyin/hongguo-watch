// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.player

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerVolumeSessionTest {
    private fun checkSession(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(5000) {
            try {
                block()
            } finally {
                coroutineContext.cancelChildren()
            }
        }
    }

    @Test fun slowAudioDoesNotBlockInputOrReplayIntermediateMoves() = checkSession {
        val uiThread = Thread.currentThread()
        val entered = CompletableDeferred<Unit>()
        val resume = CountDownLatch(1)
        val done = CompletableDeferred<Float>()
        val writes = mutableListOf<Int>()
        val meter = mutableListOf<Int>()
        var reads = 0
        val session = PlayerVolumeSession(
            this,
            read = {
                assertNotSame(uiThread, Thread.currentThread())
                reads++
                entered.complete(Unit)
                assertTrue(resume.await(3, TimeUnit.SECONDS))
                PlayerVolumeSession.Level(5, 10)
            },
            write = { assertNotSame(uiThread, Thread.currentThread()); writes += it },
            setGain = { assertSame(uiThread, Thread.currentThread()); done.complete(it) },
            showPercent = { meter += it }, unavailable = { error("unexpected failure") },
            nowMs = { 0L },
        )
        yield()
        assertEquals(0, reads)
        session.begin()
        session.move(.1f)
        entered.await()
        repeat(30) { session.move(.15f) }
        session.move(.25f)
        resume.countDown()
        assertEquals(.9375f, done.await(), .0001f)
        assertEquals(listOf(8), writes)
        assertEquals(listOf(75), meter)
        assertEquals(1, reads)
    }

    @Test fun cancelledOrExpiredSwipeCannotWriteAfterTheAudioServiceRecovers() = checkSession {
        for (cancel in listOf(false, true)) {
            val entered = CompletableDeferred<Unit>()
            val resume = CountDownLatch(1)
            val timeChecked = CompletableDeferred<Unit>()
            val done = CompletableDeferred<Unit>()
            var current = 0L
            val writes = mutableListOf<Int>()
            val session = PlayerVolumeSession(
                this, read = {
                    entered.complete(Unit)
                    assertTrue(resume.await(3, TimeUnit.SECONDS))
                    PlayerVolumeSession.Level(2, 10)
                },
                write = { writes += it }, setGain = { done.complete(Unit) },
                showPercent = {}, unavailable = { error("unexpected failure") },
                nowMs = {
                    if (current > 500) timeChecked.complete(Unit)
                    current
                },
            )
            session.begin()
            session.move(.6f)
            entered.await()
            if (cancel) session.cancelGesture() else session.finish()
            current = if (cancel) 10L else 6000L
            resume.countDown()
            if (!cancel) timeChecked.await()
            // Separate gesture ordered after the delayed read. Only this one may write.
            session.begin()
            session.move(-.2f)
            done.await()
            assertEquals(listOf(0), writes)
        }
    }

    @Test fun fineAdjustmentKeepsItsBaselineUntilTheHardwareLevelChanges() = checkSession {
        var actual = 5
        val gains = Channel<Float>(Channel.UNLIMITED)
        val meter = mutableListOf<Int>()
        val writes = mutableListOf<Int>()
        val session = PlayerVolumeSession(
            this, read = { PlayerVolumeSession.Level(actual, 10) },
            write = { actual = it; writes += it },
            setGain = { gains.trySend(it) }, showPercent = { meter += it },
            unavailable = { error("unexpected failure") }, nowMs = { 0L },
        )
        session.begin()
        session.move(-.03f)
        assertEquals(.94f, gains.receive(), .0001f)
        session.finish()
        session.begin()
        session.move(-.02f)
        assertEquals(.90f, gains.receive(), .0001f)
        session.finish()
        assertTrue(writes.isEmpty())
        actual = 7
        session.refresh()
        assertEquals(1f, gains.receive(), .0001f)
        assertEquals(listOf(47, 45), meter)
        assertTrue(writes.isEmpty())
    }

    @Test fun deniedSystemWriteDoesNotChangePlayerGainOrDisableLaterGestures() = checkSession {
        val denied = CompletableDeferred<Unit>()
        val gains = Channel<Float>(Channel.UNLIMITED)
        var attempts = 0
        val session = PlayerVolumeSession(
            this, read = { PlayerVolumeSession.Level(6, 10) },
            write = { if (++attempts == 1) throw SecurityException() },
            setGain = { gains.trySend(it) }, showPercent = {}, unavailable = { denied.complete(Unit) },
            nowMs = { 0L },
        )
        session.begin()
        session.move(.1f)
        denied.await()
        session.begin()
        session.move(-1f)
        assertEquals(0f, gains.receive(), .0001f)
        assertEquals(2, attempts)
    }
}
