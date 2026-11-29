package com.donseba.kangonav

import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Settings > Inspectie: how open this head unit is. Firmware age and signing key, debug access and
 * root, ports reachable over wifi, apps with far-reaching rights, and services of the maker's apps
 * that any app may drive. It only reads (settings, system properties, /proc, the package list); it
 * never tries a weakness out. Blocking: run it off the UI thread.
 */
class Inspection(private val context: Context) {
    enum class Level(val labelRes: Int, val colorRes: Int) {
        RISK(R.string.inspect_level_risk, R.color.risk_high),
        WARN(R.string.inspect_level_warn, R.color.risk_medium),
        INFO(R.string.inspect_level_info, R.color.text_secondary),
        OK(R.string.inspect_level_ok, R.color.ok),
    }

    enum class Group(val titleRes: Int) {
        FIRMWARE(R.string.inspect_group_firmware),
        ACCESS(R.string.inspect_group_access),
        NETWORK(R.string.inspect_group_network),
        APPS(R.string.inspect_group_apps),
        AUDIO(R.string.inspect_group_audio),
    }

    data class Finding(val group: Group, val level: Level, val title: String, val detail: String)

    private val pm = context.packageManager
    private val out = ArrayList<Finding>()
    private var group = Group.FIRMWARE

    fun run(): List<Finding> {
        out.clear()
        group = Group.FIRMWARE
        check(R.string.inspect_patch_title) { patch() }
        check(R.string.inspect_android_title) { android() }
        check(R.string.inspect_key_title) { platformKey() }
        check(R.string.inspect_build_title) { build() }
        check(R.string.inspect_kernel_title) { kernel() }
        check(R.string.inspect_selinux_title) { selinux() }
        group = Group.ACCESS
        check(R.string.inspect_adb_title) { adb() }
        check(R.string.inspect_adbwifi_title) { adbWifi() }
        check(R.string.inspect_root_title) { root() }
        check(R.string.inspect_installers_title) { installers() }
        check(R.string.inspect_admins_title) { admins() }
        check(R.string.inspect_access_title) { accessibility() }
        check(R.string.inspect_listeners_title) { listeners() }
        check(R.string.inspect_certs_title) { certificates() }
        check(R.string.inspect_proxy_title) { proxy() }
        group = Group.NETWORK
        check(R.string.inspect_portal_title) { portal() }
        check(R.string.inspect_dns_title) { dns() }
        check(R.string.inspect_ports_title) { ports() }
        group = Group.APPS
        check(R.string.inspect_exported_title) { exported() }
        check(R.string.inspect_webview_title) { webView() }
        group = Group.AUDIO
        check(R.string.inspect_chip_title) { soundChip() }
        check(R.string.inspect_effects_title) { effects() }
        return out.toList()
    }

    /** One check: its level and detail, or "can't read" when it fails, so the others still run. */
    private fun check(titleRes: Int, block: () -> Pair<Level, String>?) {
        val (level, detail) = try {
            block() ?: return
        } catch (t: Throwable) {
            Level.INFO to s(R.string.inspect_unknown)
        }
        out += Finding(group, level, s(titleRes), detail)
    }

    // --- Firmware ---

    private fun patch(): Pair<Level, String> {
        val text = Build.VERSION.SECURITY_PATCH
        val date = runCatching { SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(text) }.getOrNull()
            ?: return Level.INFO to text
        val shown = DateFormat.getDateInstance(DateFormat.LONG).format(date)
        val months = ((System.currentTimeMillis() - date.time) / MONTH_MS).toInt()
        if (months <= 6) return Level.OK to shown
        val age = if (months >= 24) s(R.string.inspect_age_years, months / 12) else s(R.string.inspect_age_months, months)
        return (if (months >= 24) Level.RISK else Level.WARN) to s(R.string.inspect_patch_old, shown, age)
    }

    private fun android(): Pair<Level, String> {
        val sdk = Build.VERSION.SDK_INT
        val real = RELEASE_BY_API[sdk]
        val claimed = Build.VERSION.RELEASE
        return if (real != null && !real.startsWith(claimed.substringBefore('.'))) {
            Level.WARN to s(R.string.inspect_android_fake, claimed, real, sdk)
        } else {
            Level.OK to s(R.string.inspect_android_ok, real ?: claimed, sdk)
        }
    }

