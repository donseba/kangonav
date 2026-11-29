package com.donseba.kangonav

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File

/**
 * Removable mounts to look on (USB sticks, SD cards), skipping the built-in emulated storage; the
 * shared storage comes last, so a folder put there (e.g. on the emulator) is found too.
 */
fun storageRoots(): List<File> {
    val roots = LinkedHashSet<File>()
    listOf(File("/storage"), File("/mnt/media_rw"), File("/mnt")).forEach { base ->
        base.listFiles()?.forEach { dir ->
            val n = dir.name.lowercase()
            if (dir.isDirectory && dir.canRead() && n !in setOf("emulated", "self", "sdcard0", "asec", "obb")) {
                roots += dir
            }
        }
    }
    runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let { roots += it }
    return roots.toList()
}

/**
 * The places the music library walks: every mounted volume Android reports (USB sticks, SD card,
 * internal shared storage), plus the usual mount folders as a fallback for firmware that mounts a
 * stick somewhere of its own. Android shows one volume under several names (/storage/X,
 * /mnt/media_rw/X, /mnt/user/0/…, /storage/self/primary); each volume is kept once, under /storage
 * where possible, so a track is never listed twice.
 */
fun musicRoots(context: Context): List<File> {
    val found = ArrayList<File>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        runCatching {
            val sm = context.getSystemService(StorageManager::class.java)
            for (v in sm.storageVolumes) {
                val state = v.state
                if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) continue
                volumePath(v)?.let { found += it }
            }
        }
    }
    File("/storage").listFiles()?.forEach { if (it.name !in setOf("emulated", "self")) found += it }
    File("/mnt/media_rw").listFiles()?.let { found += it }
    // Some car firmware mounts sticks straight under /mnt (udisk, usbotg, usb_storage…).
    File("/mnt").listFiles()?.forEach { if (it.name.lowercase() !in SYSTEM_MNT) found += it }
    runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.let { found += it }

    val out = ArrayList<File>()
    val names = HashSet<String>()
    val canonical = HashSet<String>()
    for (f in found) {
        if (!f.isDirectory || !f.canRead()) continue
        val c = runCatching { f.canonicalFile }.getOrDefault(f)
        if (!canonical.add(c.path)) continue
        // The same volume under /storage/X and /mnt/media_rw/X: keep the first (the /storage one).
        val key = if (c.path.startsWith("/storage/emulated/")) c.path else c.name
        if (!names.add(key)) continue
        out += c
    }
    // A root inside another root would be walked twice.
    return out.filter { r -> out.none { o -> o != r && r.path.startsWith(o.path + "/") } }
}

private val SYSTEM_MNT = setOf(
    "appfuse", "asec", "expand", "obb", "runtime", "sdcard", "secure", "user", "vendor", "media_rw",
    "product", "shell", "pass_through", "installer", "androidwritable", "data_mirror", "apex",
)

private fun volumePath(v: android.os.storage.StorageVolume): File? = runCatching {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        v.directory
    } else {
        // Hidden before Android 11, but on the public grey list (no warning dialog on Android 9).
        v.javaClass.getMethod("getPathFile").invoke(v) as? File
    }
}.getOrNull()
