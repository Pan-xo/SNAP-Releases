plugins {
    id("com.android.application")
    kotlin("android")
}

val malClientId = providers.gradleProperty("MAL_CLIENT_ID").orNull.orEmpty().trim()
require(malClientId.isEmpty() || Regex("[A-Za-z0-9_-]{1,128}").matches(malClientId)) {
    "MAL_CLIENT_ID has an invalid format"
}
val betaFlag = providers.gradleProperty("SNAP_BETA_BUILD").orNull
require(betaFlag == null || betaFlag.equals("true", true) || betaFlag.equals("false", true)) {
    "SNAP_BETA_BUILD must be true or false"
}
val betaRequested = betaFlag.equals("true", ignoreCase = true)
val publicFlag = providers.gradleProperty("SNAP_PUBLIC_RELEASE").orNull
require(publicFlag == null || publicFlag.equals("true", true) || publicFlag.equals("false", true)) {
    "SNAP_PUBLIC_RELEASE must be true or false"
}
val publicReleaseRequested = publicFlag.equals("true", ignoreCase = true)
val diagnosticFlag = providers.gradleProperty("SNAP_ALLOW_UNCONFIGURED_MAL").orNull
require(diagnosticFlag == null || diagnosticFlag.equals("true", true) || diagnosticFlag.equals("false", true)) {
    "SNAP_ALLOW_UNCONFIGURED_MAL must be true or false"
}
val diagnosticOnly = diagnosticFlag.equals("true", ignoreCase = true)
val communityDatasetEnabled = providers.gradleProperty("SNAP_COMMUNITY_DATASET").orNull == "true"
val communitySignalsEnabled = providers.gradleProperty("SNAP_COMMUNITY_SIGNALS").orNull == "true"
val localLibVlc = providers.gradleProperty("SNAP_LIBVLC_AAR").orNull?.let { path ->
    rootProject.file(path).also {
        require(it.isFile && it.extension == "aar") { "SNAP_LIBVLC_AAR must be a rebuilt LibVLC AAR" }
    }
}
val catalogConfigured = malClientId.isNotBlank()
if (betaRequested) {
    require(catalogConfigured && !diagnosticOnly) {
        "A SNAP beta requires its registered MAL_CLIENT_ID and cannot use diagnostic mode"
    }
}
val publicSigning = if (publicReleaseRequested) {
    require(!betaRequested && !diagnosticOnly && catalogConfigured) {
        "A public release requires the registered MAL catalog and the release build type"
    }
    listOf("SNAP_RELEASE_KEYSTORE", "SNAP_RELEASE_STORE_PASSWORD", "SNAP_RELEASE_KEY_ALIAS",
        "SNAP_RELEASE_KEY_PASSWORD").associateWith { name ->
        providers.environmentVariable(name).orNull?.takeIf(String::isNotBlank)
            ?: error("Set $name in the release environment")
    }.also { signing ->
        require(rootProject.file(signing.getValue("SNAP_RELEASE_KEYSTORE")).isFile) {
            "The release keystore file is unavailable"
        }
        require(!signing.getValue("SNAP_RELEASE_KEY_ALIAS").equals("androiddebugkey", ignoreCase = true)) {
            "Public builds require the release key"
        }
    }
} else null

// Attach validation to the packaging tasks so aliases and dependent tasks receive it too.
val validateDebugCatalog by tasks.registering {
    doLast {
        require(!publicReleaseRequested) { "Use assembleRelease for a public APK" }
        require(catalogConfigured || diagnosticOnly) {
            "Provide SNAP's registered MAL_CLIENT_ID or set -PSNAP_ALLOW_UNCONFIGURED_MAL=true for a diagnostic build"
        }
    }
}
val validateReleaseCatalog by tasks.registering {
    doLast {
        require(catalogConfigured && !diagnosticOnly) {
            "A SNAP release requires its registered MAL_CLIENT_ID and cannot use diagnostic mode"
        }
    }
}
tasks.configureEach {
    when (name) {
        "packageDebug", "packageDebugBundle" -> dependsOn(validateDebugCatalog)
        "packageRelease", "packageReleaseBundle" -> dependsOn(validateReleaseCatalog)
    }
}

