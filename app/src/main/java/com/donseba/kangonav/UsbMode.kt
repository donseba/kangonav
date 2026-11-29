package com.donseba.kangonav

import java.io.File

/**
 * The USB port's role on MT8163 HCN units. It is normally "host" (sticks, phones); "device" makes
 * the unit the device side, as ZLINK does for wired CarPlay, so a computer as host can use adb over
 * a cable. The firmware gives the system group this switch (init.mt8163.rc: chown root system).
 * Not kept over a restart.
 */
object UsbMode {
    private val NODE = File("/sys/devices/platform/mt_usb/usb_mode")

    fun exists() = NODE.exists()

    /** "host", "device", or null when it cannot be read. */
    fun current(): String? = runCatching { NODE.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    /** Writes [mode]; returns null when it worked, else what went wrong. */
    fun set(mode: String): String? = try {
        NODE.writeText(mode)
        null
    } catch (e: Exception) {
        e.message ?: e.toString()
    }
}
