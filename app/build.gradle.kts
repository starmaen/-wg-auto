plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.star.wgauto"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.star.wgauto"
        minSdk = 26
        targetSdk = 34
        versionCode = 63
        versionName = "1.62"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        create("stable") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "wgauto"
            keyPassword = "android"
        }
    }
    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("stable")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("stable")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        jniLibs {
            useLegacyPackaging = false
            // vpnLib تحمل libgojni.so لمعماريتَي x86 فقط، وlibv2ray تحمل نسختها؛
            // التطبيق يدعم ARM فقط، فاستبعاد x86 يمنع التعارض ويصغّر الحزمة.
            excludes += setOf("lib/x86/**", "lib/x86_64/**")
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    // أحدث إصدار مؤكَّد على Maven Central (تحقّق منه المستخدم مباشرة، تاريخ النشر 2026-01-02):
    // https://central.sonatype.com/artifact/com.wireguard.android/tunnel/versions
    implementation("com.wireguard.android:tunnel:1.0.20260102")
    // OpenVPN مدمج داخل التطبيق (نواة ics-openvpn المفتوحة GPLv2 — بلا تطبيق خارجي وبلا NDK)
    implementation(project(":vpnLib"))
    // نواة Xray لجوال (GPLv3): تُنزَّل في CI إلى app/libs قبل البناء
    implementation(files("libs/libv2ray.aar"))
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

    implementation("androidx.core:core-ktx:1.13.1")
    // نسخة متوافقة مع صفحات 16KB (الأقدم تظهر تحذير توافق وتسقط على أجهزة 16K)
    implementation("androidx.graphics:graphics-path:1.1.0")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation(platform("androidx.compose:compose-bom:2024.09.03"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation-core")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // عميل WebSocket لقنوات الدمج المُشفَّرة عبر مُرحّل كلود فلاير (SmartBond Relay)
    // قناة التوصيل (CfRelay): okhttp مضمّن داخل app/libs بدل Maven Central —
    // تجنّباً لخطأ 429 Too Many Requests الذي أفشل بناء CI (المكتبة + okio مطابقتان لإصدار 4.12.0/3.6.0)
    implementation(files("libs/okhttp-4.12.0.jar"))
    implementation(files("libs/okio-jvm-3.6.0.jar"))
}
