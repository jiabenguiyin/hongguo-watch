import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

// Opt-in isolated compatibility build. It cannot overwrite an installed public APK.
val isolated75132 = providers.gradleProperty("isolated75132").orNull == "true"

android {
    namespace = "com.hongguo.watch"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.hongguo.watch"
        buildConfigField("boolean", "ISOLATED_75132", "false")
        minSdk = 24
        targetSdk = 34
        // Keep the public build above all 0.8.4 previews (92) for in-place upgrades.
        versionCode = 93
        versionName = "0.8.4"
        resourceConfigurations += listOf("zh", "en")
        // 两个赞赏渠道只在「关于」主动打开。保留原先渠道构建的关闭选项。
        val showSupport = providers.gradleProperty("hongguoAfdianEnabled").orElse("true").get().toBooleanStrict()
        buildConfigField("boolean", "SUPPORT_ENABLED", showSupport.toString())
        // 仅显式空字符串选择公开粘贴。错误配置必须在构建时失败。
        val diagConfig = System.getenv("HG_DIAG_UPLOAD_URL") ?: "https://121.4.26.60:18768"
        val diagUrl = diagConfig.trim()
        require(diagConfig.isEmpty() || runCatching {
            val uri = URI(diagUrl)
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty() &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                (uri.port == -1 || uri.port in 1..65535)
        }.getOrDefault(false)) {
            "HG_DIAG_UPLOAD_URL must be an HTTPS URL without credentials, query or fragment, or empty"
        }
        buildConfigField("String", "DIAG_UPLOAD_URL", "\"$diagUrl\"")
        // 匿名活跃心跳与硬件适配统计，不含账号与观影记录，空字符串可关闭。
        val analyticsUrl = (System.getenv("HG_ANALYTICS_URL") ?: "https://121.4.26.60:18768")
            .trim()
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        require(analyticsUrl.isEmpty() || analyticsUrl.startsWith("https://", ignoreCase = true)) {
            "HG_ANALYTICS_URL must be HTTPS or empty"
        }
        buildConfigField("String", "ANALYTICS_URL", "\"$analyticsUrl\"")
        // 只读启动公告与心跳独立。空串关闭，测试可指向本地 HTTPS 环境。
        val noticeOrigin = (System.getenv("HG_NOTICE_URL") ?: "https://121.4.26.60:18768").trim()
        require(noticeOrigin.isEmpty() || Regex("https://[a-zA-Z0-9.-]+(?::[0-9]+)?/?").matches(noticeOrigin)) {
            "HG_NOTICE_URL must be an HTTPS origin or empty"
        }
        buildConfigField("String", "NOTICE_ORIGIN", "\"$noticeOrigin\"")
        // 自建服务器下发的已签名接口清单；空字符串关闭热更新，只使用内置基线。
        val upstreamConfigUrl = (
            System.getenv("HG_UPSTREAM_CONFIG_URL")
                ?: "https://121.4.26.60:18768/terminal/upstream-config"
            ).trim()
        require(upstreamConfigUrl.isEmpty() || runCatching {
            val uri = URI(upstreamConfigUrl)
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty() &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                (uri.port == -1 || uri.port in 1..65535)
        }.getOrDefault(false)) {
            "HG_UPSTREAM_CONFIG_URL must be an HTTPS URL without credentials, query or fragment, or empty"
        }
        buildConfigField(
            "String",
            "UPSTREAM_CONFIG_URL",
            "\"${upstreamConfigUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"",
        )
        // 接口健康事件上报；空字符串关闭遥测（仍会使用远程接口清单）。
        val upstreamEventsUrl = (
            System.getenv("HG_UPSTREAM_EVENTS_URL")
                ?: "https://121.4.26.60:18768/terminal/upstream-events"
            ).trim()
        require(upstreamEventsUrl.isEmpty() || runCatching {
            val uri = URI(upstreamEventsUrl)
            uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrEmpty() &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                (uri.port == -1 || uri.port in 1..65535)
        }.getOrDefault(false)) {
            "HG_UPSTREAM_EVENTS_URL must be an HTTPS URL without credentials, query or fragment, or empty"
        }
        buildConfigField(
            "String",
            "UPSTREAM_EVENTS_URL",
            "\"${upstreamEventsUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"",
        )
        // 清单验签公钥：公开信息，可随构建注入；私钥只保存在服务器。
        val upstreamSigningKeyId = (System.getenv("HG_UPSTREAM_SIGNING_KEY_ID") ?: "hg-upstream-2026-12").trim()
        val upstreamSigningPublicKey = (
            System.getenv("HG_UPSTREAM_SIGNING_PUBLIC_KEY_B64")
                ?: "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEsfOnZbX/CZ6mgl59Pcp1SFyXNalX4cfoKg9K5ZzxIBI5uMnIHbJk1fY/iMnJmtL/72oSwL2yYNftGariYMAwJw=="
            ).trim()
        require(upstreamSigningKeyId.isEmpty() || Regex("[A-Za-z0-9._-]{1,64}").matches(upstreamSigningKeyId)) {
            "HG_UPSTREAM_SIGNING_KEY_ID must be 1-64 chars of [A-Za-z0-9._-]"
        }
        require(upstreamSigningPublicKey.isEmpty() || Regex("[A-Za-z0-9+/=]+").matches(upstreamSigningPublicKey)) {
            "HG_UPSTREAM_SIGNING_PUBLIC_KEY_B64 must be Base64 (SPKI public key) or empty"
        }
        buildConfigField("String", "UPSTREAM_SIGNING_KEY_ID", "\"$upstreamSigningKeyId\"")
        buildConfigField("String", "UPSTREAM_SIGNING_PUBLIC_KEY_B64", "\"$upstreamSigningPublicKey\"")
        val syncUrl = providers.gradleProperty("hongguoSyncUrl")
            .orElse(providers.environmentVariable("HG_SYNC_URL")).orElse("").get()
        require(syncUrl.isBlank() || Regex("https://[a-zA-Z0-9.-]+(?::[0-9]+)?/?").matches(syncUrl)) {
            "HG_SYNC_URL must be an HTTPS origin"
        }
        buildConfigField("String", "SYNC_URL", "\"$syncUrl\"")
        // 只出一包：universal 含 v7a+v8a；不再做 ABI split。
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    signingConfigs {
        // 统一侧载证书：仓库内 signing/debug.keystore（密码 android/android）。
        // GitHub Releases 的 assembleDebug、以及未配置正式密钥时的 assembleRelease
        // 都用同一把，避免安装包互相冲突。这不是 production keystore，勿伪造正式钥。
        getByName("debug") {
            val debugStore = rootProject.file("signing/debug.keystore")
            require(debugStore.isFile) {
                "Missing signing/debug.keystore — required for unified published APK signing"
            }
            storeFile = debugStore
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        // 正式签名（可选）：仅环境变量 / 本地 signing/keystore.properties。
        // 未配置时 release buildType 显式复用上方 debug 配置（同一证书），见 signing/README.md。
        create("release") {
            val propsFile = rootProject.file("signing/keystore.properties")
            val props = mutableMapOf<String, String>()
            if (propsFile.isFile) {
                propsFile.readLines()
                    .map { line -> line.trim() }
                    .filter { line -> line.isNotEmpty() && !line.startsWith("#") && line.contains("=") }
                    .forEach { line ->
                        val idx = line.indexOf('=')
                        val k = line.substring(0, idx).trim()
                        val v = line.substring(idx + 1).trim()
                        if (k.isNotEmpty()) props[k] = v
                    }
            }
            fun prop(env: String, key: String): String? {
                val fromEnv = System.getenv(env)
                if (!fromEnv.isNullOrBlank()) return fromEnv
                return props[key]?.takeIf { value -> value.isNotBlank() }
            }

            val storePath = prop("WATCH_RELEASE_STORE_FILE", "storeFile")
            val storePass = prop("WATCH_RELEASE_STORE_PASSWORD", "storePassword")
            val alias = prop("WATCH_RELEASE_KEY_ALIAS", "keyAlias")
            val keyPass = prop("WATCH_RELEASE_KEY_PASSWORD", "keyPassword")
            if (!storePath.isNullOrBlank() &&
                !storePass.isNullOrBlank() &&
                !alias.isNullOrBlank() &&
                !keyPass.isNullOrBlank()
            ) {
                storeFile = rootProject.file(storePath)
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val releaseSigning = signingConfigs.getByName("release")
            val sharedDebugSigning = signingConfigs.getByName("debug")
            if (releaseSigning.storeFile != null) {
                signingConfig = releaseSigning
            } else {
                // 无正式密钥时与 assembleDebug / GitHub Releases 共用同一证书，保证可覆盖升级。
                // 明确使用仓库 debug.keystore，不是另造的「假 production」钥。
                signingConfig = sharedDebugSigning
                logger.warn(
                    "hongguo-watch: no WATCH_RELEASE_* / signing/keystore.properties — " +
                        "assembleRelease signs with signing/debug.keystore " +
                        "(same cert as assembleDebug). See signing/README.md",
                )
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        debug {
            versionNameSuffix = if (defaultConfig.versionName?.endsWith("-dev") == true) "" else "-dev"
            if (isolated75132) {
                applicationIdSuffix = ".qa75132all"
                buildConfigField("boolean", "ISOLATED_75132", "true")
                // Never import g4 from production or attribute test traffic to real users.
                listOf("UPSTREAM_CONFIG_URL", "UPSTREAM_EVENTS_URL", "ANALYTICS_URL", "NOTICE_ORIGIN")
                    .forEach { buildConfigField("String", it, "\"\"") }
            }
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    if (isolated75132) {
        sourceSets.getByName("debug").res.srcDir("src/qa75132/res")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/*.kotlin_module",
                "/META-INF/*.version",
                "/META-INF/NOTICE*",
                "/META-INF/LICENSE*",
                "/META-INF/DEPENDENCIES",
                "kotlin/**",
                "DebugProbesKt.bin",
                "org/bouncycastle/**",
            )
        }
        // 压缩 APK 内 .so（含 IJK/FFmpeg），减小下载体积；安装时仍解压到 lib 目录。
        // 保留两种 ARM 架构的 IJK/FFmpeg 库，兼容 CD12 Max 软解路径。
        jniLibs {
            useLegacyPackaging = true
            // DataStore 自带 x86 库，IJK 只支持 ARM；通用包只声明完整支持的 ABI。
            excludes += setOf("/lib/x86/**", "/lib/x86_64/**")
        }
    }

    // 不再启用 ABI splits：只产出单一 APK（内含 armeabi-v7a + arm64-v8a）。
    // 发行命名见 scripts/package-named-apks.sh → hongguo-watch-<ver>-universal.apk
}

// Previews can replace the previous stable build; reserve the next code for the stable APK.
androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        val stableCode = checkNotNull(android.defaultConfig.versionCode)
        variant.outputs.forEach { it.versionCode.set(stableCode - 1) }
    }
}

dependencies {
    implementation("androidx.startup:startup-runtime:1.1.1")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("com.google.android.material:material:1.12.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.zxing:core:3.5.3")
    // SM3 已内置 Sm3.kt，不再依赖完整 bcprov（约 8MB jar）

    implementation("androidx.media3:media3-exoplayer:1.4.1")
    // 片源为渐进式 MP4（RemoteVideo），不打包 HLS 扩展
    implementation("androidx.media3:media3-ui:1.4.1")

    // IJK + FFmpeg soft decode（手表 / 低配 SoC 兼容路径；Media3 仍为可选内核）
    implementation(project(":ijkplayer-java"))

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("io.coil-kt:coil:2.6.0")

    implementation("androidx.datastore:datastore-preferences:1.1.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    // JVM unit tests need a real org.json (android.jar stubs throw).
    testImplementation("org.json:json:20240303")
}
