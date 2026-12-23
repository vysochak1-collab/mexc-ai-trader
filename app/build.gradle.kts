import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val versionMajor = 28
val versionMinor = 14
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

// v28.12: the permanent key of this app (v25.0 ... v28.1 were signed with it). It is used whenever GitHub Secrets are
// empty, so every build has the same signature and installs over the previous one. After 19 Dec 2026 the file was
// missing and each build got a new temporary debug key: that was the "package conflicts" error on every update.
val repoKeystore = file("mexc_release.jks")
val hasPermanentKey = hasExternalKeystore || repoKeystore.exists()
if (System.getenv("GITHUB_ACTIONS") == "true" && !hasPermanentKey) {
    throw GradleException("Немає app/mexc_release.jks і не задані KEYSTORE_* у GitHub Secrets: APK з тимчасовим ключем не встановиться поверх старої версії.")
}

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
        if (hasPermanentKey) {
            create("release") {
                if (hasExternalKeystore) {
                    storeFile = file(envKsPath!!)
                    storePassword = envKsPass
                    keyAlias = envKeyAlias
                    keyPassword = envKeyPass.ifBlank { envKsPass }
                } else {
                    storeFile = repoKeystore
                    storePassword = "MexcAiRelease2026!"
                    keyAlias = "mexc_ai_release"
                    keyPassword = "MexcAiRelease2026!"
                }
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
            signingConfig = if (hasPermanentKey) {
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

    testOptions {
        // Unit tests run on the JVM: android.jar stubs return defaults instead of throwing
        unitTests.isReturnDefaultValues = true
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
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
