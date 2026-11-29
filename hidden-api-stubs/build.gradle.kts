// Compile-time stand-ins for hidden Android classes the launcher uses when it has system rights.
// Only compiled against (compileOnly), never packaged: on the unit the real framework classes run.
plugins {
    id("com.android.library")
}

android {
    namespace = "com.donseba.kangonav.hiddenapistubs"
    compileSdk = 36

    defaultConfig {
        minSdk = 21
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
