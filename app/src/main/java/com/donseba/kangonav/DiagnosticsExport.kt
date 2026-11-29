package com.donseba.kangonav

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Everything that would otherwise take adb, in one zip for a USB stick: the system properties, all
 * apps with their components and signatures, open ports, init scripts, the USB hardware, and copies
 * of the maker's own apps and the framework (radio, MCU, CAN bus, ZLINK) to take apart on a computer.
 * Only reads; nothing on the unit changes.
 */
class DiagnosticsExport(private val context: Context) {
    private val pm = context.packageManager
    private val errors = StringBuilder()
    private val names = HashSet<String>()
    private lateinit var zip: ZipOutputStream
    private var written = 0L

    /** Writes the zip to [out]. [progress] gets a short Dutch line per step. Returns the bytes copied. */
    fun write(out: OutputStream, full: Boolean, progress: (String) -> Unit): Long {
        zip = ZipOutputStream(out.buffered(1 shl 16)).apply { setLevel(1) }
        zip.use {
            step(progress, "Systeem en instellingen") { system() }
            step(progress, "Apps en handtekeningen") { packages() }
            step(progress, "Open poorten") { ports() }
            step(progress, "Opstartscripts en hardware") { initAndHardware() }
            step(progress, "Logboek en diensten") { dumps() }
            val makers = if (full) makerApps() else emptyList()
            makers.forEachIndexed { i, app ->
                step(progress, "App ${i + 1} van ${makers.size}: ${app.loadLabel(pm)}") { copyApp(app) }
            }
            if (full) step(progress, "Framework") { framework() }
            text("fouten.txt", errors.toString().ifEmpty { "geen\n" })
        }
        return written
    }

    private fun step(progress: (String) -> Unit, label: String, block: () -> Unit) {
        progress(label)
        try {
            block()
        } catch (e: Throwable) {
            errors.appendLine("$label: $e")
        }
    }

    // --- Parts ---

    private fun system() {
        val platform = signatureOf("android")
        text(
            "rapport.txt",
            buildString {
                appendLine("Kangoo Launcher, gegevens van de unit, ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date())}")
                appendLine()
                appendLine("Model: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}, ${Build.BOARD}, ${Build.HARDWARE})")
                appendLine("Android: ${Build.VERSION.RELEASE} volgens de unit, API ${Build.VERSION.SDK_INT}")
                appendLine("Beveiligingspatch: ${Build.VERSION.SECURITY_PATCH}")
                appendLine("Firmware: ${Build.DISPLAY}")
                appendLine("Fingerprint: ${Build.FINGERPRINT}")
                appendLine("Type: ${Build.TYPE}, tags: ${Build.TAGS}")
                appendLine("SELinux afdwingen: ${read("/sys/fs/selinux/enforce")?.trim() ?: "onbekend (niet leesbaar)"}")
                appendLine("Platformsleutel (pakket android), SHA-256: $platform")
                appendLine("  is de openbare AOSP-testsleutel: ${platform == AOSP_PLATFORM}")
                appendLine("Deze app: uid ${Process.myUid()}, systeem-uid: ${Process.myUid() == Process.SYSTEM_UID}")
                appendLine("Root (su gevonden): ${Root.available()}, su van de maker: ${Root.makerBackdoor() ?: "geen"}")
                appendLine("Rechten: DUMP ${granted(Manifest.permission.DUMP)}, READ_LOGS ${granted(Manifest.permission.READ_LOGS)}, " +
                    "WRITE_SECURE_SETTINGS ${granted(Manifest.permission.WRITE_SECURE_SETTINGS)}")
                appendLine(SourceKey.report(context))
                appendLine(AppMemory.report(context))
                appendLine()
                appendLine("Functies (features):")
                pm.systemAvailableFeatures.mapNotNull { it.name }.sorted().forEach { appendLine("  $it") }
            },
        )
        text("getprop.txt", command("getprop"))
        text("id.txt", command("id") + command("getenforce"))
        listOf("/proc/version", "/proc/cpuinfo", "/proc/meminfo", "/proc/mounts", "/proc/cmdline").forEach { path ->
            read(path)?.let { text("proc/${File(path).name}.txt", it) }
        }
    }

