plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The release workflow passes the version from the git tag, e.g. v1.2.3.
val appVersion = System.getenv("VERSION_NAME")?.removePrefix("v") ?: "0.0.0"
val (major, minor, patch) = appVersion.split(".").map { it.toInt() }
val keystore = System.getenv("KEYSTORE_FILE")

android {
    namespace = "io.github.maleshep.phonemic"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.maleshep.phonemic"
        minSdk = 29
        targetSdk = 35
        versionName = appVersion
        versionCode = maxOf(1, major * 1_000_000 + minor * 1_000 + patch)
        buildConfigField("String", "UPDATE_REPO", "\"${System.getenv("GITHUB_REPOSITORY") ?: "maleshep/PhoneMic"}\"")
    }

    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = "phonemic"
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    // The scanner library pulls in an old Fragment release that breaks permission results.
    implementation("androidx.fragment:fragment:1.8.5")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Google's QR scanner screen: no camera permission and almost no app size.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
}
