package com.donseba.kangonav

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** How suspicious an app looks. */
enum class Risk(val labelRes: Int) {
    HIGH(R.string.risk_high),
    MEDIUM(R.string.risk_medium),
    NONE(R.string.risk_none),
}

/** One installed app as the security check sees it. */
data class AppCheck(
    val packageName: String,
    val label: String,
    val system: Boolean,
    val enabled: Boolean,
    val risk: Risk,
    /** Why it was flagged, most serious first; empty for an unremarkable app. */
    val reasons: List<String>,
    /** Looks like part of the car functions (CAN bus, MCU, radio, Bluetooth): test after switching off. */
    val carPart: Boolean,
    /** Part of Android itself: switching it off could leave the unit unusable, so it is not offered. */
    val protected: Boolean,
)

data class ScanResult(
    val apps: List<AppCheck>,
    /** Files of malware that lives in the firmware itself (Vo1d), found on this unit. */
    val systemFiles: List<String>,
    val time: Date,
)

/**
 * Looks for spyware and other apps that have no business on an offline car radio: known bad
 * packages first, then what apps are allowed to do. Hidden apps that start with the unit, can go on
 * the internet and can install other apps, listen through the microphone or read text messages are
 * what spyware and the malware on cheap head units looked like in published reports.
 *
 * A normal app cannot switch other apps off. With root this does it directly; without root the
 * screen offers Android's own App-info page, or the adb command for a computer.
 */
class SecurityCheck(private val context: Context) {
    private val pm = context.packageManager

