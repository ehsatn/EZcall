plugins {
    id("com.android.application")
}

android {
    namespace = "app.ezcall.receiver"
    compileSdk = 36
    sourceSets["main"].kotlin.srcDir("../shared/src/main/java")
    sourceSets["main"].res.srcDir("../shared/src/main/res")
    sourceSets["main"].assets.directories.add("../shared/src/main/assets")
    sourceSets["main"].jniLibs.directories.add("../shared/src/main/jniLibs")
    sourceSets["test"].resources.directories.add("../../tests")
    sourceSets["androidTest"].kotlin.directories.add("../shared/src/androidTest/java")

    bundle {
        language { enableSplit = false }
    }

    androidResources {
        localeFilters += listOf("en", "fa")
    }

    defaultConfig {
        applicationId = "app.ezcall.receiver"
        minSdk = 29
        targetSdk = 36
        versionCode = 67
        versionName = "0.1.66"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("boolean", "PLAY_DISTRIBUTION", "false")
        buildConfigField("boolean", "HANOFER_TEST", (providers.gradleProperty("hanoferTest").orNull == "true").toString())
    }

    buildFeatures { buildConfig = true }
    buildTypes {
        create("playRelease") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            buildConfigField("boolean", "PLAY_DISTRIBUTION", "true")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        // Apply standalone APK filters after playRelease has copied the unrestricted defaults.
        release {
            when (providers.gradleProperty("receiverAbi").getOrElse("arm")) {
                "arm" -> ndk.abiFilters.addAll(listOf("armeabi-v7a", "arm64-v8a"))
                "arm64" -> ndk.abiFilters.add("arm64-v8a")
                "universal" -> Unit
                else -> error("receiverAbi must be arm, arm64 or universal")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okio:okio-jvm:3.15.0")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    implementation("com.google.android.play:integrity:1.6.0")
    implementation("androidx.autofill:autofill:1.3.0")
    implementation("androidx.camera:camera-camera2:1.5.3")
    implementation("androidx.camera:camera-lifecycle:1.5.3")
    implementation("androidx.camera:camera-view:1.5.3")
    implementation("com.google.android.material:material:1.13.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    androidTestImplementation("junit:junit:4.13.2")
}
