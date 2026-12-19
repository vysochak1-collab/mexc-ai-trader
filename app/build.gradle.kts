import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val versionMajor = 28
val versionMinor = 6
val versionPatch = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1).coerceIn(0, 9999)

val localKsProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

val envKsPath = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
    ?: localKsProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
val envKsPass = System.getenv("KEYSTORE_PASSWORD") ?: localKsProps.getProperty("storePassword") ?: ""
val envKeyAlias = System.getenv("KEY_ALIAS") ?: localKsProps.getProperty("keyAlias") ?: ""
val envKeyPass = System.getenv("KEY_PASSWORD") ?: localKsProps.getProperty("keyPassword") ?: ""
val hasExternalKeystore = !envKsPath.isNullOrBlank() && file(envKsPath).exists() && envKsPass.isNotBlank() && envKeyAlias.isNotBlank()

android {
    namespace = "com.mexcai.trader"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mexcai.trader"
        minSdk = 26
        targetSdk = 34
        // Monotonic up to 9,999 CI builds per minor version (fixes run_number > 99 collision!)
        versionCode = versionMajor * 1_000_000 + versionMinor * 10_000 + versionPatch
        versionName = "$versionMajor.$versionMinor.$versionPatch"
    }

    signingConfigs {
        if (hasExternalKeystore) {
            create("release") {
                storeFile = file(envKsPath!!)
                storePassword = envKsPass
                keyAlias = envKeyAlias
                keyPassword = envKeyPass
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isDebuggable = false
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (hasExternalKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
        debug {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
