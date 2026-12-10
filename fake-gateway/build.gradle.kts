import java.time.Duration

plugins {
    // Version comes from the root build: the Kotlin Gradle plugin is already on the classpath
    // through `org.jetbrains.kotlin.android` (2.2.20). Naming a version here is an error.
    id("org.jetbrains.kotlin.jvm")
}

// A plain Kotlin/JVM module: no Android plugin, no SDK, so `./gradlew :fake-gateway:test`
// runs anywhere a JDK 17 does (including CI, which has no Android SDK).
//
// The module is also on :app's unit-test and androidTest classpaths, so its *main* sources must
// keep to APIs Android 10 (minSdk 29) actually has: no java.net.http, no java.util.HexFormat.
// The fake's own tests live in src/test, where the JDK is the whole platform, and use them freely.

dependencies {
    implementation("io.ktor:ktor-server-core:3.2.3")
    implementation("io.ktor:ktor-server-cio:3.2.3")
    implementation("io.ktor:ktor-server-websockets:3.2.3")

    testImplementation("junit:junit:4.13.2")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<Test>().configureEach {
    // The tests bind ephemeral loopback ports and share no state; a short timeout turns a
    // wedged socket into a failure instead of a hung build.
    timeout.set(Duration.ofMinutes(5))
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
