// Pure logic only: no Android classes, so everything here is unit-tested on the PC.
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
    // SQLite driver interfaces; the app supplies the bundled SQLite (which has R-tree).
    api("androidx.sqlite:sqlite:2.6.2")
    implementation("ch.poole:OpeningHoursParser:0.28.2")
    // JSON: Android has org.json built in, so it is only needed here to compile and for the PC tests.
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")

    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.sqlite:sqlite-bundled:2.6.2")
}

tasks.test {
    // Lets the test-database test write build/testdata/pois.sqlite from testdata/tiny_pois.sql.
    systemProperty("findit.testdata", rootProject.file("testdata").absolutePath)
    systemProperty("findit.testout", layout.buildDirectory.dir("testdata").get().asFile.absolutePath)
}
