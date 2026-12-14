plugins {
    id("com.android.application")
}

android {
    namespace = "com.vwatch.audience"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.vwatch.audience"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2-upload"
        // Release builds talk to the server over HTTPS only.
        manifestPlaceholders["cleartext"] = "false"
    }

    buildTypes {
        debug {
            // Debug builds may also use plain http, for a test server on a laptop.
            manifestPlaceholders["cleartext"] = "true"
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    val camerax = "1.6.2"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    // On-device face detection with tracking IDs, head angles and smile probability.
    // Bundled model: works fully offline, no Google Play Services download.
    implementation("com.google.mlkit:face-detection:16.1.7")

    implementation("androidx.activity:activity-ktx:1.12.4")
    implementation("androidx.core:core-ktx:1.17.0")

    testImplementation("junit:junit:4.13.2")
}