android {
    namespace = "dev.panxo.snap"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.panxo.snap"
        minSdk = 28
        targetSdk = 35
        versionCode = if (publicReleaseRequested) 10 else 9
        versionName = when {
            publicReleaseRequested -> "1.0.0"
            betaRequested -> "1.0.0-rc.1"
            else -> "1.0.0-dev"
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }

        buildConfigField("String", "MAL_CLIENT_ID", "\"$malClientId\"")
        buildConfigField("boolean", "MAL_CLIENT_CONFIGURED", "$catalogConfigured")
        buildConfigField("boolean", "SNAP_BETA_BUILD", "$betaRequested")
        buildConfigField("boolean", "SNAP_PUBLIC_RELEASE", "$publicReleaseRequested")
        buildConfigField("boolean", "SNAP_COMMUNITY_DATASET", "$communityDatasetEnabled")
        buildConfigField("boolean", "SNAP_COMMUNITY_SIGNALS", "$communitySignalsEnabled")
        buildConfigField("boolean", "MAL_DIAGNOSTIC_ONLY", "$diagnosticOnly")
        // The APK identifies the ACTUAL checked-out source commit. PR CI
        // commonly checks out a synthetic merge commit, not the PR head.
        // SNAP_SOURCE_SHA can be supplied for a detached source archive.
        val candidateSha = providers.gradleProperty("SNAP_SOURCE_SHA").orNull
            ?: providers.exec { commandLine("git", "rev-parse", "HEAD") }
                .standardOutput.asText.get().trim()
        require(Regex("[a-fA-F0-9]{40}").matches(candidateSha)) {
            "Provide a verified 40-character SNAP_SOURCE_SHA when building outside git"
        }
        buildConfigField("String", "SNAP_BUILD_SHA", "\"$candidateSha\"")
    }

    // Keep the existing private QA signer for in-place updates. Distribution
    // builds must not expose the app database or the debugger to adb.
    buildTypes.named("debug") {
        isDebuggable = !betaRequested
    }
    publicSigning?.let { signing ->
        val production = signingConfigs.create("snapPublic") {
            storeFile = rootProject.file(signing.getValue("SNAP_RELEASE_KEYSTORE"))
            storePassword = signing.getValue("SNAP_RELEASE_STORE_PASSWORD")
            keyAlias = signing.getValue("SNAP_RELEASE_KEY_ALIAS")
            keyPassword = signing.getValue("SNAP_RELEASE_KEY_PASSWORD")
        }
        buildTypes.named("release") { signingConfig = production }
    }

    buildFeatures {
        buildConfig = true
    }

    testOptions.unitTests.isIncludeAndroidResources = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":android:core"))
    implementation("androidx.core:core:1.7.0")
    implementation("org.libtorrent4j:libtorrent4j:2.1.0-39")
    implementation("org.libtorrent4j:libtorrent4j-android-arm64:2.1.0-39")
    implementation("org.libtorrent4j:libtorrent4j-android-x86_64:2.1.0-39")
    if (localLibVlc == null) {
        implementation("org.videolan.android:libvlc-all:3.7.7")
    } else {
        implementation(files(localLibVlc))
        implementation("androidx.annotation:annotation:1.7.1")
        implementation("androidx.legacy:legacy-support-v4:1.0.0")
    }
    // D04 Media3 1.10.1: chosen for existing Kotlin 2.1.21 baseline.
    // 1.11.x upstream moved to Kotlin 2.2; D02 must review upgrade/ABI/APK size.
    // Both are Android-native decoders; no duplicate torrent or FFmpeg bundle.
    implementation("androidx.media3:media3-exoplayer:1.10.1")
    implementation("androidx.media3:media3-ui:1.10.1")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    val nativeTestPlatform = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
        "windows"
    } else {
        "linux"
    }
    testImplementation("org.libtorrent4j:libtorrent4j-$nativeTestPlatform:2.1.0-39")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

/**
 * D02's fail-closed preflight for user-facing beta artifacts.
 * Run with -PMAL_CLIENT_ID supplied privately; no ID is printed to logs.
 */
tasks.register("verifyMalPublicCatalogConfig") {
    group = "verification"
    description = "Fails if SNAP's public MAL application ID is missing/invalid"
    doLast {
        val id = providers.gradleProperty("MAL_CLIENT_ID").orNull.orEmpty().trim()
        check(Regex("[A-Za-z0-9_-]{1,128}").matches(id)) {
            "MAL public client ID is missing or malformed. Register SNAP's own app before a beta build."
        }
        println("SNAP official MAL catalog configuration: PRESENT (registration/live response not yet proven)")
    }
}
