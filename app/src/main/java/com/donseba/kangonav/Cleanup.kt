package com.donseba.kangonav

import android.content.Context
import android.content.pm.PackageManager

/**
 * Apps that have no business on an offline car radio: streaming, Google, spyware-ish updaters,
 * factory test tools, unused themes. Switching off (not uninstalling) frees memory and is undone
 * with one tap. The reverse camera and the unit's own core apps are in [SecurityCheck]'s protected
 * list and never appear here.
 */
object Cleanup {
    class Item(val packageName: String, val label: String, val reasonRes: Int, val suggested: Boolean, val enabled: Boolean)

    private val SUGGESTED = linkedMapOf(
        // Streaming and navigation the driver gets from the phone (Android Auto) or Organic Maps.
        "com.google.android.youtube" to R.string.cleanup_why_unused,
        "com.spotify.music" to R.string.cleanup_why_unused,
        "com.sygic.aura" to R.string.cleanup_why_unused,
        "com.google.android.apps.maps" to R.string.cleanup_why_unused,
        "com.google.android.apps.pdfviewer" to R.string.cleanup_why_unused,
        "com.chartcross.gpstest" to R.string.cleanup_why_test,
        "com.mediatek.ygps" to R.string.cleanup_why_test,
        // Google: Android Auto runs on the phone; ZLINK, Organic Maps and Musicolet do without.
        "com.android.vending" to R.string.cleanup_why_google,
        "com.google.android.gms" to R.string.cleanup_why_google,
        "com.google.android.gsf" to R.string.cleanup_why_google,
        "com.google.android.gms.policy_sidecar_aps" to R.string.cleanup_why_google,
        "com.google.android.backuptransport" to R.string.cleanup_why_google,
        "com.google.android.configupdater" to R.string.cleanup_why_google,
        "com.google.android.onetimeinitializer" to R.string.cleanup_why_google,
        "com.google.android.apps.restore" to R.string.cleanup_why_google,
        "com.google.android.feedback" to R.string.cleanup_why_google,
        "com.google.android.verifier" to R.string.cleanup_why_google,
        // Phone home or install by themselves.
        "com.adups.fota" to R.string.cleanup_why_adups,
        "com.adups.fota.sysoper" to R.string.cleanup_why_adups,
        "com.abfota.systemUpdate" to R.string.cleanup_why_ota,
        // The maker's own app pusher (hcn2000.com): system identity, so only switching off stops it.
        "com.hcn.appupdate" to R.string.cleanup_why_hcnpush,
        "com.hcn.autoupdate" to R.string.cleanup_why_hcnpush,
        "com.baidu.map.location" to R.string.cleanup_why_baidu,
        "com.hcn.log" to R.string.cleanup_why_log,
        "com.mediatek.mtklogger" to R.string.cleanup_why_log,
        // Factory and demo leftovers.
        "com.hcn.changedapp" to R.string.cleanup_why_factory,
        "com.hcn.autouserguide" to R.string.cleanup_why_unused,
        "com.hcn.autobarcode" to R.string.cleanup_why_unused,
        "com.hcn.gallery" to R.string.cleanup_why_unused,
        "com.android.galaxy4" to R.string.cleanup_why_wallpaper,
        "com.android.wallpaper.holospiral" to R.string.cleanup_why_wallpaper,
        "com.android.wallpaper.livepicker" to R.string.cleanup_why_wallpaper,
        // Closes apps in the background, music and map included.
        "com.mediatek.duraspeed" to R.string.cleanup_why_duraspeed,
    )

    private val CHOICE = linkedMapOf(
        "com.android.chrome" to R.string.cleanup_why_chrome,
        "com.syt.tmps" to R.string.cleanup_why_tpms,
        "com.ankai.cardvr" to R.string.cleanup_why_dvr,
        "com.hcn.AutoMediaPlayer" to R.string.cleanup_why_music,
    )

    private const val THEME_PREFIX = "com.hcn.auto.theme."

    /** What is installed of both lists, plus the HCN launcher themes that are not in use. */
    fun items(context: Context): List<Item> {
        val pm = context.packageManager
        fun item(pkg: String, reason: Int, suggested: Boolean): Item? = try {
            val info = pm.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS)
            Item(pkg, info.loadLabel(pm).toString(), reason, suggested, info.enabled)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
        val themes = unusedThemes(context).map { it to R.string.cleanup_why_theme }
        return (SUGGESTED.entries.map { it.key to it.value } + themes).mapNotNull { (p, r) -> item(p, r, true) } +
            CHOICE.mapNotNull { (p, r) -> item(p, r, false) }
    }

    // The theme in use is in a property; when it cannot be read no theme is touched.
    private fun unusedThemes(context: Context): List<String> {
        val inUse = listOf("persist.sys.launcher.theme.pkg", "persist.sys.launcher.skin.pkg").mapNotNull(::property).toSet()
        if (inUse.isEmpty()) return emptyList()
        return context.packageManager.getInstalledApplications(PackageManager.MATCH_DISABLED_COMPONENTS)
            .map { it.packageName }
            .filter { it.startsWith(THEME_PREFIX) && it !in inUse }
            .sorted()
    }

    private fun property(name: String): String? = try {
        val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        (get.invoke(null, name) as String).takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    // What this screen switched off, so "everything back" leaves the maker's own choices alone.
    private fun prefs(context: Context) = context.getSharedPreferences("cleanup", Context.MODE_PRIVATE)

    fun switchedOff(context: Context): Set<String> = prefs(context).getStringSet(KEY_OFF, emptySet()).orEmpty()

    /** Switches [off] off and [on] back on. Blocks; returns the apps where it did not work. */
    fun apply(context: Context, off: Collection<String>, on: Collection<String>): List<String> {
        val check = SecurityCheck(context)
        val failed = mutableListOf<String>()
        val mine = switchedOff(context).toMutableSet()
        for (pkg in off) if (check.setEnabled(pkg, false)) mine += pkg else failed += pkg
        for (pkg in on) if (check.setEnabled(pkg, true)) mine -= pkg else failed += pkg
        prefs(context).edit().putStringSet(KEY_OFF, mine).apply()
        return failed
    }

    private const val KEY_OFF = "off"
}
