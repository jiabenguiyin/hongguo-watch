// SPDX-License-Identifier: GPL-3.0-only
package com.bytedance.mobsec.metasec.ml;

/**
 * Official SDK sets library name here; we load {@code metasec_ml} explicitly in
 * {@link com.hongguo.watch.upstream.metasec.MetaSecNativeEngine}.
 */
public final class MSB {
    public static final String LIBNAME = "metasec_ml";

    private MSB() {
    }
}
