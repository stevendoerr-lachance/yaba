import java.security.KeyStore
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// A build for the owner's own phone: includes the local sound pack from dist/s6-pack (see sourceSets below).
val privateBuild = providers.gradleProperty("yaba.private").orNull == "true"

// Certificate SHA-256 established by shipped releases 1.0.0..1.1.4; changing it breaks in-place upgrades and wipes the vault.
val expectedReleaseCertSha256 = "8d355959133ac352507d1e7c089f4553267d109c8004ddd84c246ce591860f13"

// A private build is told apart by its file names too (yaba-privat-<abi>-<type>.apk instead of app-...), so its folder
// never looks like a release that could be published.
if (privateBuild) {
    base {
        archivesName.set("yaba-privat")
    }
}

android {
    namespace = "dev.steven.s3control"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.steven.yaba"
        minSdk = 26
        targetSdk = 35
        versionCode = 8
        versionName = "1.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release assets: one APK per ABI plus a universal one.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    val keystorePath = providers.environmentVariable("YABA_KEYSTORE_FILE").orNull
        ?: providers.gradleProperty("yaba.keystore.file").orNull
    val releaseSigning = if (!keystorePath.isNullOrBlank()) {
        signingConfigs.create("release") {
            storeFile = rootProject.file(keystorePath)
            storePassword = providers.environmentVariable("YABA_KEYSTORE_PASSWORD").orNull
                ?: providers.gradleProperty("yaba.keystore.password").orNull ?: "android"
            keyAlias = providers.environmentVariable("YABA_KEY_ALIAS").orNull
                ?: providers.gradleProperty("yaba.key.alias").orNull ?: "androiddebugkey"
            keyPassword = providers.environmentVariable("YABA_KEY_PASSWORD").orNull
                ?: providers.gradleProperty("yaba.key.password").orNull ?: storePassword
        }
    } else {
        // Sideload build: falls back to the local debug key when YABA_KEYSTORE_FILE / yaba.keystore.file is unset;
        // verifyReleaseSigningCert below guarantees every published release APK carries expectedReleaseCertSha256.
        signingConfigs.getByName("debug")
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = if (privateBuild) "-privat-debug" else "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = releaseSigning
            if (privateBuild) versionNameSuffix = "-privat"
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
    }
    androidResources {
        noCompress += "zip"
    }
    sourceSets {
        getByName("main") {
            // Local sound pack (gitignored under dist/): VanMoof's S6 and S3 sounds and owner-supplied bells.
            // The owner's own files go into dist/s6-pack/assets/own_sounds/ (.wav or .vms); OwnSounds puts them
            // into the archive at the first start.
            // Third-party audio, so only in a build for the owner's own phone (-Pyaba.private=true), never in
            // a public release: a plain assembleRelease leaves it out even when the folder exists.
            val localS6Assets = rootProject.file("dist/s6-pack/assets")
            if (privateBuild && localS6Assets.isDirectory) {
                assets.srcDir(localS6Assets)
            }
        }
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

val allowNewReleaseCert = providers.gradleProperty("yaba.allowNewCert").orNull == "true"

val verifyReleaseSigningCert = tasks.register("verifyReleaseSigningCert") {
    group = "verification"
    description = "Verifies release APK certificate SHA-256 against shipped releases and stages R8 mapping.txt."
    doLast {
        val releaseDir = layout.buildDirectory.dir("outputs/apk/release").get().asFile
        val apks = releaseDir.listFiles { f -> f.isFile && f.extension == "apk" }?.sortedBy { it.name }.orEmpty()
        if (apks.isEmpty()) throw GradleException("No release APKs found in $releaseDir")

        val ksFile = android.buildTypes.getByName("release").signingConfig?.storeFile
        val ksPass = android.buildTypes.getByName("release").signingConfig?.storePassword
        val ksAlias = android.buildTypes.getByName("release").signingConfig?.keyAlias
        if (ksFile != null && ksFile.isFile && ksPass != null && ksAlias != null) {
            val ks = KeyStore.getInstance(ksFile, ksPass.toCharArray())
            val cert = ks.getCertificate(ksAlias)
                ?: throw GradleException("Alias '$ksAlias' not found in keystore $ksFile")
            val sha = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                .joinToString("") { "%02x".format(it) }
            if (!allowNewReleaseCert && sha != expectedReleaseCertSha256) {
                throw GradleException(
                    "Release keystore certificate SHA-256 mismatch!\n" +
                        "  Expected: $expectedReleaseCertSha256\n" +
                        "  Actual:   $sha\n" +
                        "Shipped YABA installations cannot upgrade across a key change without losing their vault."
                )
            }
        }

        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val exeName = if (isWin) "apksigner.bat" else "apksigner"
        val apksigner = android.sdkDirectory.resolve("build-tools")
            .listFiles { d -> d.isDirectory }
            ?.sortedByDescending { it.name }
            ?.map { it.resolve(exeName) }
            ?.firstOrNull { it.isFile }
            ?: throw GradleException("apksigner not found under ${android.sdkDirectory}/build-tools")

        val shaRegex = Regex("""Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]{64})""")
        for (apk in apks) {
            val pb = ProcessBuilder(apksigner.absolutePath, "verify", "--print-certs", apk.absolutePath)
            pb.environment()["JAVA_HOME"] = System.getProperty("java.home")
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            if (code != 0) throw GradleException("apksigner verify failed for ${apk.name}:\n$out")
            val digest = shaRegex.find(out)?.groupValues?.get(1)?.lowercase()
                ?: throw GradleException("Could not parse certificate SHA-256 from apksigner output for ${apk.name}:\n$out")
            if (!allowNewReleaseCert && digest != expectedReleaseCertSha256) {
                throw GradleException(
                    "Release APK ${apk.name} signed with unexpected certificate!\n" +
                        "  Expected: $expectedReleaseCertSha256\n" +
                        "  Actual:   $digest"
                )
            }
        }

        val mapping = layout.buildDirectory.file("outputs/mapping/release/mapping.txt").get().asFile
        if (mapping.isFile) {
            mapping.copyTo(releaseDir.resolve("mapping.txt"), overwrite = true)
        }
        if (privateBuild) {
            logger.warn("PRIVATE build (-Pyaba.private=true): these APKs contain third-party audio. Do not publish them.")
        }
    }
}

tasks.matching { it.name == "packageRelease" || it.name == "assembleRelease" }.configureEach {
    finalizedBy(verifyReleaseSigningCert)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.05.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.window:window:1.3.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")

    // Instrumented UI tests (no-scroll matrix for the onboarding, golden frames of the opening).
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
