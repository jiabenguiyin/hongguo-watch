package com.hongguo.watch.player;

import android.os.Build;
import android.os.Process;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * Thin JNI binding for the optional arm64 ByteVC2 software decoder.
 *
 * Compressed packets and output frames stay in direct buffers. Other codecs
 * continue through the normal Media3/IJK paths.
 */
public final class ByteVc2Native {
    public static final int TRY_AGAIN = 1;
    public static final int END_OF_STREAM = 2;

    private ByteVc2Native() {}

    private static final class Capability {
        static final boolean AVAILABLE = tryLoad(
                Build.SUPPORTED_ABIS, Process.is64Bit(), () -> System.loadLibrary("hg_bvc2"));
    }

    // A translated ARM64 package can run on a system listing x86_64 first.
    // The process must be 64-bit and the platform loader must accept the packaged library.
    static boolean tryLoad(String[] abis, boolean process64Bit, Runnable load) {
        if (!process64Bit || abis == null) return false;
        for (String abi : abis) {
            if (!"arm64-v8a".equals(abi)) continue;
            try {
                load.run();
                return true;
            } catch (LinkageError | SecurityException ignored) {
                return false;
            }
        }
        return false;
    }

    public static boolean isSupported() {
        return Capability.AVAILABLE;
    }

    /** A translated software decoder is a last resort on non-ARM hosts. */
    public static boolean isTranslated() {
        return isSupported() && !"arm64-v8a".equals(Build.SUPPORTED_ABIS[0]);
    }

    /** Opens a BVC2 decoder; returns 0 when the codec or configuration is unsupported. */
    public static native long create(byte[] extraData, int threads);

    /** Sends one complete compressed sample from a direct buffer. */
    public static native int decode(
            long handle,
            ByteBuffer packet,
            int offset,
            int size,
            long presentationTimeUs);

    /** Signals decoder input completion. */
    public static native int signalEos(long handle);

    /** Receives one frame, leaving it available until copyYuv or the next receive call. */
    public static native int receive(long handle);

    public static native int frameWidth(long handle);

    public static native int frameHeight(long handle);

    public static native long frameTimeUs(long handle);

    /** Copies the pending frame into caller-owned, direct, planar YUV420 buffers. */
    public static native boolean copyYuv(
            long handle,
            ByteBuffer y,
            ByteBuffer u,
            ByteBuffer v,
            int yStride,
            int uvStride);

    /** Drops a decoded frame that is outside the active playback window. */
    public static native boolean discardFrame(long handle);

    /** Draws a planar YUV420 frame onto the playback Surface. */
    public static native boolean renderYuvToSurface(
            Surface surface,
            ByteBuffer y,
            ByteBuffer u,
            ByteBuffer v,
            int yStride,
            int uvStride,
            int width,
            int height,
            int colorSpace);

    public static native void flush(long handle);

    public static native void release(long handle);
}
