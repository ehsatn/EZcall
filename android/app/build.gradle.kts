plugins {
    id("com.android.application")
}
android {
    namespace = "app.ezcall.android"
    compileSdk = 36
    sourceSets["main"].kotlin.srcDir("../shared/src/main/java")
    sourceSets["main"].res.srcDir("../shared/src/main/res")
    sourceSets["main"].assets.directories.add("../shared/src/main/assets")
    sourceSets["main"].jniLibs.directories.add("../shared/src/main/jniLibs")
    sourceSets["androidTest"].kotlin.directories.add("../shared/src/androidTest/java")

    buildFeatures { aidl = true }

    // Compress native libraries in standalone APKs. Keep emulator support in debug builds.
    packaging.jniLibs.useLegacyPackaging = true
    buildTypes {
        release {
            when (providers.gradleProperty("senderAbi").getOrElse("arm")) {
                "arm" -> ndk.abiFilters.addAll(listOf("armeabi-v7a", "arm64-v8a"))
                "arm64" -> ndk.abiFilters.add("arm64-v8a")
                "universal" -> Unit
                else -> error("senderAbi must be arm, arm64 or universal")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    bundle {
        language { enableSplit = false }
    }
    androidResources {
        localeFilters += listOf("en", "fa")
    }

    defaultConfig {
        applicationId = "app.ezcall.android"
        minSdk = 26
        targetSdk = 36
        versionCode = 84
        versionName = "0.1.81"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okio:okio-jvm:3.15.0")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    implementation("com.google.android.play:integrity:1.6.0")
    implementation("com.google.android.material:material:1.13.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("androidx.camera:camera-camera2:1.5.3")
    implementation("androidx.camera:camera-lifecycle:1.5.3")
    implementation("androidx.camera:camera-view:1.5.3")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.10.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    androidTestImplementation("junit:junit:4.13.2")
    constraints {
        implementation("org.bouncycastle:bcprov-jdk15to18:1.87") {
            because("libadb-android pulls 1.81, which has published advisories")
        }
    }
}
