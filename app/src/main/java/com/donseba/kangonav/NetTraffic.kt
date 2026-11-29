package com.donseba.kangonav

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock

/**
 * Settings > Inspectie: how much each app has sent and received since the unit started, to see who
 * "phones home". The system version reads Android's counters for every app (TrafficStats, allowed
 * for the system identity); elsewhere Android's network statistics, if usage access is granted.
 * Apps that share the system identity (Android, the maker's HCN apps and this launcher) count as one.
 */
object NetTraffic {
    data class Usage(val uid: Int, val label: String, val packages: List<String>, val sent: Long, val received: Long) {
        val total get() = sent + received
    }

    /** Per app, most traffic first; null when this app may not see other apps' traffic. Blocking. */
    fun read(context: Context): List<Usage>? {
        val pm = context.packageManager
        val byUid = pm.getInstalledApplications(0).groupBy { it.uid }
        val uids = (byUid.keys + listOf(0, Process.SYSTEM_UID)).distinct()
        val counts = fromTrafficStats(uids) ?: fromNetworkStats(context) ?: return null
        return counts.filter { (_, c) -> c.first + c.second > 0 }.map { (uid, c) ->
            val packages = byUid[uid].orEmpty().map { it.packageName }.sorted()
            val label = when (uid) {
                0 -> context.getString(R.string.inspect_traffic_root)
                Process.SYSTEM_UID -> context.getString(R.string.inspect_traffic_system)
                UID_REMOVED -> context.getString(R.string.inspect_traffic_removed)
                UID_TETHERING -> context.getString(R.string.inspect_traffic_tethering)
                else -> byUid[uid]?.joinToString { pm.getApplicationLabel(it).toString() }
                    ?: SYSTEM_SERVICES[uid]?.let { "Android: $it" } ?: "uid $uid"
            }
            Usage(uid, label, packages, c.first, c.second)
        }.sortedByDescending { it.total }
    }

    // Android's own counters for apps that were uninstalled since, and for a hotspot.
    private const val UID_REMOVED = -4
    private const val UID_TETHERING = -5

    // Android's built-in services that have an identity of their own (no app behind them).
    private val SYSTEM_SERVICES = mapOf(
        1001 to "telephony", 1002 to "Bluetooth", 1010 to "Wi-Fi", 1013 to "media", 1019 to "DRM",
        1020 to "mDNS", 1021 to "GPS", 1041 to "audio", 1051 to "DNS", 1052 to "DNS (hotspot)",
        1066 to "statsd", 2000 to "adb shell",
    )

    // Since the unit started; other apps' counters only for the system identity.
    private fun fromTrafficStats(uids: List<Int>): Map<Int, Pair<Long, Long>>? {
        val probe = TrafficStats.getUidRxBytes(if (Process.myUid() == Process.SYSTEM_UID) 0 else Process.SYSTEM_UID)
        if (probe == TrafficStats.UNSUPPORTED.toLong()) return null
        return uids.associateWith { uid ->
            TrafficStats.getUidTxBytes(uid).coerceAtLeast(0) to TrafficStats.getUidRxBytes(uid).coerceAtLeast(0)
        }
    }

    // Android's statistics (wifi and mobile) since the unit started; needs usage access.
    private fun fromNetworkStats(context: Context): Map<Int, Pair<Long, Long>>? = runCatching {
        val manager = context.getSystemService(Context.NETWORK_STATS_SERVICE) as NetworkStatsManager
        val end = System.currentTimeMillis()
        val start = end - SystemClock.elapsedRealtime()
        val totals = HashMap<Int, Pair<Long, Long>>()
        for (type in listOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE)) {
            val stats = runCatching { manager.querySummary(type, null, start, end) }.getOrNull() ?: continue
            val bucket = NetworkStats.Bucket()
            while (stats.hasNextBucket()) {
                stats.getNextBucket(bucket)
                val (tx, rx) = totals[bucket.uid] ?: (0L to 0L)
                totals[bucket.uid] = (tx + bucket.txBytes) to (rx + bucket.rxBytes)
            }
            stats.close()
        }
        // Only our own line means Android gave no access to the others.
        totals.takeIf { map -> map.keys.any { it != Process.myUid() } }
    }.getOrNull()
}
