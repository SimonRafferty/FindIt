// Everything that uses the internet. All logic is plain Kotlin, tested on the PC; Android is used
// only in the android/ folder (where files and keys are kept).
plugins {
    // Versions come from the root build file.
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "uk.co.findit.satnav.online"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.all {
            it.systemProperty("findit.root", rootProject.file("..").absolutePath)
            it.systemProperty("findit.publish", project.findProperty("toPublish")?.let { rootProject.file("../$it").absolutePath } ?: "")
        }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(project(":core"))
    testImplementation("junit:junit:4.13.2")
    // Android has org.json built in; its PC stub only throws, so the tests bring the real one.
    testImplementation("org.json:json:20240303")
}
