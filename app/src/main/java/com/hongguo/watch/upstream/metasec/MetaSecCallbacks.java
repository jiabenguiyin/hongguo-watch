// SPDX-License-Identifier: GPL-3.0-only
package com.hongguo.watch.upstream.metasec;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import java.io.File;
import java.io.InputStream;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Handles MetaSec native→Java {@code b(...)} callbacks used during init/sign.
 * Mirrors the subset the proxy unidbg engine implements for aid=8662 / 7.4.9.32.
 */
public final class MetaSecCallbacks {
    private static final String TAG = "MetaSecCallbacks";
    private static final ConcurrentHashMap<String, String> PREFS = new ConcurrentHashMap<>();
    private static volatile Context appContext;
    private static volatile byte[] packageCert;
    private static volatile String versionCode = "74932";
    private static volatile String versionName = "7.4.9.32";
    private static volatile String prefsSep = "\u0000";

    private MetaSecCallbacks() {
    }

    public static void bind(Context context, String code, String name) {
        appContext = context.getApplicationContext();
        if (code != null && !code.isEmpty()) versionCode = code;
        if (name != null && !name.isEmpty()) versionName = name;
        packageCert = loadOptionalCert(appContext);
    }

    public static Object handle(int cmd, int a1, long handle, String str, Object obj) {
        switch (cmd) {
            case 16777250: { // SharedPreferences read
                String key = str + prefsSep + String.valueOf(obj);
                String v = PREFS.get(key);
                if (v == null && appContext != null) {
                    SharedPreferences sp = appContext.getSharedPreferences("metasec_ml", Context.MODE_PRIVATE);
                    v = sp.getString(key, null);
                    if (v != null) PREFS.put(key, v);
                }
                return v;
            }
            case 16777251: { // SharedPreferences write
                String key = str == null ? String.valueOf(obj) : str;
                String value = String.valueOf(obj);
                PREFS.put(key, value);
                if (appContext != null) {
                    appContext.getSharedPreferences("metasec_ml", Context.MODE_PRIVATE)
                        .edit().putString(key, value).apply();
                }
                return null;
            }
            case 65539: {
                Context ctx = appContext;
                if (ctx == null) return "/data/user/0/com.hongguo.watch/files/.msdata";
                File dir = new File(ctx.getFilesDir(), ".msdata");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                return dir.getAbsolutePath();
            }
            case 33554433:
            case 33554434:
                return Boolean.TRUE;
            case 16777232:
                try {
                    return Integer.parseInt(versionCode);
                } catch (NumberFormatException e) {
                    return 74932;
                }
            case 16777233:
                return versionName;
            case 16777218:
                return packageCert;
            case 268435470:
                return System.currentTimeMillis();
            default:
                if (Log.isLoggable(TAG, Log.DEBUG)) {
                    Log.d(TAG, "unhandled cmd=" + cmd + " str=" + str);
                }
                return null;
        }
    }

    private static byte[] loadOptionalCert(Context context) {
        try (InputStream in = context.getAssets().open("metasec/ms_16777218.bin")) {
            byte[] buf = new byte[in.available()];
            int n = in.read(buf);
            if (n > 0) {
                if (n == buf.length) return buf;
                byte[] exact = new byte[n];
                System.arraycopy(buf, 0, exact, 0, n);
                return exact;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
