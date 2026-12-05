plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.sans.patchloader"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.sans.patchloader"
        minSdk = 29
        targetSdk = 34
        versionCode = 3
        versionName = "1.2"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // Dex patching (programmatic dex edit, no smali round-trip on-device).
    // dexlib2 3.0.3 is NOT published as a standalone Maven artifact — it
    // only ships inside the Android SDK cmdline-tools tree (relocated to
    // com.android.tools.smali.dexlib2). So the jar is bundled in app/libs/
    // (copied from the SDK tree, md5-verified) instead of a Maven coordinate.
    // org.smali:dexlib2:2.5.2 on Maven Central is the old org.jf.dexlib2
    // package — NOT API-compatible with this engine. Do not "fix" this to
    // a Maven coordinate without rewriting DexPatch.java.
    implementation(files("libs/smali-dexlib2-3.0.3.jar"))
    // dexlib2's runtime dependencies.
    implementation("com.google.guava:guava:32.1.2-android")
    implementation("com.google.code.findbugs:jsr305:3.0.2")
    // APK signing (V1+V2+V3) with the app's own self-signed key.
    // Self-contained, zero dependencies, on Google Maven.
    implementation("com.android.tools.build:apksig:8.5.2")
}
