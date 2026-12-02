// SPDX-License-Identifier: GPL-3.0-only
package com.bytedance.mobsec.metasec.ml;

import ms.bd.c.q2;

/**
 * Thin MetaSec facade class expected by {@code libmetasec_ml.so} callbacks.
 * Experimental packaging only.
 */
public final class MS extends q2 {
    /** Some MSSDK builds resolve callbacks on {@code MS.b} rather than {@code k3.b}. */
    public static Object b(int cmd, int a1, long handle, String str, Object obj) {
        return ms.bd.c.k3.b(cmd, a1, handle, str, obj);
    }
}
