// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.data

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class AudioStreamRoutePlanTest {
    @Test fun triesPrimaryReplicasBeforeOneFallback() {
        val calls = mutableListOf<String>()
        val result = AudioStreamRoutePlan.resolve(
            listOf("a", "a", "b"), listOf(74L, 1L), {},
            { host, tone ->
                calls += "GET:$host:$tone"
                AudioStreamRoutePlan.Attempt<String>()
            },
            { host, tone ->
                calls += "POST:$host:$tone"
                AudioStreamRoutePlan.Attempt(value = "ok")
            },
        )
        assertEquals("ok", result)
        assertEquals(listOf("GET:a:74", "GET:b:74", "POST:a:74"), calls)
    }

    @Test fun wrongToneMovesOnWithoutRepeatingReplicas() {
        val calls = mutableListOf<String>()
        val result = AudioStreamRoutePlan.resolve(
            listOf("a", "b"), listOf(74L, 74L, 1L), {},
            { host, tone ->
                calls += "GET:$host:$tone"
                if (tone == 74L) AudioStreamRoutePlan.Attempt<String>(noSuchTone = true)
                else AudioStreamRoutePlan.Attempt(value = "ok")
            },
            { _, _ -> error("legacy must not be attempted") },
        )
        assertEquals("ok", result)
        assertEquals(listOf("GET:a:74", "GET:a:1"), calls)
    }

    @Test fun transportFailuresDoNotMultiplyByToneCount() {
        val calls = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            AudioStreamRoutePlan.resolve<String>(
                listOf("a", "b"), listOf(74L, 1L, 0L), {},
                { host, tone -> calls += "GET:$host:$tone"; throw IOException("network") },
                { host, tone -> calls += "POST:$host:$tone"; throw IOException("network") },
            )
        }
        assertEquals(listOf("GET:a:74", "GET:b:74", "POST:a:74"), calls)
    }

    @Test fun denialOrCancellationDoesNotTryAnotherRoute() {
        for (denial in listOf(IllegalStateException("HTTP 429"), IllegalStateException("HTTP 403"),
            IOException("请求已取消"))) {
            var calls = 0
            val caught = assertThrows(Exception::class.java) {
                AudioStreamRoutePlan.resolve<String>(
                    listOf("a", "b"), listOf(74L, 1L), {},
                    { _, _ -> calls++; throw denial },
                    { _, _ -> calls++; error("legacy must not be attempted") },
                )
            }
            assertSame(denial, caught)
            assertEquals(1, calls)
        }
    }

    @Test fun emptyResponseDoesNotCycleThroughUnrelatedVoices() {
        val calls = mutableListOf<Long>()
        assertThrows(IllegalStateException::class.java) {
            AudioStreamRoutePlan.resolve<String>(listOf("a", "b"), listOf(74L, 1L, 0L), {},
                { _, tone -> calls += tone; AudioStreamRoutePlan.Attempt() },
                { _, tone -> calls += tone; AudioStreamRoutePlan.Attempt() })
        }
        assertEquals(listOf(74L, 74L, 74L), calls)
    }

    @Test fun explicitFallbackToneMismatchCanSelectAnotherVoice() {
        val calls = mutableListOf<Long>()
        val value = AudioStreamRoutePlan.resolve<String>(listOf("a"), listOf(74L, 1L), {},
            { _, tone -> calls += tone; AudioStreamRoutePlan.Attempt(if (tone == 1L) "ok" else null) },
            { _, tone -> calls += tone; AudioStreamRoutePlan.Attempt(noSuchTone = true) })
        assertEquals("ok", value)
        assertEquals(listOf(74L, 74L, 1L), calls)
    }

    @Test fun businessRejectionDoesNotTriggerOtherEndpoints() {
        var calls = 0
        assertThrows(ContentStatusException::class.java) {
            AudioStreamRoutePlan.resolve<String>(listOf("a", "b"), listOf(1L, 0L), {},
                { _, _ -> calls++; throw ContentStatusException("提示", 101000, false) },
                { _, _ -> calls++; error("unexpected") })
        }
        assertEquals(1, calls)
    }

    @Test fun budgetIsCheckedBeforeEveryAttempt() {
        var calls = 0
        val expired = IOException("deadline reached")
        val caught = assertThrows(IOException::class.java) {
            AudioStreamRoutePlan.resolve<String>(
                listOf("a", "b"), listOf(74L, 1L),
                { if (calls == 1) throw expired },
                { _, _ -> calls++; AudioStreamRoutePlan.Attempt() },
                { _, _ -> error("legacy must not be attempted") },
            )
        }
        assertSame(expired, caught)
        assertEquals(1, calls)
    }
}
