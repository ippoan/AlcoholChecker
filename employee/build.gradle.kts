plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI だけが置く。無いとき (手元、AlcoholChecker の release.yml が全モジュールを組むとき) は署名せずに組む
val releaseKeystore = file("release.keystore")

android {
    namespace = "org.ippoan.employee"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.ippoan.employee" // 配った後は変えられない
        minSdk = 28
        targetSdk = 34
        versionCode = System.getenv("EMPLOYEE_VERSION_CODE")?.toInt() ?: 1
        versionName = "0.1.0"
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
    implementation(project(":phonetenko"))
    // カメラの許可なしで QR を読む (読み取りの画面は Play 開発者サービスが出す)
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
