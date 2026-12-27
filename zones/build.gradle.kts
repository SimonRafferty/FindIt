// Emission zones, charges, filters and tolls. Pure logic only: no Android
// classes, so everything here is unit-tested on the PC.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(project(":core"))
    // JSON: Android has org.json built in, so it is only needed here to compile and for the PC tests.
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // The tests run on the built data/zones/zones.json.
    systemProperty("findit.root", rootProject.file("..").absolutePath)
}
