import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Release signing — same keystore as Pickwick. PICKWICK_KEYSTORE
// (local.properties or the environment) must point at the real release
// keystore; release builds fail without it. There is deliberately no debug-key
// fallback: the release key is the sole trust anchor for self-update, and
// Android refuses an in-place upgrade across a signature change.
val signingProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun signingProp(name: String): String? =
    (signingProps.getProperty(name) ?: System.getenv(name))?.takeIf { it.isNotBlank() }

val releaseKeystore: String? = signingProp("PICKWICK_KEYSTORE")

android {
    namespace = "io.pickwick.plus"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.pickwick.plus"
        minSdk = 26 // adaptive icons; every realistic target device is far above this
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"

        // Any persisted extractor-produced cursor is only readable by the
        // extractor version that wrote it — sourced from the catalog so the
        // stamp can't drift from the actual library.
        buildConfigField(
            "String",
            "EXTRACTOR_VERSION",
            "\"${libs.versions.newpipeextractor.get()}\""
        )
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = signingProp("PICKWICK_KEYSTORE_PASSWORD")
                keyAlias = signingProp("PICKWICK_KEY_ALIAS")
                keyPassword = signingProp("PICKWICK_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        resources.excludes += "META-INF/{AL2.0,LGPL2.1}"
    }

    // Constant filename so releases/latest/download/pickwickplus.apk never goes
    // stale — the version lives in the release tag.
    applicationVariants.all {
        if (buildType.name == "release") {
            outputs.all {
                (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl)
                    .outputFileName = "pickwickplus.apk"
            }
        }
    }
}

// Fail release *packaging* — not configuration, so an assembleDebug on a
// keyless runner still works — when the real key is absent. Without this the
// APK would come out unsigned and uninstallable, discovered only on-device.
gradle.taskGraph.whenReady {
    // Exact names only (no flavors): a trailing wildcard would also match
    // library-style tasks like bundleReleaseClassesToRuntimeJar, which sit in
    // the plain `gradlew test` graph and would break tests on keyless machines.
    val wantsRelease = allTasks.any {
        it.project == project && it.name.matches(Regex("(assemble|package|bundle|install)Release"))
    }
    if (wantsRelease && releaseKeystore == null) {
        error(
            "Release builds need the real signing key: set PICKWICK_KEYSTORE " +
                "(plus _PASSWORD, PICKWICK_KEY_ALIAS, PICKWICK_KEY_PASSWORD) in " +
                "local.properties or the environment."
        )
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    // Relock on app background needs the process-level lifecycle — activity
    // onStop alone can't distinguish "switched screens" from "left the app".
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    // Background audio (step 8): MediaSession, plus androidx.media for the
    // MediaSessionCompat.Token that PlayerNotificationManager still speaks.
    implementation(libs.media3.session)
    implementation(libs.androidx.media)
    implementation(libs.newpipeextractor)
    implementation(libs.okhttp)
    implementation(libs.okhttp.dnsoverhttps)
    implementation(libs.coil.compose)
    // Auto-retry of interrupted downloads when connectivity returns; survives
    // process death, which is the whole point.
    implementation(libs.androidx.work.runtime.ktx)
    testImplementation("junit:junit:4.13.2")
    // Test-only: android.jar's org.json is a stub that throws, so the JVM tests
    // for BoardStore's format need the real (tiny, no-transitive) implementation.
    // Never shipped — the app uses the platform's org.json.
    testImplementation("org.json:json:20231013")
}
