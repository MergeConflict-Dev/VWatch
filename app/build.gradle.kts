import java.util.Properties

plugins {
    id("com.android.application")
}

// Server settings come from local.properties (never committed) or environment variables:
//   vwatch.serverUrl      release server, default the live server
//   vwatch.debugServerUrl debug builds' server, default none, so test phones and emulators
//                         don't register themselves on the live server
//   vwatch.enrollToken    the server's ENROLL_TOKEN; without it the app won't self-register
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}
fun setting(name: String, env: String, default: String = ""): String =
    (localProps.getProperty(name) ?: System.getenv(env) ?: default).trim()
fun quoted(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
val enrollToken = setting("vwatch.enrollToken", "VWATCH_ENROLL_TOKEN")

android {
    namespace = "com.vwatch.audience"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.vwatch.audience"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "0.6-auto"
        // Release builds talk to the server over HTTPS only.
        manifestPlaceholders["cleartext"] = "false"
        // Bag phones are 64-bit ARM. ONNX Runtime alone is 25-45 MB per CPU type, so ship only this one.
        ndk { abiFilters += "arm64-v8a" }
        buildConfigField("String", "ENROLL_TOKEN", quoted(enrollToken))
        buildConfigField("String", "SERVER_URL", quoted(setting("vwatch.serverUrl", "VWATCH_SERVER_URL", "https://35-208-93-0.sslip.io")))
    }

    buildFeatures { buildConfig = true }

    buildTypes {
        debug {
            // Debug builds may also use plain http, for a test server on a laptop.
            // ...and run on the x86_64 emulator.
            ndk { abiFilters += "x86_64" }
            manifestPlaceholders["cleartext"] = "true"
            buildConfigField("String", "SERVER_URL", quoted(setting("vwatch.debugServerUrl", "VWATCH_DEBUG_SERVER_URL")))
        }
        release {
            isMinifyEnabled = false
            // Signed with the debug key for now, so a shared APK can be updated by the next one.
            // Switch to a real upload key before any Play Store release.
            signingConfig = signingConfigs.getByName("debug")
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

    // Runs the on-phone male/female model (assets/gender.onnx, trained by tools/gender/train.py).
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    implementation("androidx.activity:activity-ktx:1.12.4")
    implementation("androidx.core:core-ktx:1.17.0")

    testImplementation("junit:junit:4.13.2")
}
