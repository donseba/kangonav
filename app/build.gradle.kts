plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// kanGOnav: MapLibre, Valhalla and Ferrostar; no Mapbox.

android {
    namespace = "com.donseba.kangonav"
    compileSdk = 36
    // The NDK only strips debug symbols from the native libraries (MapLibre, Valhalla, Ferrostar);
    // without this exact version they are packaged unstripped, six times as large.
    ndkVersion = "28.2.13676358"

    // The Bellen screen binds the unit's HFP-client service over AIDL (see PhoneController).
    buildFeatures {
        aidl = true
    }

    defaultConfig {
        applicationId = "com.donseba.kangonav"
        // The head unit claims Android 15 but the MT8163 most likely runs 8.1-10, so stay low.
        minSdk = 21
        targetSdk = 34
        versionCode = 23
        versionName = "0.23"
        // Only ARM native code: the head unit (MT8163) and the emulator on Apple silicon are ARM.
        // Dropping x86/x86_64 halves the APK (Mapbox ships big native libraries per ABI).
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    // Two versions of the same app: "standard" installs on any unit; "system" only on firmware
    // signed with Android's public test key, where it can run another app in the map panel (see
    // MapAppPanel) and switch apps off without root (see SystemRights). Switching
    // between them needs an uninstall first.
    flavorDimensions += listOf("brand", "rights")
    productFlavors {
        create("kangonav") {
            dimension = "brand"
            applicationId = "com.donseba.kangonav"
            // The MapLibre map needs Android 8 (MapLibreConnector.supported); the unit runs 9.
            minSdk = 26
        }
        create("standard") {
            dimension = "rights"
            isDefault = true
        }
        create("system") {
            dimension = "rights"
        }
    }

    signingConfigs {
        // Android's public test key (keys/aosp-test, from AOSP). Cheap head units are often signed
        // with it; then this key gives the launcher system rights (see SystemRights). Elsewhere it
        // is just an ordinary key.
        create("aospPlatform") {
            storeFile = rootProject.file("keys/aosp-test/platform.p12")
            storeType = "pkcs12"
            storePassword = "android"
            keyAlias = "platform"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("aospPlatform")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Ferrostar (the MapLibre side's turn-by-turn) uses newer Java library parts.
        isCoreLibraryDesugaringEnabled = true
    }

    lint {
        // Not going to the Play Store, so its target SDK deadline does not apply.
        disable += "ExpiredTargetSdkVersion"
    }
}

dependencies {
    compileOnly(project(":hidden-api-stubs"))
    // The other map engine behind the MapConnector (Settings > Navigatie > Kaartmotor): MapLibre
    // (BSD-2) on a Protomaps PMTiles file, free and offline, for kanGOnav.
    // The OpenGL ES build: the plain android-sdk draws with Vulkan, which the unit's Mali-T720 lacks.
    implementation("org.maplibre.gl:android-sdk-opengl:13.8.0")
    // Turn-by-turn on the MapLibre side (BSD-3): follows a Valhalla route, says when to turn, notices
    // leaving the route. Only its core; the routes come from our server.
    // Without its own dependencies: those (newer AndroidX lifecycle, OkHttp 5, …) would change the
    // whole app and raise its minimum Android. The navigator only needs JNA (its Rust core's bridge).
    implementation("com.stadiamaps.ferrostar:core:0.59.0") { isTransitive = false }
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    // The same Valhalla on the unit itself (MIT), so routes work without a connection too: it reads
    // a route package (a tile tar, see RouteFile) and answers like the server. Without its own
    // dependencies (Moshi, kotlin-reflect and request models): we only use its raw route call
    // (ValhallaBridge) with Ferrostar's request, as for the server.
    implementation("io.github.rallista:valhalla-mobile:0.6.6") { isTransitive = false }
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    // Provides a ViewTreeLifecycleOwner so the Mapbox MapView renders (ShellActivity : ComponentActivity).
    implementation("androidx.activity:activity:1.9.3")
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}