    private fun packages() {
        val flags = PackageManager.GET_PERMISSIONS or PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS or PackageManager.MATCH_DISABLED_COMPONENTS
        val list = pm.getInstalledPackages(0).sortedBy { it.packageName }
        val out = StringBuilder()
        for (basic in list) {
            val p = runCatching { pm.getPackageInfo(basic.packageName, flags) }.getOrDefault(basic)
            val app = p.applicationInfo ?: continue
            out.appendLine("== ${p.packageName}  (${app.loadLabel(pm)})")
            out.appendLine("  versie ${p.versionName} (${versionCode(p)}), uid ${app.uid}, ${kind(app)}, ${if (app.enabled) "aan" else "uit"}")
            out.appendLine("  pad ${app.sourceDir}")
            out.appendLine("  installer ${runCatching { pm.getInstallerPackageName(p.packageName) }.getOrNull()}")
            out.appendLine("  handtekening ${signatureOf(p.packageName)}")
            p.requestedPermissions?.let { perms ->
                val grants = p.requestedPermissionsFlags
                out.appendLine("  rechten:")
                perms.forEachIndexed { i, perm ->
                    val ok = grants != null && grants[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
                    out.appendLine("    ${if (ok) "+" else "-"} $perm")
                }
            }
            p.activities?.forEach { out.appendLine("  activity ${it.name}${if (it.exported) " (exported)" else ""}") }
            p.services?.forEach { out.appendLine("  service ${it.name}${if (it.exported) " (exported)" else ""}${it.permission?.let { x -> " perm=$x" } ?: ""}") }
            p.receivers?.forEach { out.appendLine("  receiver ${it.name}${if (it.exported) " (exported)" else ""}") }
            p.providers?.forEach { out.appendLine("  provider ${it.name} ${it.authority}${if (it.exported) " (exported)" else ""}") }
            out.appendLine()
        }
        text("apps.txt", out.toString())
    }

    private fun ports() {
        val out = StringBuilder("protocol  poort  uid  app\n")
        for (proto in listOf("tcp", "tcp6", "udp", "udp6")) {
            val lines = read("/proc/net/$proto")?.lines()?.drop(1) ?: run {
                out.appendLine("$proto: niet leesbaar")
                continue
            }
            for (line in lines) {
                val f = line.trim().split(Regex("\\s+"))
                if (f.size < 8) continue
                val listening = if (proto.startsWith("tcp")) f[3] == "0A" else f[3] == "07"
                if (!listening) continue
                val port = f[1].substringAfterLast(':').toIntOrNull(16) ?: continue
                val uid = f[7].toIntOrNull() ?: continue
                val apps = pm.getPackagesForUid(uid)?.joinToString() ?: pm.getNameForUid(uid) ?: "?"
                out.appendLine("$proto  $port  $uid  $apps  (lokaal ${f[1]})")
            }
        }
        text("poorten.txt", out.toString())
    }

    private fun initAndHardware() {
        for (dir in INIT_DIRS) {
            File(dir).listFiles()?.filter { it.isFile && it.name.endsWith(".rc") }?.forEach { file("init${it.path}", it) }
        }
        PROP_FILES.map(::File).filter { it.isFile }.forEach { file("props${it.path}", it) }
        // Which key the updater (recovery) accepts: the AOSP test key would allow our own update package.
        SECURITY_FILES.map(::File).filter { it.isFile }.forEach { file("security${it.path}", it) }
        SCRIPT_DIRS.flatMap { File(it).listFiles()?.toList().orEmpty() }
            .filter { it.isFile && (it.name.endsWith(".sh") || it.name in SCRIPT_NAMES) }
            .forEach { file("scripts${it.path}", it) }
        SELINUX_DIRS.flatMap { File(it).listFiles()?.toList().orEmpty() }.filter { it.isFile }.forEach { file("selinux${it.path}", it) }
        File("/cache/recovery").listFiles()?.filter { it.isFile }?.forEach { file("recovery${it.path}", it) }
        text("toegang.txt", access())
        PERMISSION_DIRS.flatMap { File(it).listFiles()?.toList().orEmpty() }.filter { it.isFile }.forEach { file("permissions${it.path}", it) }
        text("mappen.txt", buildString { LISTED_DIRS.forEach { appendLine(listing(File(it))) } })
        text("usb.txt", usbHardware())
    }

    private fun dumps() {
        if (granted(Manifest.permission.DUMP)) {
            listOf("usb", "media_session", "audio", "input", "activity services").forEach { service ->
                text("dumpsys/${service.replace(' ', '_')}.txt", command("dumpsys", *service.split(' ').toTypedArray()))
            }
        } else {
            errors.appendLine("dumpsys: geen DUMP-recht (alleen de systeemversie)")
        }
        // Without READ_LOGS only this app's own lines come out, which is still worth a look.
        text("logcat.txt", command("logcat", "-d", "-v", "time", "-b", "main", "-b", "system", "-b", "events", "-b", "crash", timeoutMs = 30_000))
    }

    /** The maker's own apps (anything not stock Android or Google), and whatever looks like radio or CarPlay. */
    private fun makerApps(): List<ApplicationInfo> =
        pm.getInstalledApplications(PackageManager.MATCH_DISABLED_COMPONENTS)
            .filter { it.packageName != context.packageName }
            .filter { app ->
                val p = app.packageName
                val system = app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                val stock = p == "android" || STOCK_PREFIXES.any(p::startsWith)
                (system && !stock) || INTERESTING.containsMatchIn(p)
            }
            .sortedBy { it.packageName }

    private fun copyApp(app: ApplicationInfo) {
        val apk = File(app.sourceDir ?: return)
        val dir = apk.parentFile
        // A system app's folder also holds its compiled code (oat/*.vdex), which some firmware strips from the apk.
        if (dir != null && !dir.path.startsWith("/data/app") && dir.name != "app" && dir.name != "priv-app") {
            tree("apps/${app.packageName}", dir, APP_BUDGET)
        } else {
            file("apps/${app.packageName}/${apk.name}", apk)
        }
        app.splitSourceDirs?.forEach { file("apps/${app.packageName}/${File(it).name}", File(it)) }
    }

    private fun framework() {
        val dir = File("/system/framework")
        val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        if (size > FRAMEWORK_BUDGET) {
            errors.appendLine("framework: ${size shr 20} MB, te groot; alleen de lijst in mappen.txt")
            return
        }
        tree("framework", dir, FRAMEWORK_BUDGET)
    }

    /** What this app may read and write among the switches that matter for adb and root. */
    private fun access(): String = buildString {
        appendLine("SELinux-context van deze app: ${read("/proc/self/attr/current")?.trim('\u0000', ' ', '\n') ?: "?"}")
        for (path in ACCESS_PATHS) {
            val f = File(path)
            val value = if (f.isFile) read(path, 256)?.trim()?.replace('\n', ' ') else null
            appendLine("$path: bestaat ${f.exists()}, lezen ${f.canRead()}, schrijven ${f.canWrite()}${value?.let { ", waarde [$it]" } ?: ""}")
        }
    }

    private fun usbHardware(): String = buildString {
        val roots = (File("/sys/devices/platform").listFiles().orEmpty().toList() + File("/sys/class").listFiles().orEmpty())
            .filter { USB_NAME.containsMatchIn(it.name) }
        var count = 0
        for (root in roots) {
            appendLine("== ${root.path}")
            root.walkTopDown().maxDepth(2).filter { it.isFile && USB_ATTR.containsMatchIn(it.name) }.forEach { f ->
                if (count++ > 300) return@forEach
                appendLine("  ${f.path} = ${read(f.path, 512)?.trim()?.replace('\n', ' ') ?: "(niet leesbaar)"}")
            }
        }
    }

    // --- Helpers ---

    private fun signatureOf(packageName: String): String = try {
        @Suppress("DEPRECATION")
        val signatures = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
        signatures.orEmpty().joinToString(" ") { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    } catch (e: Exception) {
        "onbekend"
    }

    @Suppress("DEPRECATION")
    private fun versionCode(p: PackageInfo): Long = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    private fun kind(app: ApplicationInfo) = when {
        app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0 -> "systeem-app (bijgewerkt)"
        app.flags and ApplicationInfo.FLAG_SYSTEM != 0 -> "systeem-app"
        else -> "zelf geïnstalleerd"
    }

    private fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun read(path: String, max: Int = 4 shl 20): String? = try {
        File(path).inputStream().use { input ->
            val bytes = ByteArray(max)
            var n = 0
            while (n < max) {
                val r = input.read(bytes, n, max - n)
                if (r < 0) break
                n += r
            }
            String(bytes, 0, n)
        }
    } catch (e: Exception) {
        null
    }

    private fun listing(dir: File): String = buildString {
        appendLine("== ${dir.path}")
        val files = dir.listFiles()
        if (files == null) {
            appendLine("  (niet leesbaar)")
            return@buildString
        }
        files.sortedBy { it.name }.forEach { f ->
            appendLine("  ${if (f.isDirectory) "d" else "-"} ${f.length().toString().padStart(10)}  ${f.name}")
        }
    }

    /** Runs a program and returns what it prints, cut off after [timeoutMs] or 16 MB. */
    private fun command(vararg cmd: String, timeoutMs: Long = 20_000): String = try {
        val process = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { r ->
                    val buffer = CharArray(8192)
                    while (true) {
                        val n = r.read(buffer)
                        if (n < 0) break
                        synchronized(output) { if (output.length < MAX_TEXT) output.append(buffer, 0, n) }
                    }
                }
            }
        }.apply { start() }
        reader.join(timeoutMs)
        if (reader.isAlive) process.destroy()
        reader.join(2000)
        synchronized(output) { output.toString() }
    } catch (e: Exception) {
        "mislukt: $e\n"
    }

