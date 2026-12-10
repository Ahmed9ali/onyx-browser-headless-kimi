plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.onyx.browser"
    compileSdk = 35

    val propVersionCode = project.findProperty("versionCode")?.toString()?.toIntOrNull()
    val propVersionName = project.findProperty("versionName")?.toString()
    val envRunNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()

    defaultConfig {
        applicationId = "com.onyx.browser.wyclch"
        minSdk = 26
        targetSdk = 35
        versionCode = propVersionCode ?: (if (envRunNumber != null) 1000 + envRunNumber else 1)
        versionName = propVersionName ?: (if (envRunNumber != null) {
            val major = 1 + envRunNumber / 1000
            val minor = (envRunNumber / 100) % 10
            val patch = envRunNumber % 100
            "$major.$minor.$patch"
        } else "1.0.0")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a", "x86_64"))
        }

        vectorDrawables {
            useSupportLibrary = true
        }

        buildConfigField("boolean", "IS_PRERELEASE", "false")
    }

    val enableSplits = project.findProperty("enableAbiSplits")?.toString()?.toBoolean() ?: false

    splits {
        abi {
            isEnable = enableSplits
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        // Standard AGP debug config: use the CI-generated ./debug.keystore when present,
        // otherwise AGP creates/uses ~/.android/debug.keystore itself (validateSigningDebug never fails).
        getByName("debug") {
            val ciKeystore = file("${rootDir}/debug.keystore")
            if (ciKeystore.exists() && ciKeystore.length() > 0) {
                storeFile = ciKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        create("debugConfig") {
            val rootDebugKeystore = file("${rootDir}/debug.keystore")
            if (rootDebugKeystore.exists()) {
                storeFile = rootDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            } else {
                val defaultDebug = getByName("debug")
                storeFile = defaultDebug.storeFile
                storePassword = defaultDebug.storePassword
                keyAlias = defaultDebug.keyAlias
                keyPassword = defaultDebug.keyPassword
            }
        }
        create("release") {
            val keystorePath = System.getenv("KEYSTORE_PATH")
            val defaultKeystore = rootProject.file("keystore/release.keystore")

            val envStorePass = (System.getenv("KEYSTORE_PASSWORD") ?: System.getenv("STORE_PASSWORD"))?.takeUnless { it.isBlank() }
            val envKeyAlias = System.getenv("KEY_ALIAS")?.takeUnless { it.isBlank() }
            val envKeyPass = System.getenv("KEY_PASSWORD")?.takeUnless { it.isBlank() }

            if (!keystorePath.isNullOrBlank() && file(keystorePath).exists()) {
                storeFile = file(keystorePath)
                storePassword = envStorePass
                keyAlias = envKeyAlias ?: "onyx-browser"
                keyPassword = envKeyPass ?: envStorePass
            } else if (defaultKeystore.exists()) {
                storeFile = defaultKeystore
                storePassword = envStorePass
                keyAlias = envKeyAlias ?: "onyx-browser"
                keyPassword = envKeyPass ?: envStorePass
            } else {
                val debugConfig = signingConfigs.getByName("debugConfig")
                storeFile = debugConfig.storeFile
                storePassword = debugConfig.storePassword
                keyAlias = debugConfig.keyAlias
                keyPassword = debugConfig.keyPassword
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
            buildConfigField("boolean", "IS_PRERELEASE", "false")
        }
        create("prerelease") {
            initWith(getByName("release"))
            applicationIdSuffix = ".prerelease"
            signingConfig = signingConfigs.getByName("release")
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "IS_PRERELEASE", "true")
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
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(project(":core:common"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.cardview)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.swiperefreshlayout)

    // Jetpack Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // Room Database
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Encrypted Database (SQLCipher + AndroidX Security)
    implementation(libs.sqlcipher)
    implementation(libs.androidx.sqlite.ktx)
    implementation(libs.androidx.security.crypto)

    // AndroidX WebKit & Media Playback
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.media)
    implementation(libs.androidx.biometric)

    // Preferences
    implementation(libs.androidx.preference.ktx)

    // Coroutines & Networking (Internal Multi-Threaded Downloader)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)

    // CameraX
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    // ML Kit Barcode Scanning (for QR code scanner)
    implementation(libs.mlkit.barcode.scanning)

    // AndroidX WorkManager (Periodic Silent Background Filter Sync)
    implementation(libs.androidx.work.runtime.ktx)

    // Credential Manager & Passkeys (WebAuthn / FIDO2 / Google Password Manager)
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play.services.auth)

    // Unit Testing
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}


