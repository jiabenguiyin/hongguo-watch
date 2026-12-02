// SPDX-License-Identifier: GPL-3.0-only
package ms.bd.c;

/**
 * Minimal MetaSec JNI entry (official SDK surface for libmetasec_ml.so).
 * Native method is registered by {@code JNI_OnLoad}; {@link #b} is called back from native.
 *
 * <p>Experimental only — proprietary {@code .so}, not for formal release distribution.
 */
public abstract class k3 {
    public static native Object a(int cmd, int a1, long handle, String str, Object obj);

    /** Native → Java environment / prefs / package callbacks. */
    public static Object b(int cmd, int a1, long handle, String str, Object obj) {
        return com.hongguo.watch.upstream.metasec.MetaSecCallbacks.handle(cmd, a1, handle, str, obj);
    }
}
