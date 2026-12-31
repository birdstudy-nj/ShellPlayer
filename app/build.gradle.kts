plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ===== 统一版本号：发新版只需改这一行 =====
val appVersionName = "1.0.7"

// 内部 versionCode 由云端编译次数自动递增，保证每次都能直接覆盖安装
val buildNum = (project.findProperty("buildVersionCode") as? String)?.toIntOrNull() ?: 1
val fixedKeystore = rootProject.file("fixed-debug.keystore")
val defaultTmdbKey = (System.getenv("DEFAULT_TMDB_API_KEY") ?: "")
    .trim()
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")
val statsEndpoint = (System.getenv("STATS_ENDPOINT") ?: "")
    .trim()
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")
val statsAppKey = (System.getenv("STATS_APP_KEY") ?: "")
    .trim()
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")

android {
    namespace = "com.mytv.player"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shellplayer.tv"
        minSdk = 19
        targetSdk = 34
        versionCode = buildNum
        versionName = appVersionName
        multiDexEnabled = true

        buildConfigField("String", "DEFAULT_TMDB_API_KEY", "\"$defaultTmdbKey\"")
        buildConfigField("String", "STATS_ENDPOINT", "\"$statsEndpoint\"")
        buildConfigField("String", "STATS_APP_KEY", "\"$statsAppKey\"")
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        getByName("debug") {
            if (fixedKeystore.exists()) {
                storeFile = fixedKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    applicationVariants.all {
        outputs.all {
            val output = this as? com.android.build.gradle.internal.api.BaseVariantOutputImpl
            output?.outputFileName = "ShellPlayer-v$appVersionName.apk"
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/*.SF",
                "META-INF/*.DSA",
                "META-INF/*.RSA",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation("androidx.multidex:multidex:2.0.1")
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.10")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.squareup.okhttp3:okhttp:3.12.13")
    implementation("commons-net:commons-net:3.11.1")
}
