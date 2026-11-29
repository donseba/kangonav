# Release shrinking (R8) for Kangoo Launcher.

# androidx.startup creates every Initializer listed in the manifest (Mapbox's among them) by
# reflection through its no-arg constructor; R8's full mode drops constructors nobody calls directly.
-keep class * implements androidx.startup.Initializer { <init>(); }

# Room (used by WorkManager inside the Mapbox SDKs) creates its generated database class
# (e.g. WorkDatabase_Impl) by reflection, so its no-arg constructor must survive too.
-keep class * extends androidx.room.RoomDatabase { <init>(); }

# Ferrostar (MapLibre side's turn-by-turn) without its own dependencies (app/build.gradle.kts): only
# its navigator core and location helpers are used; the parts that need OkHttp, coroutines,
# lifecycle-viewmodel or kotlinx-serialization are never loaded.
-dontwarn com.stadiamaps.ferrostar.**
-dontwarn okhttp3.**
-dontwarn kotlinx.coroutines.**
-dontwarn kotlinx.datetime.**
-dontwarn kotlinx.serialization.**
# The Rust core is reached through JNA, which looks up the generated bindings by reflection.
-keep class uniffi.ferrostar.** { *; }
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.Structure { *; }

# Valhalla on the unit (valhalla-mobile, without its own dependencies, app/build.gradle.kts): only
# its raw route call is used (ValhallaBridge); the parts that need Moshi or its generated request
# and response models are never loaded. The native methods' names stay by AGP's default rules.
-dontwarn com.squareup.moshi.**
-dontwarn com.valhalla.api.models.**
-dontwarn com.valhalla.config.models.**
-dontwarn com.osrm.api.models.**
-keep class com.valhalla.valhalla.ValhallaKotlin { *; }
