import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing details, kept out of git. Without the file the release APK is left unsigned.
val keystoreFile = rootProject.file("keystore.properties")
val keystore = Properties().apply {
    if (keystoreFile.exists()) keystoreFile.inputStream().use { load(it) }
}

android {
    namespace = "uk.co.findit.satnav"
    compileSdk = 36

    defaultConfig {
        applicationId = "uk.co.findit.satnav"
        minSdk = 26
        targetSdk = 35
        versionCode = 74
        versionName = "0.27.11"
        // Whether FindIt looks for new map data by itself: off until something is published there and the owner has agreed to it.
        // With it off, it asks that address only when the user presses "Download maps". -PdataUpdates switches it on for a test.
        buildConfigField("boolean", "DATA_UPDATES", project.hasProperty("dataUpdates").toString())
        // Phones and head units: 64- and 32-bit ARM. -Pemulator builds the PC emulator's instead.
        ndk { abiFilters += if (project.hasProperty("emulator")) listOf("x86_64") else listOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        if (keystoreFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystore.getProperty("storeFile"))
                storePassword = keystore.getProperty("storePassword")
                keyAlias = keystore.getProperty("keyAlias")
                keyPassword = keystore.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // Left off: R8 could break the bundled SQLite or the opening-hours parser.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    // The emulator's build can be given made-up positions and closures; the one for real devices can't.
    sourceSets["release"].kotlin.srcDir(if (project.hasProperty("emulator")) "src/debug/kotlin" else "src/device/kotlin")

    buildFeatures { compose = true; buildConfig = true }
    packaging { resources.excludes += "META-INF/**" }
    lint { checkReleaseBuilds = false }
    // Read where they lie, not unpacked first.
    androidResources { noCompress += "onnx" }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation(project(":guidance")) // brings :core along
    implementation(project(":nearby"))
    implementation(project(":online"))
    implementation(project(":trails"))
    implementation(project(":zones"))
    implementation("androidx.sqlite:sqlite-bundled:2.6.2")

    // Routing. Repacked by spikes/bench-app/tools/prepare.py: the published AAR carries about
    // 120 MB of debug data for each CPU type.
    implementation(files("libs/valhalla-mobile-stripped.aar"))
    // The voice: version 1.x, because 2.x can't turn text into sounds by itself. The voices themselves are a data part.
    implementation(files("libs/sherpa-onnx.aar"))
    implementation("io.github.rallista:valhalla-models:0.6.0")
    implementation("io.github.rallista:valhalla-models-config:0.6.0")
    implementation("com.squareup.moshi:moshi-kotlin:1.15.1")
    implementation("com.squareup.moshi:moshi-adapters:1.15.1")
    implementation("com.stadiamaps:osrm-openapi:0.0.10")
    // The OpenGL build: old head units have poor Vulkan or none.
    implementation("org.maplibre.gl:android-sdk-opengl:13.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    implementation(platform("androidx.compose:compose-bom:2025.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.12.2")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
}
