plugins {
    id("com.android.application")
}

// Versionsnummer = Minuten seit 1.1.2026: steigt mit jedem Build (GitHub und PC), damit jede neuere Version als
// Update installiert werden kann. Der GitHub-Build setzt VERSION_CODE/VERSION_NAME selbst (.github/workflows/build.yml).
val buildMinutes = ((System.currentTimeMillis() / 1000L - 1_767_225_600L) / 60L).toInt()

android {
    namespace = "de.myiptv.tv"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.myiptv.tv"
        minSdk = 23
        targetSdk = 34
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: buildMinutes
        versionName = System.getenv("VERSION_NAME") ?: "1.1-lokal"
    }
    signingConfigs {
        // GitHub-Build: derselbe Debug-Schlüssel wie am PC (verschlüsselt in signing/, der Workflow entschlüsselt ihn),
        // damit sich jede neue Version auf allen Geräten als Update installieren lässt – Daten und adb-Rechte bleiben
        val ciStore = System.getenv("SIGNING_STORE_FILE")
        if (ciStore != null) {
            create("ci") {
                storeFile = file(ciStore)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD") ?: "android"
                keyAlias = System.getenv("SIGNING_KEY_ALIAS") ?: "androiddebugkey"
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: "android"
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            // alle Geräte haben ARM-Prozessoren – die FFmpeg-Bibliotheken für x86 (nur Emulator) machten 3 MB aus
            ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
            // am PC ohne GitHub-Schlüssel: der Debug-Schlüssel des PCs (derselbe wie auf den Geräten)
            signingConfig = signingConfigs.findByName("ci") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.media3:media3-exoplayer:1.9.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.9.0")
    implementation("androidx.media3:media3-datasource:1.9.0")
    implementation("androidx.media3:media3-ui:1.9.0")
    // Software-Decoder für DTS, TrueHD u. a., die viele TV-Geräte nicht (oder nur stumm) dekodieren.
    // Die Version muss genau zur Media3-Version oben passen.
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
    implementation("io.coil-kt:coil:2.7.0")
    // Windows-Dateifreigabe (SMB2/3) – Downloads auf dem NAS speichern und von dort abspielen
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.10")
    testImplementation("junit:junit:4.13.2")
}
