plugins {
    id("com.android.application")
}

// Only Sender needs the userspace IP stack. Receiver uses Android's VpnService.
val gatewayDir = layout.buildDirectory.dir("generated/gatewayJni")
val ndkHost = when {
    System.getProperty("os.name").startsWith("Windows") -> "windows-x86_64"
    System.getProperty("os.name").startsWith("Mac") -> "darwin-x86_64"
    else -> "linux-x86_64"
}
val ndkClang = androidComponents.sdkComponents.sdkDirectory.get().asFile.resolve(
    "ndk/28.2.13676358/toolchains/llvm/prebuilt/$ndkHost/bin/" +
        if (ndkHost.startsWith("windows")) "clang.exe" else "clang")
val gatewayTargets = mapOf(
    "armeabi-v7a" to ("arm" to "armv7a-linux-androideabi"),
    "arm64-v8a" to ("arm64" to "aarch64-linux-android"),
    "x86" to ("386" to "i686-linux-android"),
    "x86_64" to ("amd64" to "x86_64-linux-android")
)
val gatewayTasks = gatewayTargets.mapValues { (abi, target) ->
    val binary = gatewayDir.get().file("$abi/libezvpn.so").asFile
    tasks.register<Exec>("buildVpnGateway${target.first}") {
        workingDir("../vpngateway")
        inputs.files(fileTree("../vpngateway") { exclude("*_test.go") }, ndkClang)
        outputs.file(binary)
        environment("CC", "\"${ndkClang.absolutePath}\" --target=${target.second}26")
        environment("GOOS", "android")
        environment("GOARCH", target.first)
        environment("CGO_ENABLED", "1")
        commandLine("go", "build", "-mod=readonly", "-buildmode=c-shared", "-trimpath",
            "-ldflags=-s -w -extldflags=-Wl,-z,max-page-size=16384", "-o", binary, ".")
    }
}
android.sourceSets["main"].jniLibs.directories.add(gatewayDir.get().asFile.absolutePath)
tasks.configureEach {
    if (name == "mergeDebugJniLibFolders" || name == "mergeReleaseJniLibFolders") {
        val abis = if (name == "mergeDebugJniLibFolders") "universal" else providers.gradleProperty("senderAbi").getOrElse("arm")
        dependsOn(gatewayTasks.filterKeys { abis == "universal" || it == "arm64-v8a" ||
            (abis == "arm" && it == "armeabi-v7a") }.values)
    }
}

// A separate read-only process keeps optional diagnostic ioctls off the call audio thread.
run {
    val nativeDir = layout.buildDirectory.dir("generated/outputSurveyJni")
    val source = file("src/main/cpp/output_survey.c")
    val probes = gatewayTargets.map { (abi, target) ->
        val binary = nativeDir.get().file("$abi/libezcall_survey.so").asFile
        tasks.register<Exec>("buildOutputSurvey${target.first}") {
            inputs.files(source, ndkClang)
            outputs.file(binary)
            doFirst { binary.parentFile.mkdirs() }
            commandLine(ndkClang, "--target=${target.second}26", "-Os", "-Wall", "-Werror",
                "-fPIE", "-pie", "-Wl,-z,max-page-size=16384", source, "-o", binary)
        }
    }
    android.sourceSets["main"].jniLibs.directories.add(nativeDir.get().asFile.absolutePath)
    tasks.named("preBuild").configure { dependsOn(probes) }
}

// Only the tested 64-bit Hanofer ROM uses this root-side mixer helper.
run {
    val nativeDir = layout.buildDirectory.dir("generated/hanoferJni")
    val binary = nativeDir.get().file("arm64-v8a/libezcall_gain.so").asFile
    val source = file("src/main/cpp/hanofer_gain.c")
    val buildGain = tasks.register<Exec>("buildHanoferGain") {
        inputs.files(source, ndkClang)
        outputs.file(binary)
        doFirst { binary.parentFile.mkdirs() }
        commandLine(ndkClang, "--target=aarch64-linux-android27", "-Os", "-Wall", "-Werror",
            "-fPIE", "-pie", "-Wl,-z,max-page-size=16384", source, "-llog", "-o", binary)
    }
    android.sourceSets["main"].jniLibs.directories.add(nativeDir.get().asFile.absolutePath)
    tasks.named("preBuild").configure { dependsOn(buildGain) }
}
android {
    namespace = "app.ezcall.android"
    compileSdk = 36
    sourceSets["main"].kotlin.srcDir("../shared/src/main/java")
    sourceSets["main"].res.srcDir("../shared/src/main/res")
    sourceSets["main"].assets.directories.add("../shared/src/main/assets")
    sourceSets["main"].jniLibs.directories.add("../shared/src/main/jniLibs")
    sourceSets["androidTest"].kotlin.directories.add("../shared/src/androidTest/java")

    buildFeatures { aidl = true; buildConfig = true }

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
        versionCode = 128
        versionName = "0.1.125"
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
