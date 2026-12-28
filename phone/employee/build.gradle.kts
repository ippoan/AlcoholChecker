plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI だけが置く。無いとき (手元、AlcoholChecker の release.yml が全モジュールを組むとき) は署名せずに組む
// 公開用の AAB だけは、Play に上げるときの鍵 (upload.keystore) で署名する。配る版の署名は Google が付け直す
val releaseKeystore = file(System.getenv("EMPLOYEE_KEYSTORE") ?: "release.keystore")

android {
    namespace = "org.ippoan.employee"
    compileSdk = 36

    defaultConfig {
        // 配った後は変えられない。この ID は公開用に取っておき、会社用 (Play の限定公開。後から一般公開にできず、消しても ID は
        // 使い回せない) は CI が別の ID を渡して組む
        val publicId = "org.ippoan.employee"
        val id = System.getenv("EMPLOYEE_APPLICATION_ID") ?: publicId
        applicationId = id
        // アプリの名前。一般の Play ストアに出す物だけ「一歩庵」を付ける (ユーザーの決定 2026-12-24)
        resValue("string", "app_name", if (id == publicId) "一歩庵社員アプリ" else "社員アプリ")
        minSdk = 28
        // 携帯はどれも ARM。画面の共有の部品 (WebRTC) が大きいので、x86 の分を入れない
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        targetSdk = 36
        // CI の run_number。組むたびに 1 つ上がり、版の名前も 0.0.1 ずつ上がる (4 回目 = 0.1.1。3 回目までは手で付けていた)
        val build = System.getenv("EMPLOYEE_VERSION_CODE")?.toInt() ?: 1
        versionCode = build
        versionName = "0.1.${(build - 3).coerceAtLeast(0)}"
    }

    signingConfigs {
        if (releaseKeystore.exists()) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = System.getenv("RELEASE_STORE_PASSWORD")
                keyAlias = System.getenv("EMPLOYEE_KEY_ALIAS") ?: "alcoholchecker"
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
        resValues = true
    }
}

dependencies {
    implementation(project(":phonetenko"))
    implementation(project(":support"))
    // カメラの許可なしで QR を読む (読み取りの画面は Google Play 開発者サービスが出す)
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // Chrome からの登録の申し出を受ける (Digital Credentials の保存先になる)
    implementation("androidx.credentials:credentials:1.7.0-alpha03")
    implementation("androidx.credentials.registry:registry-provider:1.0.0-alpha05")
    implementation("androidx.credentials.registry:registry-provider-play-services:1.0.0-alpha05")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
