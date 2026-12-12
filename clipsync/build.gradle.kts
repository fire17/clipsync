import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

// Release signing comes ONLY from the environment (CI: GitHub secrets; Mac: ../keystore/secrets.env).
// Nothing secret lives in this repo.
val ksPath: String? = providers.environmentVariable("CLIPSYNC_KS_PATH").orNull
val ksPass: String? = providers.environmentVariable("CLIPSYNC_KS_PASS").orNull
val ksAlias: String? = providers.environmentVariable("CLIPSYNC_KEY_ALIAS").orNull
val ksKeyPass: String? = providers.environmentVariable("CLIPSYNC_KEY_PASS").orNull
val hasSigning = !ksPath.isNullOrBlank() && !ksPass.isNullOrBlank()

// Monotonic versionCode: the CI run number, so every build installs over the previous one.
val runNumber: Int = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toIntOrNull() ?: 1

// versionName is the human release, bumped BY HAND per release (it used to be "0.1.$runNumber", which tied the
// release name to the CI counter: run #1 shipped as 0.1.1). The build number is versionCode (shown in the UI).
val appVersionName = "0.1.2"

android {
    namespace = "dev.fire17.clipsync"
    compileSdk = 35

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    defaultConfig {
        applicationId = "dev.fire17.clipsync"
        minSdk = 30
        targetSdk = 35
        versionCode = runNumber
        versionName = appVersionName
        // iroh-android ships a native lib; the phone (Fold 6) is arm64.
        ndk { abiFilters += "arm64-v8a" }
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
            // iroh-ffi ships JNA desktop binaries inside the AAR that Android can never load.
            excludes += setOf(
                "/win32-x86-64/**", "/win32-x86/**",
                "/darwin-aarch64/**", "/darwin-x86-64/**", "/darwin/**",
                "/linux-x86-64/**", "/linux-aarch64/**", "/linux-arm/**",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = file(ksPath!!)
                storePassword = ksPass
                keyAlias = ksAlias ?: "clipsync"
                keyPassword = ksKeyPass ?: ksPass
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false   // Shizuku instantiates the UserService by class name; iroh uses JNA
            if (hasSigning) signingConfig = signingConfigs.getByName("release")
        }
    }

    // Keep the build lean: lint runs only in test.yml. iroh-ffi references java.lang.ref.Cleaner
    // behind a Class.forName guard lint cannot see (droidhand/keyboard precedent).
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Same iroh as the CCVoice keyboard (1.1.0) — proven to interoperate with the Mac's python iroh 1.2.0.
    implementation("computer.iroh:iroh-android:1.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    // Real org.json on the JVM test classpath (android.jar's copy is a stub under unit tests).
    testImplementation("org.json:json:20240303")
}
