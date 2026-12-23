plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI だけが置く。無いとき (手元、AlcoholChecker の release.yml が全モジュールを組むとき) は署名せずに組む
val releaseKeystore = file("release.keystore")

android {
    namespace = "org.ippoan.remotesupport"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.ippoan.remotesupport" // 配った後は変えられない
        minSdk = 28
        targetSdk = 34
        // CI の run_number。組むたびに 1 つ上がり、版の名前も 0.0.1 ずつ上がる (1 回目 = 0.1.0)
        val build = System.getenv("REMOTE_VERSION_CODE")?.toInt() ?: 1
        versionCode = build
        versionName = "0.1.${build - 1}"
        // 会社の携帯はどれも ARM。x86 の分だけ APK が大きくなるのを防ぐ
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        if (releaseKeystore.exists()) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = System.getenv("RELEASE_STORE_PASSWORD")
                keyAlias = "alcoholchecker"
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("io.github.webrtc-sdk:android:125.6422.07")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
