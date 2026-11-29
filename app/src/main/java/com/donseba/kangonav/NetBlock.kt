package com.donseba.kangonav

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Process

/**
 * Settings > Inspectie > Netwerk blokkeren: apps the driver cut off from the internet. Their traffic is
 * sent into an empty VPN tunnel ([NetBlockService]) that drops it; every other app keeps its normal
 * connection. A VPN works per app identity, so only apps with one of their own can be chosen: the
 * maker's HCN apps share the system identity with Android and this launcher (switch those off under
 * Opruimen instead).
 */
object NetBlock {
    const val ACTION_STOP = "com.donseba.kangonav.NETBLOCK_STOP"
    private const val KEY_APPS = "apps"

    /** An app that can be blocked: its own identity and the internet permission. */
    data class Candidate(val packageName: String, val label: String, val uid: Int)

    private fun prefs(context: Context) = context.getSharedPreferences("netblock", Context.MODE_PRIVATE)

    fun blocked(context: Context): Set<String> = prefs(context).getStringSet(KEY_APPS, emptySet()).orEmpty()

    fun setBlocked(context: Context, packageName: String, block: Boolean) {
        val now = blocked(context).toMutableSet()
        if (block) now += packageName else now -= packageName
        prefs(context).edit().putStringSet(KEY_APPS, now).apply()
    }

    /** True once Android's one-time VPN consent is given. */
    fun hasConsent(context: Context) = runCatching { VpnService.prepare(context) == null }.getOrDefault(false)

    /** Starts, updates or stops the tunnel to match the list; false while the VPN consent is missing. */
    fun apply(context: Context): Boolean {
        val service = Intent(context, NetBlockService::class.java)
        if (blocked(context).isEmpty()) {
            runCatching { context.startService(service.setAction(ACTION_STOP)) }
            return true
        }
        if (!hasConsent(context)) return false
        return runCatching { context.startService(service) }.isSuccess
    }

    /** The apps the list can hold: an identity of their own and internet access, the maker's first. */
    fun candidates(context: Context): List<Candidate> {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        return pm.getInstalledPackages(PackageManager.GET_PERMISSIONS).mapNotNull { p ->
            val app = p.applicationInfo ?: return@mapNotNull null
            if (app.uid < Process.FIRST_APPLICATION_UID || p.packageName == context.packageName) return@mapNotNull null
            if (p.requestedPermissions?.contains("android.permission.INTERNET") != true) return@mapNotNull null
            if (CORE_PREFIXES.any { p.packageName == it.trimEnd('.') || p.packageName.startsWith(it) }) return@mapNotNull null
            Candidate(p.packageName, pm.getApplicationLabel(app).toString(), app.uid) to (app.flags and ApplicationInfo.FLAG_SYSTEM != 0)
        }.sortedWith(compareBy({ !it.second }, { it.first.label.lowercase() })).map { it.first }
    }

    /** Apps whose blocking breaks something the driver uses. */
    val NEEDED_FOR = mapOf("com.zjinnova.zlink" to R.string.block_zlink_warning)

    private val CORE_PREFIXES = listOf("android.", "com.android.", "com.google.")
}
