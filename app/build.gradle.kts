import org.gradle.api.GradleException
import org.gradle.api.tasks.Sync
import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// --- Release version ---------------------------------------------------------
// scripts/version.py derives these from repo state alone: the bundled upstream tag plus the
// commit count of the shell (docs/release.md). The release workflow exports them, so no file is
// edited to cut a release. Debug builds fall back to the dev placeholder and need no setup.
val releaseVersionName: String? = providers.environmentVariable("SHELL_VERSION_NAME").orNull?.takeIf { it.isNotBlank() }
val releaseVersionCode: Int? = providers.environmentVariable("SHELL_VERSION_CODE").orNull?.toIntOrNull()

// --- Release signing ---------------------------------------------------------
// One key for this app, supplied only as CI secrets (or an env var on the maintainer's machine).
// Nothing here reads a committed keystore: the repo holds no key material.
val keystoreBase64: String? = providers.environmentVariable("KEYSTORE_BASE64").orNull?.trim()?.takeIf { it.isNotEmpty() }
val keystorePathEnv: String? = providers.environmentVariable("KEYSTORE_FILE").orNull?.trim()?.takeIf { it.isNotEmpty() }
val keystorePassword: String? = providers.environmentVariable("KEYSTORE_PASSWORD").orNull?.takeIf { it.isNotEmpty() }
val releaseKeyAlias: String? = providers.environmentVariable("KEY_ALIAS").orNull?.takeIf { it.isNotEmpty() }
val releaseKeyPassword: String? = providers.environmentVariable("KEY_PASSWORD").orNull?.takeIf { it.isNotEmpty() }

// KEYSTORE_BASE64 is decoded into build/ by decodeReleaseKeystore, never written to the source tree.
val decodedKeystore = layout.buildDirectory.file("keystore/release.keystore")
val releaseStoreFile: File? = when {
    keystoreBase64 != null -> decodedKeystore.get().asFile
    keystorePathEnv != null -> file(keystorePathEnv)
    else -> null
}

val missingReleaseInputs: List<String> = listOfNotNull(
    when {
        releaseStoreFile == null -> "KEYSTORE_BASE64 (base64 of the .jks) or KEYSTORE_FILE (path to it)"
        !releaseStoreFile.isFile && keystoreBase64 == null -> "KEYSTORE_FILE (no file at ${releaseStoreFile.path})"
        else -> null
    },
    if (keystorePassword == null) "KEYSTORE_PASSWORD" else null,
    if (releaseKeyAlias == null) "KEY_ALIAS" else null,
    if (releaseKeyPassword == null) "KEY_PASSWORD" else null,
    if (releaseVersionName == null) "SHELL_VERSION_NAME (scripts/version.py --format shell)" else null,
    if (releaseVersionCode == null) "SHELL_VERSION_CODE (scripts/version.py --format shell)" else null,
)
val releaseSigningReady: Boolean = missingReleaseInputs.isEmpty()

val decodeReleaseKeystore = tasks.register("decodeReleaseKeystore") {
    group = "build"
    description = "Materialise the release keystore from KEYSTORE_BASE64 into build/ (never committed)."
    onlyIf { keystoreBase64 != null }
    val target = decodedKeystore.get().asFile
    val encoded = keystoreBase64
    outputs.file(target)
    doLast {
        target.parentFile.mkdirs()
        // MIME decoder tolerates the line wrapping a base64 secret usually carries.
        target.writeBytes(Base64.getMimeDecoder().decode(encoded))
    }
}