    private fun platformKey(): Pair<Level, String> {
        @Suppress("DEPRECATION")
        val signature = pm.getPackageInfo("android", PackageManager.GET_SIGNATURES).signatures?.firstOrNull()
            ?: return Level.INFO to s(R.string.inspect_unknown)
        val sha = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
        return if (sha == DiagnosticsExport.AOSP_PLATFORM) Level.RISK to s(R.string.inspect_key_test) else Level.OK to s(R.string.inspect_key_ok)
    }

    private fun build(): Pair<Level, String> = when {
        property("ro.debuggable") == "1" -> Level.RISK to s(R.string.inspect_build_debuggable)
        Build.TYPE != "user" || Build.TAGS.contains("test-keys") -> Level.WARN to "${Build.TYPE}, ${Build.TAGS}"
        else -> Level.OK to "${Build.TYPE}, ${Build.TAGS}"
    }

    private fun kernel(): Pair<Level, String>? {
        // /proc/version is closed to apps on some firmware; the VM knows the version too.
        val line = runCatching { File("/proc/version").readText() }.getOrNull()
        val version = line?.let { Regex("Linux version (\\S+)").find(it)?.groupValues?.get(1) }
            ?: System.getProperty("os.version")?.takeIf { it.isNotBlank() } ?: return null
        val (major, minor) = version.split('.', '-').mapNotNull { it.toIntOrNull() }.let { (it.getOrNull(0) ?: 0) to (it.getOrNull(1) ?: 0) }
        // Kernel lines older than 5.10 no longer get security fixes (5.10: until the end of 2026).
        val old = major < 5 || (major == 5 && minor < 10)
        return if (old) Level.WARN to s(R.string.inspect_kernel_old, version) else Level.INFO to "Linux $version"
    }

    private fun selinux(): Pair<Level, String> {
        val enforcing = File("/sys/fs/selinux/enforce").takeIf { it.canRead() }?.readText()?.trim()?.let { it == "1" }
            ?: runCatching {
                Class.forName("android.os.SELinux").getMethod("isSELinuxEnforced").invoke(null) as Boolean
            }.getOrNull()
        return when (enforcing) {
            true -> Level.OK to s(R.string.inspect_selinux_on)
            false -> Level.RISK to s(R.string.inspect_selinux_off)
            null -> Level.INFO to s(R.string.inspect_unknown)
        }
    }

    // --- Toegang ---

    private fun adb(): Pair<Level, String> {
        val on = Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
        return when {
            on && property("ro.adb.secure") == "0" -> Level.RISK to s(R.string.inspect_adb_open)
            on -> Level.WARN to s(R.string.inspect_adb_on)
            else -> Level.OK to s(R.string.inspect_off)
        }
    }

    private fun adbWifi(): Pair<Level, String> {
        val port = listOf("service.adb.tcp.port", "persist.adb.tcp.port")
            .mapNotNull { property(it)?.toIntOrNull() }.firstOrNull { it > 0 }
            ?: listening().firstOrNull { it.port == 5555 && !it.local }?.port
        return if (port != null) Level.RISK to s(R.string.inspect_adbwifi_on, port) else Level.OK to s(R.string.inspect_off)
    }

    private fun root(): Pair<Level, String> {
        Root.makerBackdoor()?.let { return Level.RISK to s(R.string.inspect_root_backdoor, it) }
        val su = SU_PATHS.filter { File(it).exists() }
        if (su.isNotEmpty()) return Level.WARN to s(R.string.inspect_root_su, su.joinToString())
        if (installed("com.topjohnwu.magisk")) return Level.WARN to s(R.string.inspect_root_su, "Magisk")
        return Level.OK to s(R.string.inspect_root_none)
    }

