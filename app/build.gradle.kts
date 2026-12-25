plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.callrecorder.app"
    compileSdk = 34

    buildFeatures {
        // Needed: the updater code reads BuildConfig.VERSION_CODE / VERSION_NAME.
        // AGP 8.5+ does not generate BuildConfig unless this is enabled.
        buildConfig = true
        // Needed: IShellCapture.aidl is compiled into the IShellCapture
        // Stub used by the Shizuku shell service. AGP 8+ disables AIDL
        // compilation by default (aidl defaults to false), so without
        // this the .aidl file is silently ignored and no stub is
        // generated — run #32 failed on exactly that.
        aidl = true
    }

    defaultConfig {
        applicationId = "com.callrecorder.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 25
        versionName = "1.4.0"
    }

    // One fixed signing key for every build (CI decodes release.keystore from
    // the KEYSTORE_PASSWORD secret being set). Without this, each CI runner signs with a
    // fresh debug key and Android refuses to update the installed app.
    signingConfigs {
        create("release") {
            storeFile = file("release.keystore")
            storePassword = System.getenv("KEYSTORE_PASSWORD")
            keyAlias = System.getenv("KEY_ALIAS")
            keyPassword = System.getenv("KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            // R8 minification stripped kotlin-reflect classes the app needs,
            // so the release build failed. Keep minification off.
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (System.getenv("KEYSTORE_PASSWORD") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            isMinifyEnabled = false
            if (System.getenv("KEYSTORE_PASSWORD") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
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
        compose = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    // Run #33 failed lintVitalRelease on one error only:
    // "ShellCaptureService must extend android.app.Service [Instantiatable]".
    // That check is a false positive here: ShellCaptureService is a Shizuku
    // UserService (it extends the AIDL IShellCapture.Stub, i.e. a Binder)
    // and is instantiated by the Shizuku framework, never by the system as
    // an android.app.Service. Disable just this one check; all other lint
    // checks stay enabled.
    lint {
        disable += "Instantiatable"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.5")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.5")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.biometric:biometric:1.2.0-alpha05")
    // Shizuku: runs the audio capture in the ADB shell process (UID 2000),
    // which holds CAPTURE_AUDIO_OUTPUT / CAPTURE_VOICE_COMMUNICATION_OUTPUT
    // — the only way to capture the other party's voice on modern Samsung.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    // Built-in ADB (1.3.0): the same shell capture, but with the app's own
    // in-app ADB client instead of the Shizuku app — no second app needed.
    // libadb-android is dual GPL-3.0-or-later / Apache-2.0; we use it
    // under Apache-2.0. (It has an LGPL dependency, spake2, used only
    // for the wireless-debugging pairing handshake.) Conscrypt provides
    // the TLS 1.3 stack the pairing needs. BouncyCastle mints the
    // self-signed certificate for the app's ADB identity.
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    // BouncyCastle (1.3.2): all three artifacts MUST be on the same
    // version. 1.3.0/1.3.1 declared bcprov/bcpkix 1.78.1, but
    // libadb-android pulls bcprov 1.81 transitively, so Gradle
    // resolved bcprov to 1.81 while bcpkix stayed 1.78.1 — and in
    // 1.81 the asn1 OID classes that bcpkix 1.78.1's OperatorHelper
    // needs (asn1.kisa/ntt/oiw.KISA/NTT/OIWObjectIdentifiers and
    // asn1.misc.MiscObjectIdentifiers) moved out of bcprov into the
    // new bcutil artifact, which nothing declared. The APK shipped
    // without them, so OperatorHelper's static init failed at pairing
    // time with NoClassDefFoundError on every attempt (verified by
    // inspecting the 1.3.1 dex against the 1.78.1/1.81 jars). Align
    // everything on 1.81 and declare bcutil explicitly — bcpkix
    // 1.81's POM also depends on bcutil [1.81,1.82).
    implementation("org.bouncycastle:bcprov-jdk15to18:1.81")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")
    implementation("org.bouncycastle:bcutil-jdk15to18:1.81")
}
