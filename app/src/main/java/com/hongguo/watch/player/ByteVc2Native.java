package com.hongguo.watch.player;

import android.os.Build;
import android.os.Process;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * Thin JNI binding for the optional ARM ByteVC2 software decoder.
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

    // A multi-ABI device may run a 32-bit app. Match this process, then ask
    // the platform loader (including any installed translation bridge).
    static boolean tryLoad(String[] abis, boolean process64Bit, Runnable load) {
        if (abis == null) return false;
        String required = process64Bit ? "arm64-v8a" : "armeabi-v7a";
        for (String abi : abis) {
            if (!required.equals(abi)) continue;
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
        if (!isSupported()) return false;
        String first = Build.SUPPORTED_ABIS[0];
        return !"arm64-v8a".equals(first) && !"armeabi-v7a".equals(first);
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

    /** Converter belongs to the renderer, independent of decoder flush/release on the worker. */
    static native long createSurfaceConverter();

    static native void releaseSurfaceConverter(long handle);

    /** Draws a planar YUV420 frame onto the playback Surface. */
    static native boolean renderYuvToSurface(
            long converter,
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