    private fun installers(): Pair<Level, String> {
        val ops = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val allowed = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS).filter { p ->
            val app = p.applicationInfo ?: return@filter false
            app.flags and ApplicationInfo.FLAG_SYSTEM == 0 &&
                p.requestedPermissions?.contains("android.permission.REQUEST_INSTALL_PACKAGES") == true &&
                runCatching {
                    @Suppress("DEPRECATION")
                    ops.checkOpNoThrow("android:request_install_packages", app.uid, p.packageName) == AppOpsManager.MODE_ALLOWED
                }.getOrDefault(false)
        }.map { label(it.packageName) }
        return if (allowed.isEmpty()) Level.OK to s(R.string.inspect_installers_none) else Level.WARN to s(R.string.inspect_installers_some, allowed.joinToString())
    }

    private fun admins(): Pair<Level, String> {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        val admins = dpm.activeAdmins.orEmpty().map { label(it.packageName) }.distinct()
        return if (admins.isEmpty()) Level.OK to s(R.string.inspect_none) else Level.WARN to s(R.string.inspect_admins_some, admins.joinToString())
    }

    private fun accessibility(): Pair<Level, String> {
        val apps = enabledIn(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        return if (apps.isEmpty()) Level.OK to s(R.string.inspect_none) else Level.WARN to s(R.string.inspect_access_some, apps.joinToString())
    }

    private fun listeners(): Pair<Level, String> {
        val apps = enabledIn("enabled_notification_listeners", skip = context.packageName)
        return if (apps.isEmpty()) Level.OK to s(R.string.inspect_none) else Level.INFO to s(R.string.inspect_listeners_some, apps.joinToString())
    }

    private fun certificates(): Pair<Level, String> {
        val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        val added = store.aliases().toList().count { it.startsWith("user:") }
        return if (added == 0) Level.OK to s(R.string.inspect_certs_none) else Level.RISK to s(R.string.inspect_certs_some, added)
    }

    private fun proxy(): Pair<Level, String>? {
        val proxy = Settings.Global.getString(context.contentResolver, Settings.Global.HTTP_PROXY)
            ?.takeIf { it.isNotBlank() && it != ":0" } ?: return null
        return Level.WARN to s(R.string.inspect_proxy_on, proxy)
    }

    // --- Netwerk ---

    private data class Port(val port: Int, val uid: Int, val local: Boolean)

    /** Listening TCP ports, from /proc/net (readable for apps up to Android 9). */
    private fun listening(): List<Port> = listOf("tcp", "tcp6").flatMap { proto ->
        File("/proc/net/$proto").takeIf { it.canRead() }?.readLines()?.drop(1).orEmpty().mapNotNull { line ->
            val f = line.trim().split(Regex("\\s+"))
            if (f.size < 8 || f[3] != "0A") return@mapNotNull null
            val address = f[1].substringBefore(':')
            val port = f[1].substringAfterLast(':').toIntOrNull(16) ?: return@mapNotNull null
            // 127.0.0.1 (as 0100007F, also inside an IPv6 address) or ::1: only reachable from inside.
            val local = address.endsWith("0100007F") || address == "00000000000000000000000001000000"
            Port(port, f[7].toIntOrNull() ?: -1, local)
        }
    }.distinctBy { it.port to it.local }

    private fun ports(): Pair<Level, String> {
        if (!File("/proc/net/tcp").canRead()) return Level.INFO to s(R.string.inspect_unknown)
        val all = listening()
        val open = all.filter { !it.local }.sortedBy { it.port }
        val local = all.count { it.local }
        val localText = s(R.string.inspect_ports_local, local)
        if (open.isEmpty()) return Level.OK to s(R.string.inspect_ports_none) + "\n" + localText
        val list = open.joinToString { "${it.port} (${owner(it.uid)})" }
        val level = if (open.any { it.port == 5555 }) Level.RISK else Level.WARN
        return level to s(R.string.inspect_ports_open, list) + "\n" + localText
    }

    /** Where Android checks that the internet works, each time a network connects. */
    private fun portal(): Pair<Level, String> {
        val foreign = portalHosts(context).firstOrNull { !isGoogle(it) } ?: return Level.OK to s(R.string.inspect_portal_ok)
        val china = foreign.endsWith(".cn") || CHINESE_HOSTS.any { foreign == it || foreign.endsWith(".$it") }
        return Level.WARN to s(if (china) R.string.inspect_portal_china else R.string.inspect_portal_other, foreign)
    }

    /** Which servers look up names for the unit: the network's DNS, flagged when it is a Chinese one. */
    private fun dns(): Pair<Level, String> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val network = cm.activeNetwork ?: return Level.INFO to s(R.string.inspect_dns_offline)
        val servers = cm.getLinkProperties(network)?.dnsServers.orEmpty().mapNotNull { it.hostAddress }
        val chinese = servers.firstOrNull { it in CHINESE_DNS }
        return when {
            chinese != null -> Level.WARN to s(R.string.inspect_dns_china, chinese, CHINESE_DNS.getValue(chinese))
            servers.isEmpty() -> Level.INFO to s(R.string.inspect_unknown)
            else -> Level.OK to s(R.string.inspect_dns_ok, servers.joinToString())
        }
    }

    private fun owner(uid: Int): String = when (uid) {
        0 -> "root"
        1000 -> s(R.string.inspect_system)
        else -> pm.getPackagesForUid(uid)?.firstOrNull()?.let { label(it) } ?: "uid $uid"
    }

    // --- Apps ---

    /**
     * Services and content providers of the maker's own apps (system apps outside Android, Google
     * and MediaTek) that are exported without any permission: any installed app can use them.
     */
    private fun exported(): Pair<Level, String> {
        val open = ArrayList<String>()
        @Suppress("DEPRECATION")
        val flags = PackageManager.GET_SERVICES or PackageManager.GET_PROVIDERS or PackageManager.GET_DISABLED_COMPONENTS
        val makers = pm.getInstalledApplications(0).filter { app ->
            app.flags and ApplicationInfo.FLAG_SYSTEM != 0 && app.packageName != context.packageName &&
                PLATFORM_PREFIXES.none { app.packageName == it.trimEnd('.') || app.packageName.startsWith(it) }
        }
        for (app in makers) {
            val info = runCatching { pm.getPackageInfo(app.packageName, flags) }.getOrNull() ?: continue
            info.services.orEmpty().filter { it.exported && it.permission == null }
                .forEach { open += "${app.packageName.substringAfterLast('.')}/${it.name.substringAfterLast('.')}" }
            info.providers.orEmpty().filter { it.exported && it.readPermission == null && it.writePermission == null }
                .forEach { open += "${app.packageName.substringAfterLast('.')}/${it.name.substringAfterLast('.')}" }
        }
        if (open.isEmpty()) return Level.OK to s(R.string.inspect_exported_none)
        val shown = open.sorted().take(MAX_LISTED).joinToString()
        val more = if (open.size > MAX_LISTED) ", " + s(R.string.inspect_more, open.size - MAX_LISTED) else ""
        return Level.WARN to s(R.string.inspect_exported_some, open.size, shown + more)
    }

    private fun webView(): Pair<Level, String> {
        val pkg = WEBVIEWS.firstOrNull { installed(it) } ?: return Level.INFO to s(R.string.inspect_none)
        @Suppress("DEPRECATION")
        val version = pm.getPackageInfo(pkg, 0).versionName.orEmpty()
        val major = version.substringBefore('.').toIntOrNull() ?: 0
        return if (major in 1 until CURRENT_WEBVIEW - 20) {
            Level.WARN to s(R.string.inspect_webview_old, version)
        } else {
            Level.OK to s(R.string.inspect_webview_ok, version)
        }
    }

    // --- Geluid ---

    private fun soundChip(): Pair<Level, String> {
        val chip = property("ro.hw.dsp.chip") ?: return Level.INFO to s(R.string.inspect_none)
        return Level.INFO to if (SoundSettings.problem == null) s(R.string.inspect_chip_ok, chip) else "$chip (${SoundSettings.problem})"
    }

    private fun effects(): Pair<Level, String> {
        val names = android.media.audiofx.AudioEffect.queryEffects().orEmpty().map { it.name }.distinct().sorted()
        val engine = SoundSettings.equalizerEngine()
        val eq = engine?.let { s(R.string.inspect_eq_engine, it) } ?: s(R.string.inspect_eq_none)
        return Level.INFO to (names.joinToString().ifEmpty { s(R.string.inspect_none) } + "\n" + eq)
    }

    // --- Helpers ---

    /** Apps named in a colon-separated list of components in a secure setting. */
    private fun enabledIn(setting: String, skip: String? = null): List<String> =
        Settings.Secure.getString(context.contentResolver, setting).orEmpty()
            .split(':').filter { it.isNotBlank() }.map { it.substringBefore('/') }
            .filter { it != skip }.distinct().map { label(it) }

    private fun installed(pkg: String) = runCatching { pm.getApplicationInfo(pkg, 0) }.isSuccess

    private fun label(pkg: String): String =
        runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)

    private fun property(name: String): String? = try {
        val get = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        (get.invoke(null, name) as String).takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    private fun s(res: Int, vararg args: Any) = context.getString(res, *args)

    companion object {
        private val PORTAL_KEYS = listOf("captive_portal_http_url", "captive_portal_https_url", "captive_portal_fallback_url")
        private val CHINESE_HOSTS = listOf(
            "miui.com", "xiaomi.com", "xiaomi.net", "baidu.com", "qq.com", "aliyun.com", "huawei.com", "vivo.com", "oppo.com",
            "hcn2000.com", // the maker's own update server
        )

        /** Public DNS resolvers in China; the maker's updaters use AliDNS in this firmware. */
        private val CHINESE_DNS = mapOf(
            "223.5.5.5" to "AliDNS", "223.6.6.6" to "AliDNS", "114.114.114.114" to "114DNS", "114.114.115.115" to "114DNS",
            "119.29.29.29" to "DNSPod (Tencent)", "180.76.76.76" to "Baidu DNS", "1.2.4.8" to "CNNIC", "210.2.4.8" to "CNNIC",
        )
        private val GOOGLE_PORTAL = mapOf(
            "captive_portal_http_url" to "http://connectivitycheck.gstatic.com/generate_204",
            "captive_portal_https_url" to "https://www.google.com/generate_204",
            "captive_portal_fallback_url" to "http://www.google.com/gen_204",
            "captive_portal_other_fallback_urls" to "http://play.googleapis.com/generate_204",
        )

        private fun isGoogle(host: String) = listOf("google.com", "gstatic.com", "googleapis.com").any { host == it || host.endsWith(".$it") }

        /** The hosts Android's internet check goes to, as the firmware set them (empty: Android's own). */
        fun portalHosts(context: Context): List<String> = PORTAL_KEYS.mapNotNull { key ->
            Settings.Global.getString(context.contentResolver, key)?.let { android.net.Uri.parse(it).host }
        }.distinct()

        /** True when the internet check goes to a server other than Google's (Android's default). */
        fun portalElsewhere(context: Context) = portalHosts(context).any { !isGoogle(it) }

        /** Points Android's internet check at Google's addresses; false without the right to. */
        fun usePortalOfGoogle(context: Context): Boolean = runCatching {
            GOOGLE_PORTAL.forEach { (key, url) -> Settings.Global.putString(context.contentResolver, key, url) }
        }.isSuccess

        /** The same, as adb commands for the standard version. */
        val PORTAL_ADB = GOOGLE_PORTAL.entries.joinToString("\n") { (key, url) -> "adb shell settings put global $key $url" }

        /** The real Android version for each API level (some firmware claims a newer one). */
        val RELEASE_BY_API = mapOf(
            21 to "5.0", 22 to "5.1", 23 to "6", 24 to "7.0", 25 to "7.1", 26 to "8.0", 27 to "8.1",
            28 to "9", 29 to "10", 30 to "11", 31 to "12", 32 to "12L", 33 to "13", 34 to "14",
            35 to "15", 36 to "16",
        )

        private const val MONTH_MS = 30.44 * 24 * 3600 * 1000
        private const val MAX_LISTED = 12
        // Chrome/WebView major version current in late 2026; more than 20 behind is over a year old.
        private const val CURRENT_WEBVIEW = 145
        private val SU_PATHS = listOf("/system/xbin/su", "/system/bin/su", "/sbin/su", "/su/bin/su", "/system/sbin/su", "/vendor/bin/su")
        private val WEBVIEWS = listOf("com.google.android.webview", "com.android.webview", "com.android.chrome")
        private val PLATFORM_PREFIXES = listOf("android.", "com.android.", "com.google.", "com.mediatek.", "com.mtk.")
    }
}
