plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.codeg0blin.videowallpaper"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.codeg0blin.videowallpaper"
        minSdk = 26
        targetSdk = 34
        // CI builds number themselves from the GitHub Actions run, so every
        // published release is newer than the last (Android only installs
        // an update over an app if its versionCode is higher).
        val ciRun = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
        versionCode = if (ciRun != null) 100 + ciRun else 14
        versionName = if (ciRun != null) "1.5.$ciRun" else "1.5.0-local"
    }

    // Release signing key. In GitHub Actions it comes from the
    // KEYSTORE_BASE64 secret (decoded to SIGNING_KEYSTORE_PATH). Every
    // version must be signed with the SAME key, or Android refuses to
    // install it as an update. Locally, falls back to the debug key.
    signingConfigs {
        create("release") {
            val ks = System.getenv("SIGNING_KEYSTORE_PATH")
            if (ks != null) {
                storeFile = file(ks)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD") ?: "android"
                keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: "androiddebugkey"
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: "android"
            }
        }
    }

    buildTypes {
        release {
            signingConfig = if (System.getenv("SIGNING_KEYSTORE_PATH") != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            // Shrink unused library code and resources (see proguard-rules.pro:
            // names are kept readable for crash reports).
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        viewBinding = true
    }
    dependenciesInfo {
       includeInApk = false
       includeInBundle = false
   }
}

// Used only by the CI security scan: `-PosvLock --write-locks` writes
// app/gradle.lockfile listing every library that ships inside the APK
// (the release runtime classpath) for OSV-Scanner. Build-tool-only
// libraries (lint, the device test runner...) never reach the phone, so
// they're not part of the scan. Normal builds don't lock anything.
if (project.hasProperty("osvLock")) {
    configurations.matching { it.name == "releaseRuntimeClasspath" }.configureEach {
        resolutionStrategy.activateDependencyLocking()
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // Video editor: trim, crop and compress on-device (fully offline).
    implementation("androidx.media3:media3-transformer:1.4.1")
    implementation("androidx.media3:media3-effect:1.4.1")
    implementation("androidx.media3:media3-common:1.4.1")

    testImplementation("junit:junit:4.13.2")

    constraints {
        // Media3 pulls in Guava 33.0.0, affected by GHSA-xxph-c9ww-hj94 (memory
        // exhaustion when deserializing attacker-supplied Java objects).
        // LivePaper never deserializes untrusted objects, but the fix is free.
        implementation("com.google.guava:guava:33.7.2-android") {
            because("GHSA-xxph-c9ww-hj94 fixed in 33.7.2")
        }
    }
}
