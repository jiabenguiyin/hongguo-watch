plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hongguo.watch.diag"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.hongguo.watch.diag"
        minSdk = 24
        targetSdk = 34
        versionCode = 2
        versionName = "0.1.1"
        resourceConfigurations += listOf("zh")
        val diagUrl = (System.getenv("HG_DIAG_UPLOAD_URL") ?: "http://121.4.26.60:18766")
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        buildConfigField("String", "DIAG_UPLOAD_URL", "\"$diagUrl\"")
        buildConfigField("String", "TARGET_APP_ID", "\"com.hongguo.watch\"")
    }

    signingConfigs {
        getByName("debug") {
            val debugStore = rootProject.file("signing/debug.keystore")
            require(debugStore.isFile) {
                "Missing signing/debug.keystore"
            }
            storeFile = debugStore
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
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
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
}
