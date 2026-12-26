plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gao.fcmfreeze"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.gao.fcmfreeze"
        minSdk = 29
        targetSdk = 34
        versionCode = 15
        versionName = "0.6.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // 刻意保持零第三方依赖：所有 UI 用原生 View，监控走 root shell。
}
