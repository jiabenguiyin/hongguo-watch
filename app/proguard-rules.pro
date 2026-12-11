-keepclassmembers class * {
    @androidx.annotation.Keep *;
}
-keepclassmembers class com.hongguo.watch.ui.PlayerActivity {
    public void onEncoderChage(int,int);
}
-dontwarn okhttp3.**
-dontwarn okio.**
-keep class com.hongguo.watch.data.model.** { *; }
-keep class com.hongguo.watch.upstream.** { *; }

# MetaSec experimental JNI surface (libmetasec_ml.so RegisterNatives / callbacks)
-keep class ms.bd.c.** { *; }
-keep class com.bytedance.mobsec.metasec.ml.** { *; }
-keep class com.hongguo.watch.upstream.metasec.MetaSecCallbacks { *; }
-keepclassmembers class ms.bd.c.k3 {
    public static java.lang.Object a(int, int, long, java.lang.String, java.lang.Object);
    public static java.lang.Object b(int, int, long, java.lang.String, java.lang.Object);
}
-keepclassmembers class com.bytedance.mobsec.metasec.ml.MS {
    public static java.lang.Object b(int, int, long, java.lang.String, java.lang.Object);
}

# IJK JNI / reflection entry points (consumer-rules also apply)
-keep class tv.danmaku.ijk.media.player.** { *; }
-keep class tv.danmaku.ijk.media.player.misc.** { *; }
-dontwarn tv.danmaku.ijk.media.player.**

# Media3 / Coil reflection-safe keep for player UI
-dontwarn androidx.media3.**
-keepclassmembers class * implements androidx.media3.common.Player$Listener { *; }
# JNI methods are resolved by the native BVC2 bridge by their class and method names.
-keep class com.hongguo.watch.player.ByteVc2Native { *; }
