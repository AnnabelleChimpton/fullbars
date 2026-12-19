import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.4.21"
    `java-library`
}

group = "srtlakt"
version = "0.1.0-SNAPSHOT"

java {
    // Android-compatible bytecode; no Android dependencies so it builds and tests on any JVM.
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Moblink's JSON messages (tree API only: no compiler plugin needed).
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    testImplementation(kotlin("test"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
    // More bonding-lab seeds before a release: ./gradlew test -Dbondlab.seeds=30
    System.getProperty("bondlab.seeds")?.let { systemProperty("bondlab.seeds", it) }
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// HotSpot may otherwise optimize away per-packet objects before the measurement starts.
tasks.register<Test>("testPacketAllocations") {
    description = "Check the sender's allocation budget without HotSpot escape analysis."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform()
    filter { includeTestsMatching("srtlakt.AllocationTest") }
    jvmArgs("-XX:-DoEscapeAnalysis")
    testLogging {
        events("passed", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
