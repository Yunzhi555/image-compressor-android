import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lsddh.imagecompressor"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.lsddh.imagecompressor"
        minSdk = 24
        // 故意锁定 targetSdk 28：Android 10+ 按 targetSdk 选择 SELinux 域，targetSdk >= 29 的应用
        // 被禁止执行私有目录中的可执行文件（W^X），「仅更新 FFmpeg 组件」就退化成只能保存不能启用。
        // 本应用为侧载工具（不上架应用商店），因此保留 28 以支持运行时替换组件。
        targetSdk = 28
        versionCode = 3
        versionName = "1.2"

        // 内置 FFmpeg 组件仅提供 arm64-v8a（Android 手机主流 64 位架构）
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    packaging {
        // 关键：让 libffmpeg.so 在安装时解压到 nativeLibraryDir，才具备可执行权限（Android W^X 要求）
        jniLibs {
            useLegacyPackaging = true
        }
    }

    signingConfigs {
        create("release") {
            // 签名口令不入库：从本地 keystore.properties 或环境变量读取（见 README 第 5 节）
            val props = Properties()
            val propsFile = rootProject.file("keystore.properties")
            if (propsFile.exists()) propsFile.inputStream().use { props.load(it) }
            storeFile = file("../keystore/lsddh-release.jks")
            storePassword = props.getProperty("storePassword")
                ?: System.getenv("LSDDH_STORE_PASSWORD") ?: ""
            keyAlias = props.getProperty("keyAlias") ?: "lsddh"
            keyPassword = props.getProperty("keyPassword")
                ?: System.getenv("LSDDH_KEY_PASSWORD") ?: ""
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }

    lint {
        // targetSdk 28 是刻意选择（为了运行时替换 FFmpeg 组件），本应用侧载分发，不上架 Play 商店
        disable += "ExpiredTargetSdkVersion"
        checkReleaseBuilds = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
