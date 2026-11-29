package com.donseba.kangonav

import android.os.Build

/** Facts about the device the launcher runs on. */
object Device {
    /** The Android emulator (development): no tuner, no GPS feed, so demos stand in for them. */
    val isEmulator: Boolean =
        Build.FINGERPRINT.contains("generic") ||
            Build.FINGERPRINT.contains("vbox") ||
            Build.MODEL.contains("sdk", ignoreCase = true) ||
            Build.MODEL.contains("emulator", ignoreCase = true) ||
            Build.PRODUCT.contains("sdk", ignoreCase = true)
}