    private fun entry(name: String): Boolean {
        if (!names.add(name)) return false
        zip.putNextEntry(ZipEntry(name))
        return true
    }

    private fun text(name: String, content: String) {
        if (!entry(name)) return
        val bytes = content.toByteArray()
        zip.write(bytes)
        zip.closeEntry()
        written += bytes.size
    }

    private fun file(name: String, source: File): Long {
        if (!source.canRead()) {
            errors.appendLine("niet leesbaar: ${source.path}")
            return 0
        }
        if (!entry(name.trimStart('/').replace("//", "/"))) return 0
        val n = try {
            source.inputStream().use { it.copyTo(zip, 1 shl 16) }
        } catch (e: Exception) {
            errors.appendLine("${source.path}: $e")
            0L
        }
        zip.closeEntry()
        written += n
        return n
    }

    private fun tree(prefix: String, dir: File, budget: Long) {
        var used = 0L
        dir.walkTopDown().maxDepth(6).onFail { f, e -> errors.appendLine("${f.path}: $e") }.filter { it.isFile }.forEach { f ->
            if (used + f.length() > budget || written + f.length() > TOTAL_BUDGET) {
                errors.appendLine("overgeslagen (te groot): ${f.path}")
                return@forEach
            }
            used += file("$prefix/${f.relativeTo(dir).path}", f)
        }
    }