android {
    namespace = "io.github.ignamiranda.hermesandroid"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.ignamiranda.hermesandroid"
        minSdk = 29
        targetSdk = 35
        versionCode = releaseVersionCode ?: 1
        // Bundled Hermes version plus shell revision (GLOSSARY.md: 1.0.0.137 = Hermes v1.0.0,
        // shell commit 137). The release workflow always supplies both; see docs/release.md.
        versionName = releaseVersionName ?: "1.0.0.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            val store = releaseStoreFile
            val storePass = keystorePassword
            val alias = releaseKeyAlias
            val keyPass = releaseKeyPassword
            if (store != null && storePass != null && alias != null && keyPass != null) {
                storeFile = store
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // No signing config when the secrets are absent, and packageRelease below refuses to
            // run: a release build either ships signed or does not ship at all.
            signingConfig = if (releaseSigningReady) signingConfigs.getByName("release") else null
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
    // The socket proxy's server side: the 101 handshake and the raw frame session (ticket 6).
    implementation("io.ktor:ktor-server-websockets:3.2.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // The gateway leg: the reachability probe here, the REST/WebSocket proxy (tickets 5-6) after.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Reading the update check's release JSON (ticket 11); no reflection, tree model only.
    implementation("com.google.code.gson:gson:2.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation(project(":fake-gateway"))

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    // Captures the ACTION_VIEW sign-in start so a device test can assert the authorize URL
    // without a browser app resolving it (ticket 7).
    androidTestImplementation("androidx.test.espresso:espresso-intents:3.6.1")
    androidTestImplementation(project(":fake-gateway"))
}

// --- Release signing gate ----------------------------------------------------
// AGP happily emits app-release-unsigned.apk when no signing config is present. That APK must
// never reach a Release, so the release packaging task fails loudly instead.
tasks.matching { it.name == "packageRelease" }.configureEach {
    if (releaseSigningReady) {
        if (keystoreBase64 != null) {
            dependsOn(decodeReleaseKeystore)
        }
    } else {
        doFirst {
            throw GradleException(
                "Refusing to build an unsigned release APK. Missing: ${missingReleaseInputs.joinToString(", ")}. " +
                    "Set the release secrets listed in docs/release.md, or build :app:assembleDebug.",
            )
        }
    }
}

// --- Upstream webapp staging -------------------------------------------------
// The 63 MB upstream bundle is never committed (see .gitignore). It is copied from
// HERMES_WEBAPP_DIST into app/src/main/assets/webapp, preserving the bundle's directory
// layout, and the copy is wired into every asset-merge task so :app:assembleDebug
// (and the androidTest APK) always carries the bundle. scripts/stage-webapp.sh is the
// release-path stager (it also carries LICENSE, the OFL texts and release-info.json); this
// task keeps a plain `./gradlew :app:assembleDebug` working for local development.
// Where the built upstream bundle comes from. CI exports HERMES_WEBAPP_DIST; a developer either
// does the same or drops the bundle at <repo>/webapp-dist. There is deliberately no machine-local
// default baked in: a public repo must not name one person's checkout.
val webappDist: Provider<String> = providers.environmentVariable("HERMES_WEBAPP_DIST")
    .orElse(layout.projectDirectory.dir("../webapp-dist").asFile.absolutePath)

val stageWebapp = tasks.register<Sync>("stageWebapp") {
    group = "build"
    description = "Copy the upstream dist-webapp bundle into app assets (never committed)."
    from(webappDist)
    into(layout.projectDirectory.dir("src/main/assets/webapp"))
    doFirst {
        val src = file(webappDist.get())
        require(src.isDirectory) {
            "HERMES_WEBAPP_DIST does not point at a built webapp bundle: $src. " +
                "Set it to an upstream apps/desktop/dist-webapp, or place one at <repo>/webapp-dist."
        }
        require(File(src, "index.html").isFile && File(src, "hermes-build.json").isFile) {
            "Bundle at $src is missing index.html or hermes-build.json"
        }
    }
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(stageWebapp)
}

// Release-only lint reads the merged assets, so it must see the staged bundle too; without this
// dependency Gradle 8 fails the release build on an implicit-dependency validation error.
tasks.matching {
    (it.name.startsWith("generate") && it.name.endsWith("LintVitalReportModel")) || it.name.startsWith("lintVital")
}.configureEach {
    dependsOn(stageWebapp)
}