    /** Takes a second or two: call off the main thread. */
    fun scan(): ScanResult {
        val withIcon = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .mapTo(HashSet()) { it.activityInfo.packageName }
        val signals = Signals(
            withIcon = withIcon,
            accessibility = enabledIn(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            listeners = enabledIn("enabled_notification_listeners"),
            admins = (context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager)
                .activeAdmins.orEmpty().mapTo(HashSet()) { it.packageName },
        )
        @Suppress("DEPRECATION")
        val packages = pm.getInstalledPackages(PackageManager.GET_PERMISSIONS or PackageManager.GET_DISABLED_COMPONENTS)
        val apps = packages
            .filter { it.packageName != context.packageName }
            .map { check(it, signals) }
            .sortedWith(compareBy({ it.risk.ordinal }, { it.label.lowercase() }))
        return ScanResult(apps, VO1D_FILES.filter { File(it).exists() }, Date())
    }

    /** Switches [packageName] off or back on. Blocks (root may ask first): call off the main thread. */
    fun setEnabled(packageName: String, enabled: Boolean): Boolean {
        if (!PACKAGE_NAME.matches(packageName)) return false
        if (hasSwitchRight(context)) {
            // The same as "pm disable-user": off for this user, back with "pm enable".
            val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
            runCatching { pm.setApplicationEnabledSetting(packageName, state, 0) }
        } else {
            val command = if (enabled) "pm enable --user 0 $packageName" else "pm disable-user --user 0 $packageName"
            Root.run(command)
        }
        return isEnabled(packageName) == enabled
    }

    /**
     * Writes the findings with ready-made adb commands to the launcher's folder on the unit, where
     * `adb pull` can fetch it. Returns the file, or null if the storage is not there.
     */
    fun writeReport(result: ScanResult): File? = try {
        val dir = context.getExternalFilesDir(null)
        dir?.let { File(it, REPORT_NAME) }?.apply { writeText(report(result)) }
    } catch (e: Exception) {
        null
    }

    private fun report(result: ScanResult) = buildString {
        val time = SimpleDateFormat("d MMMM yyyy HH:mm", Locale.getDefault()).format(result.time)
        appendLine("Kangoo Launcher, controle van de apps, $time")
        appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine()
        appendLine("Vo1d-bestanden in het systeem: " + result.systemFiles.ifEmpty { listOf("geen") }.joinToString())
        appendLine("Root-achterdeur van de maker (su met vast wachtwoord): " + (Root.makerBackdoor() ?: "geen"))
        for (risk in listOf(Risk.HIGH, Risk.MEDIUM)) {
            appendLine()
            appendLine(context.getString(risk.labelRes).uppercase())
            val list = result.apps.filter { it.risk == risk }
            if (list.isEmpty()) appendLine("geen")
            list.forEach { app ->
                val state = listOfNotNull("systeem".takeIf { app.system }, "staat uit".takeIf { !app.enabled })
                appendLine("${app.packageName} (${app.label})" + state.joinToString(", ", " [", "]").takeIf { state.isNotEmpty() }.orEmpty())
                app.reasons.forEach { appendLine("  - $it") }
                if (!app.protected) appendLine("  " + adbCommand(app.packageName, enable = !app.enabled))
            }
        }
    }

    private fun isEnabled(packageName: String) = try {
        @Suppress("DEPRECATION")
        pm.getApplicationInfo(packageName, PackageManager.GET_DISABLED_COMPONENTS).enabled
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private class Signals(
        val withIcon: Set<String>,
        val accessibility: Set<String>,
        val listeners: Set<String>,
        val admins: Set<String>,
    )

    private fun check(info: PackageInfo, signals: Signals): AppCheck {
        val pkg = info.packageName
        val app: ApplicationInfo? = info.applicationInfo
        val core = isCore(pkg)
        val hidden = pkg !in signals.withIcon
        val requested = info.requestedPermissions.orEmpty()
        val flags = info.requestedPermissionsFlags
        fun asks(permission: String) = permission in requested
        fun granted(vararg permissions: String) = permissions.any { permission ->
            val i = requested.indexOf(permission)
            i >= 0 && flags != null && flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
        }
        val internet = asks(INTERNET)
        val boots = asks(BOOT)

        // Strong reasons make an app "suspicious", the others "worth a look".
        val strong = mutableListOf<String>()
        val weak = mutableListOf<String>()
        fun flag(isStrong: Boolean, reason: Int) {
            (if (isStrong) strong else weak) += context.getString(reason)
        }

        val known = known(pkg)
        known?.let { flag(it.strong, it.reason) }
        if (pkg in signals.accessibility) flag(hidden && internet, R.string.reason_accessibility)
        if (!core && pkg in signals.admins) flag(false, R.string.reason_admin)
        if (!core && pkg in signals.listeners) flag(false, R.string.reason_listener)
        if (known == null && internet && UPDATER.containsMatchIn(pkg)) flag(false, R.string.reason_updater)
        if (!core && internet) {
            // Installing from the internet on its own: with the system's install right that is enough
            // (a silent app pusher); merely asking for it only counts for hidden apps that start at boot.
            if (granted(INSTALL) || asks(REQUEST_INSTALL)) flag(granted(INSTALL) || (hidden && boots), R.string.reason_installs)
            if (granted(*SMS)) flag(hidden, R.string.reason_sms)
            if (hidden) {
                if (granted(MICROPHONE)) flag(true, R.string.reason_microphone)
                if (granted(*CONTACTS)) flag(false, R.string.reason_contacts)
                if (granted(*LOCATION)) flag(false, R.string.reason_location)
                if (granted(PHONE_ID)) flag(false, R.string.reason_phone_id)
                if (boots) flag(false, R.string.reason_hidden_background)
            }
        }

        return AppCheck(
            packageName = pkg,
            label = app?.loadLabel(pm)?.toString() ?: pkg,
            system = app != null && app.flags and ApplicationInfo.FLAG_SYSTEM != 0,
            enabled = app?.enabled != false,
            risk = when {
                strong.isNotEmpty() -> Risk.HIGH
                weak.isNotEmpty() -> Risk.MEDIUM
                else -> Risk.NONE
            },
            reasons = strong + weak,
            carPart = CAR_PART.containsMatchIn(pkg.lowercase()),
            protected = pkg in PROTECTED || pkg.startsWith("com.android.providers."),
        )
    }

    /** Packages of services switched on in a secure setting such as the accessibility services. */
    private fun enabledIn(setting: String): Set<String> =
        Settings.Secure.getString(context.contentResolver, setting).orEmpty()
            .split(':').filter { it.isNotBlank() }
            .mapTo(HashSet()) { it.substringBefore('/') }

    /** What the lists below say about [pkg], if anything. */
    private fun known(pkg: String): Known? =
        KNOWN[pkg] ?: SEEN_IN_FIRMWARE[pkg] ?: KNOWN_FAMILIES.entries.firstOrNull { (prefix, _) ->
            pkg == prefix || pkg.startsWith("$prefix.")
        }?.value

    /** Android's own parts and Google's, which the permission rules would flag by the dozen. */
    private fun isCore(pkg: String) =
        pkg == "android" || pkg.startsWith("com.android.") || pkg.startsWith("com.google.android.") ||
            pkg.startsWith("com.mediatek.")

    private class Known(val strong: Boolean, val reason: Int)

    companion object {
        private const val SWITCH_APPS = "android.permission.CHANGE_COMPONENT_ENABLED_STATE"

        /** May switch other apps off: with system rights (signed with the firmware key) or root. */
        fun canSwitchApps(context: Context) = hasSwitchRight(context) || Root.available()

        private fun hasSwitchRight(context: Context) =
            context.checkCallingOrSelfPermission(SWITCH_APPS) == PackageManager.PERMISSION_GRANTED

        /** The report, in the launcher's own folder: /sdcard/Android/data/<package>/files. */
        const val REPORT_NAME = "apps-controle.txt"

        fun adbCommand(packageName: String, enable: Boolean) =
            if (enable) "adb shell pm enable $packageName" else "adb shell pm disable-user --user 0 $packageName"

        private const val INTERNET = "android.permission.INTERNET"
        private const val BOOT = "android.permission.RECEIVE_BOOT_COMPLETED"
        private const val INSTALL = "android.permission.INSTALL_PACKAGES"
        private const val REQUEST_INSTALL = "android.permission.REQUEST_INSTALL_PACKAGES"
        private const val MICROPHONE = "android.permission.RECORD_AUDIO"
        private const val PHONE_ID = "android.permission.READ_PHONE_STATE"
        private val SMS = arrayOf("android.permission.READ_SMS", "android.permission.RECEIVE_SMS", "android.permission.SEND_SMS")
        private val CONTACTS = arrayOf("android.permission.READ_CONTACTS", "android.permission.READ_CALL_LOG")
        private val LOCATION = arrayOf("android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION")

        /**
         * Package names from published research; only what the sources name, nothing guessed.
         * - Adups FOTA: Kryptowire, Black Hat 2017; Malwarebytes 2016. Sent SMS, contacts and call
         *   logs to servers in China.
         * - com.tw.jar1 (JarService) and com.abc.nexus: Kaspersky Securelist 2026, malware on head
         *   units (DoFun firmware) and TV boxes. com.tw.core (TWCore) is a genuine head unit updater
         *   that installed that malware, so it is only "worth a look".
         */
        private val KNOWN = mapOf(
            "com.adups.fota" to Known(true, R.string.known_adups),
            "com.adups.fota.sysoper" to Known(true, R.string.known_adups),
            "com.tw.jar1" to Known(true, R.string.known_jarservice),
            "com.abc.nexus" to Known(true, R.string.known_nexus),
            "com.tw.core" to Known(false, R.string.known_twcore),
        )

        /**
         * Seen in this unit's own firmware (static analysis): what the app
         * does there, not a published incident. The maker's auto-updater may also serve the CAN and
         * MCU firmware, so it is only "worth a look".
         */
        private val SEEN_IN_FIRMWARE = mapOf(
            "com.baidu.map.location" to Known(true, R.string.known_baidu),
            "com.abfota.systemUpdate" to Known(true, R.string.known_abfota),
            "com.hcn.appupdate" to Known(true, R.string.known_hcn_push),
            "com.hcn.autoupdate" to Known(false, R.string.known_hcn_push),
        )

        /** Whole families by package prefix, whose app names differ per firmware. */
        private val KNOWN_FAMILIES = mapOf(
            // TXZNET voice assistant / telematics: the firmware hides its log tags; not in this image.
            "com.txznet" to Known(false, R.string.known_txz),
            // The voice and navigation stack this board's firmware family uses through com.hcn.firstmate
            // (iFlytek speech, AMap navigation); not in this unit's image, but pushed in later ones.
            "com.iflytek" to Known(false, R.string.known_iflytek),
            "com.autonavi" to Known(false, R.string.known_amap),
        )

        /** Android.Vo1d on TV boxes (Dr.Web, 2024): lives in the system partition, not in an app. */
        private val VO1D_FILES = listOf("/system/xbin/vo1d", "/system/xbin/wd", "/system/bin/debuggerd_real")

        /** Firmware updaters ("FOTA"), the way such malware gets on and updates itself. */
        private val UPDATER = Regex(
            "fota|adups|(^|[._])(ota|gota|otaupdate|systemupdate|appupdate|autoupdate|update|updater|upgrade)([._]|$)",
            RegexOption.IGNORE_CASE,
        )

        /** Names that suggest the car functions: CAN bus, MCU, radio, Bluetooth, camera. */
        private val CAR_PART = Regex(
            "canbus|canbox|(^|[._])(can|mcu|radio|fm|bt|bluetooth|car|carservice|syu|microntek|fyt|ms|steer|avin|camera|hcamera|reverse|backcar|firstmate|swc|autocan|autoradio|autosource|autoeq)([._]|$)",
        )

        /** Never offered for switching off: the unit would stop working. */
        private val PROTECTED = setOf(
            "android",
            "com.android.systemui",
            "com.android.settings",
            "com.android.phone",
            "com.android.bluetooth",
            "com.android.shell",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.launcher3", // the unit's own home screen, the way back if this launcher fails
            // HCN head units (tb8163p3_bsp, AJ002-OB): camera, MCU, sound, radio, calls, steering wheel, CAN.
            "com.auto.hcamera", // reverse camera (BackCarActivity) and video in
            "com.hcn.firstmate",
            "com.hcn.mediaservice",
            "com.hcn.bluetoothservice",
            "com.autochips.bluetooth",
            "com.hcn.autosetting",
            "com.hcn.autoradio",
            "com.hcn.autosource",
            "com.hcn.audioinputsource",
            "com.hcn.autoeq",
            "com.hcn.swc",
            "com.hcn.autocan",
        )

        private val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
    }
}

/**
 * Root (su), which many head units ship with. Some makers (Junsun and its kin) ship their own su that
 * wants a fixed, publicly known password as its argument: root for this launcher without flashing,
 * but also for any other app that knows it.
 */
object Root {
    private val SU = listOf("/system/xbin/su", "/system/bin/su", "/sbin/su", "/su/bin/su", "/system/sbin/su", "/vendor/bin/su", "/debug_ramdisk/su")
    private val MAKER_SU = listOf("/system/xbin/ffsu", "/system/bin/ffsu")
    private const val MAKER_PASSWORD = "@#zxcvbnmasdfghjklqwertyuiop1234567890,."
    private const val TIMEOUT_MS = 60_000L // a root manager may ask first

    fun available() = SU.any { File(it).exists() } || makerBackdoor() != null

    /** The maker's password-protected su, if this firmware has one. */
    fun makerBackdoor(): String? = MAKER_SU.firstOrNull { File(it).exists() }

    /** Runs [command] as root. Blocks, also while a root manager asks for permission. */
    fun run(command: String): Boolean = output(command) != null

    /** What [command] prints as root, or null when root is refused or the command fails. */
    fun output(command: String): String? {
        val shells = buildList {
            makerBackdoor()?.let { add(listOf(it, MAKER_PASSWORD)) }
            if (SU.any { File(it).exists() }) {
                add(listOf("su"))
                add(listOf("su", MAKER_PASSWORD))
            }
        }
        for (shell in shells) {
            val result = exec(shell, command) ?: continue
            return result
        }
        return null
    }

    // The first line is `id -u`, so a shell that is not root (or a su that ignored us) never counts.
    private fun exec(shell: List<String>, command: String): String? = try {
        val process = ProcessBuilder(shell).redirectErrorStream(true).start()
        val watchdog = Thread {
            try {
                Thread.sleep(TIMEOUT_MS)
                process.destroy()
            } catch (e: InterruptedException) {
                // Finished in time.
            }
        }.apply { isDaemon = true; start() }
        process.outputStream.bufferedWriter().use { it.write("id -u\n$command\nexit\n") }
        val text = process.inputStream.bufferedReader().use { it.readText() }
        watchdog.interrupt()
        val ok = process.waitFor() == 0 && text.lineSequence().firstOrNull()?.trim() == "0"
        if (ok) text.substringAfter('\n') else null
    } catch (e: Exception) {
        null
    }
}
