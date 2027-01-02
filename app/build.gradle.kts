plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "cc.fornow.music"
    compileSdk = 34

    defaultConfig {
        applicationId = "cc.fornow.music"
        minSdk = 24
        targetSdk = 34
        versionCode = 191
        versionName = "0.5.158"
        vectorDrawables.useSupportLibrary = true
        // App 自身文案全中文，库自带的几十种语言 strings 只会把 resources.arsc 撑大
        resourceConfigurations += listOf("zh")
    }

    signingConfigs {
        create("release") {
            storeFile = file("../keystore/music.jks")
            storePassword = "fornow330"
            keyAlias = "music"
            keyPassword = "fornow330"
        }
    }

    buildTypes {
        release {
            // R8 代码压缩 + 资源压缩：媒体库依赖体积很大，不压缩会有 16MB dex
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "META-INF/AL2.0", "META-INF/LGPL2.1")
    }

    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // 显式锁版本：material 传递依赖 2.0.1，本地缓存没有该版本且 Maven SSL 不通
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.fragment:fragment-ktx:1.7.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")

    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")
    implementation("androidx.media3:media3-common:1.4.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("io.coil-kt:coil:2.6.0")

    // 纯 Java 的 Monkey's Audio（.ape）解码器：194KB，不含 native 库。
    // 只用它的 decoder 包，player/JavaSound 那部分在 Android 上不会被加载。
    // 走本地 jar 而不是依赖仓库：JitPack 上这份的 POM 解析不过
    implementation(files("libs/jmac.jar"))
}