    companion object {
        /** SHA-256 of the AOSP public platform test certificate, the one this launcher is signed with. */
        const val AOSP_PLATFORM = "c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8"

        private const val MAX_TEXT = 16 shl 20
        private const val APP_BUDGET = 400L shl 20
        private const val FRAMEWORK_BUDGET = 700L shl 20
        private const val TOTAL_BUDGET = 3000L shl 20

        private val STOCK_PREFIXES = listOf(
            "com.android.", "com.google.", "android.", "com.mediatek.", "com.mtk.", "com.svox.", "org.chromium.",
        )
        private val INTERESTING = Regex("radio|fm|tuner|zlink|carplay|canbus|mcu", RegexOption.IGNORE_CASE)
        private val USB_NAME = Regex("usb|udc|otg|musb|dual_role|typec", RegexOption.IGNORE_CASE)
        private val USB_ATTR = Regex("mode|role|otg|state|vbus|^id$|port|cmode|function", RegexOption.IGNORE_CASE)

        private val INIT_DIRS = listOf(
            "/", "/system/etc/init", "/system/etc/init/hw", "/vendor/etc/init", "/vendor/etc/init/hw", "/odm/etc/init", "/product/etc/init",
        )
        private val PROP_FILES = listOf(
            "/system/build.prop", "/vendor/build.prop", "/default.prop", "/vendor/default.prop", "/odm/build.prop", "/product/build.prop",
        )
        private val SECURITY_FILES = listOf(
            "/system/etc/security/otacerts.zip", "/vendor/etc/security/otacerts.zip", "/system/etc/update_engine/update-payload-key.pub.pem",
            "/proc/version", "/system/recovery-from-boot.p", "/vendor/recovery-from-boot.p",
        )
        private val SCRIPT_DIRS = listOf("/system/bin", "/system/xbin", "/vendor/bin", "/vendor/etc", "/system/etc")
        private val SCRIPT_NAMES = setOf("sn", "usbd", "z-link", "z-usbmuxd", "gocsdk_auth")
        private val SELINUX_DIRS = listOf("/system/etc/selinux", "/vendor/etc/selinux", "/odm/etc/selinux", "/")
        private val ACCESS_PATHS = listOf(
            "/sys/devices/platform/mt_usb/usb_mode", "/sys/devices/platform/mt_usb/cmode", "/sys/devices/platform/mt_usb/saving",
            "/sys/class/udc/musb-hdrc/device/cmode", "/sys/class/android_usb/android0/enable", "/sys/class/android_usb/android0/functions",
            "/sys/class/android_usb/android0/state", "/sys/class/android_usb/android0/iSerial", "/sys/fs/selinux/enforce",
            "/dev/z-usbmuxd", "/dev/z-netshare", "/dev/z-dhcpc", "/dev/hostapd_cli", "/system/bin/z-link.sh", "/vendor/etc/copy_logd.sh",
            "/data/goc", "/apd/goc", "/data/local/tmp", "/cache/recovery/last_log", "/system/bin/busybox",
        )
        private val PERMISSION_DIRS = listOf("/system/etc/permissions", "/vendor/etc/permissions", "/odm/etc/permissions")
        private val LISTED_DIRS = listOf(
            "/", "/system", "/system/app", "/system/priv-app", "/system/bin", "/system/xbin", "/system/framework", "/system/lib",
            "/vendor", "/vendor/app", "/vendor/bin", "/vendor/lib", "/oem", "/odm", "/product", "/dev", "/sys/class",
            "/sys/class/udc", "/sys/class/android_usb", "/sys/class/dual_role_usb", "/data/local/tmp", "/storage", "/mnt/media_rw",
            "/proc", "/system/etc/security", "/cache", "/cache/recovery",
        )
    }
}
