package com.hongguo.watch.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ByteVc2NativeTest {
    @Test
    fun aTranslatedArm64InstallCanLoadThePackagedDecoder() {
        val emulated = arrayOf("x86_64", "arm64-v8a", "x86", "armeabi-v7a", "armeabi")
        var attempts = 0
        assertTrue(ByteVc2Native.tryLoad(emulated, true) { attempts++ })
        assertTrue(ByteVc2Native.tryLoad(arrayOf("arm64-v8a", "armeabi-v7a"), true) { attempts++ })
        assertEquals(2, attempts)
    }

    @Test
    fun anAdvertisedAbiIsNotEnoughWhenTheLoaderRejectsTheLibrary() {
        val abis = arrayOf("x86_64", "arm64-v8a")
        assertFalse(ByteVc2Native.tryLoad(abis, true) { throw UnsatisfiedLinkError() })
        assertFalse(ByteVc2Native.tryLoad(abis, true) { throw SecurityException() })
    }

    @Test
    fun neverAttemptsA64BitLibraryIn32BitProcessesOrWithoutAnArm64Abi() {
        val unexpected = Runnable { throw AssertionError("not eligible to load") }
        assertFalse(ByteVc2Native.tryLoad(arrayOf("arm64-v8a", "armeabi-v7a"), false, unexpected))
        assertFalse(ByteVc2Native.tryLoad(arrayOf("armeabi-v7a"), false, unexpected))
        assertFalse(ByteVc2Native.tryLoad(arrayOf("x86_64", "x86"), true, unexpected))
        assertFalse(ByteVc2Native.tryLoad(emptyArray(), true, unexpected))
        assertFalse(ByteVc2Native.tryLoad(null, true, unexpected))
    }
}
