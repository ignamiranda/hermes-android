import org.gradle.api.tasks.Sync

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.ignamiranda.hermesandroid"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.ignamiranda.hermesandroid"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        // Bundled Hermes version plus shell revision (GLOSSARY.md: 1.0.0.1 = Hermes v1.0.0,
        // first shell build). Ticket 10 replaces this with the bundle-derived value at release.
        versionName = "1.0.0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/INDEX.LIST"
            excludes += "META-INF/io.netty.versions.properties"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // The activity's ActivityResultLauncher (ticket 9) delegates the picker to the system and
    // survives recreation; ComponentActivity is what exposes registerForActivityResult.
    implementation("androidx.activity:activity:1.9.0")
    implementation("io.ktor:ktor-server-core:3.2.3")
    implementation("io.ktor:ktor-server-cio:3.2.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // The gateway leg: the reachability probe here, the REST/WebSocket proxy (tickets 5-6) after.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation(project(":fake-gateway"))

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation(project(":fake-gateway"))
}

// --- Upstream webapp staging -------------------------------------------------
// The 63 MB upstream bundle is never committed (see .gitignore). It is copied from
// HERMES_WEBAPP_DIST into app/src/main/assets/webapp, preserving the bundle's directory
// layout, and the copy is wired into every asset-merge task so :app:assembleDebug
// (and the androidTest APK) always carries the bundle. Ticket 10 may override the
// environment variable in CI with the freshly built dist.
val webappDist: Provider<String> = providers.environmentVariable("HERMES_WEBAPP_DIST")
    .orElse("C:/Users/ignam/.hermes/hermes-agent/apps/desktop/dist-webapp")

val stageWebapp = tasks.register<Sync>("stageWebapp") {
    group = "build"
    description = "Copy the upstream dist-webapp bundle into app assets (never committed)."
    from(webappDist)
    into(layout.projectDirectory.dir("src/main/assets/webapp"))
    doFirst {
        val src = file(webappDist.get())
        require(src.isDirectory) {
            "HERMES_WEBAPP_DIST does not point at a built webapp bundle: $src"
        }
        require(File(src, "index.html").isFile && File(src, "hermes-build.json").isFile) {
            "Bundle at $src is missing index.html or hermes-build.json"
        }
    }
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(stageWebapp)
}
