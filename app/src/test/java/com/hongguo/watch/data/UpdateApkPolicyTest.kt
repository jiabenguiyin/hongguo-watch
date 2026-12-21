package com.hongguo.watch.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class UpdateApkPolicyTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun pendingUpdateSurvivesSlowReadersAndRestartsUntilExpiry() {
        val received = 1_798_000_000_000L
        for (delay in listOf(1_500L, 3_562L, 30_000L, 600_000L, UpdateApkPolicy.retentionMs - 1)) {
            assertFalse(UpdateApkPolicy.expired(received, received + delay))
        }
        assertTrue(UpdateApkPolicy.expired(received, received + UpdateApkPolicy.retentionMs))
        assertFalse(UpdateApkPolicy.expired(received, received - 60_000))
    }

    @Test fun compareInstalledBuildRatherThanLifecycleOrTagOnly() {
        assertFalse(UpdateApkPolicy.alreadyInstalled(84, "0.7.8", 85, "0.7.9"))
        assertFalse(UpdateApkPolicy.alreadyInstalled(85, "0.7.9", 86, "0.7.9"))
        assertFalse(UpdateApkPolicy.alreadyInstalled(85, "0.7.9-dev", 85, "0.7.9"))
        assertFalse(UpdateApkPolicy.alreadyInstalled(85, "0.7.9", 0, null))
        assertTrue(UpdateApkPolicy.alreadyInstalled(86, "0.7.9", 86, "0.7.9"))
        assertTrue(UpdateApkPolicy.alreadyInstalled(87, "0.8.0", 86, "0.7.9"))
    }

    @Test fun hotfixDoesNotReplaceFileHandedToInstaller() {
        val name = "hongguo-watch-0.7.9-universal.apk"
        val a = UpdateApkPolicy.storageName(name, 85, "a".repeat(64))
        val b = UpdateApkPolicy.storageName(name, 86, "b".repeat(64))
        assertNotEquals(a, b)
        assertEquals(a, UpdateApkPolicy.storageName(name, 85, "A".repeat(64)))
        assertTrue(a.endsWith(".apk"))
        assertNotEquals(UpdateApkPolicy.storageName(name, 85, null), UpdateApkPolicy.storageName(name, 86, null))
        assertEquals(name, UpdateApkPolicy.storageName(name, null, "../bad"))
    }

    @Test fun receivingLastByteIsNotVerification() {
        assertEquals(50, UpdateApkPolicy.progress(500, 1_000))
        assertEquals(99, UpdateApkPolicy.progress(1_000, 1_000))
        assertEquals(99, UpdateApkPolicy.progress(30_000_000, -1))
    }

    @Test fun exportedCopyMustMatchTheWholeVerifiedFile() {
        val data = ByteArray(82_124) { it.toByte() }
        val received = temp.newFile("approved.apk").apply { writeBytes(data) }
        val digest = UpdateApkInstaller.sha256Hex(received)
        assertFalse(digest.isNullOrBlank())
        fun streamed(copy: ByteArray) = copy.inputStream().use { UpdateApkInstaller.sha256Hex(it, received.length()) }
        assertEquals(digest, streamed(data))
        assertEquals(null, streamed(data.copyOf(data.size - 1)))
        assertEquals(null, streamed(data.copyOf(data.size + 1)))
        assertNotEquals(digest, streamed(data.clone().also { it[60_000] = 0 }))
    }

    @Test fun failedOrCancelledWriteDoesNotExposePartialFile() {
        val folder = temp.newFolder("updates")
        val previous = File(folder, "previous.apk").apply { writeText("still needed") }
        for (failure in listOf(IOException("short"), InterruptedException("cancelled"))) {
            val target = File(folder, "new.apk")
            val result = runCatching {
                UpdateApkPolicy.stage(target) {
                    it.writeText("unfinished")
                    assertFalse(target.exists())
                    throw failure
                }
            }
            assertEquals(failure, result.exceptionOrNull())
            assertEquals(listOf(previous), folder.listFiles()!!.toList())
        }
        val target = File(folder, "new.apk")
        UpdateApkPolicy.stage(target) {
            it.writeText("verified")
            assertFalse(target.exists())
        }
        assertEquals("verified", target.readText())
        assertEquals("still needed", previous.readText())
    }

    @Test fun cleanupRespectsProtectedPackagesInBothLocations() {
        val dir = temp.newFolder("updates")
        val keep = File(dir, "update-later.apk").apply { writeText("pending") }
        File(dir, "old.part").writeText("temporary")
        val other = File(dir, "other.txt").apply { writeText("other") }
        assertEquals(1, UpdateApkInstaller.clearUpdatesDirectory(dir) { it != keep })
        File(dir, "hongguo-old.apk").writeText("obsolete")
        File(dir, "unrelated.apk").writeText("other app")
        assertEquals(1, UpdateApkInstaller.clearOrphanUpdateFiles(dir) { it != keep })
        assertTrue(keep.exists())
        assertTrue(other.exists())
        assertTrue(File(dir, "unrelated.apk").exists())
    }
}
