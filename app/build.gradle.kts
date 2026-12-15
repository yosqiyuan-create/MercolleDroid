plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// バージョンはここだけで管理する（versionCode は毎回 1 ずつ増やす）
val appVersionName = "1.2.10"
val appVersionCode = 29

android {
    namespace = "jp.urushihara.mercolledroid"
    compileSdk = 35

    defaultConfig {
        applicationId = "jp.urushihara.mercolledroid"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    // 署名：リポジトリに入れてある固定の簡易キー（Secrets 登録なしでビルドでき、毎回同じキーなので上書き更新できる）
    signingConfigs {
        create("fixed") {
            storeFile = rootProject.file("signing/mercolledroid.keystore")
            storePassword = "mercolledroid"
            keyAlias = "mercolledroid"
            keyPassword = "mercolledroid"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixed")
        }
        debug {
            signingConfig = signingConfigs.getByName("fixed")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

// 外部ライブラリは使わない
dependencies {
}
