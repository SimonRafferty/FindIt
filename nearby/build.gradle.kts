// Sharing straight from one FindIt to another over Wi-Fi. No Android classes, so it runs on the PC too.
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
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation("junit:junit:4.13.2")
}

// Sends a data package from this PC to a device whose Nearby devices page is open:
// set FINDIT_PACKAGE to the package folder, FINDIT_TO to the address shown on the device and, if not all of it is to go,
// FINDIT_PARTS to such as closures,voice; then gradlew :nearby:sendPackage
tasks.register<JavaExec>("sendPackage") {
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("uk.co.findit.satnav.nearby.SendPackageKt")
    args = listOf("FINDIT_PACKAGE", "FINDIT_TO", "FINDIT_PARTS").mapNotNull { System.getenv(it) }
}
