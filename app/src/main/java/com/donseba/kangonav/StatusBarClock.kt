package com.donseba.kangonav

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings

/**
 * The clock in Android's status bar, which shows the time a second time next to the clock bar.
 *
 * The launcher cannot simply hide the status bar: Android keeps it on screen whenever a freeform
 * window (the map) is visible. Android's own status bar does honour a list of icons to hide,
 * "clock" among them, in a secure setting. Writing that needs a permission that only adb can grant,
 * once: adb shell pm grant <package> android.permission.WRITE_SECURE_SETTINGS
 */
object StatusBarClock {
    private const val HIDDEN_ICONS = "icon_blacklist"
    private const val CLOCK = "clock"
    const val PERMISSION = "android.permission.WRITE_SECURE_SETTINGS"

    fun isHidden(context: Context) = CLOCK in hiddenIcons(context)

    fun canChange(context: Context) = context.checkCallingOrSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    /** Hides or shows the clock, keeping any other hidden icons as they are. False without permission. */
    fun setHidden(context: Context, hide: Boolean): Boolean = try {
        val icons = hiddenIcons(context) - CLOCK + listOfNotNull(CLOCK.takeIf { hide })
        Settings.Secure.putString(context.contentResolver, HIDDEN_ICONS, icons.joinToString(","))
    } catch (e: SecurityException) {
        false
    }

    private fun hiddenIcons(context: Context) =
        Settings.Secure.getString(context.contentResolver, HIDDEN_ICONS).orEmpty()
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }
}
