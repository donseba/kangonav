package com.donseba.kangonav

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.util.Log
import java.io.File
import java.util.Locale

/** The launcher's process start: the one place that runs before any Mapbox code opens its files. */
class KangooApp : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Offline maps imported from a USB stick are swapped in now, while nothing has them open;
        // not in the import's own process (MapImportService), the one that writes them.
        if (!processName().contains(':')) {
            runCatching { MapImport.applyPending(base) }.onFailure { Log.w("KangooApp", "Map import swap failed", it) }
        }
    }

    /** This process's name: the package name, plus ":kaartimport" in the map import's process. */
    private fun processName(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000').trim() }.getOrDefault("")
        }

    override fun onCreate() {
        super.onCreate()
        applyLanguage()
        // The steering wheel's source button, heard from the start (see SourceKey); not in the map
        // import's own process.
        if (!processName().contains(':')) SourceKey.listen(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLanguage()
    }

    /**
     * The launcher uses its own language (Settings > Algemeen > Taal), whatever the unit's system
     * language (English on this unit). The Mapbox navigation engine takes its instruction language
     * from the app's configuration, so without this the routes it works out itself
     * (recalculations, offline) came with English instructions and announcements.
     */
    fun applyLanguage() {
        val wanted = AppLanguage.current(this).locale
        Locale.setDefault(wanted)
        val res = resources
        val config = Configuration(res.configuration)
        val current = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) config.locales[0] else @Suppress("DEPRECATION") config.locale
        if (current?.toLanguageTag() == wanted.toLanguageTag()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) config.setLocales(LocaleList(wanted)) else @Suppress("DEPRECATION") { config.locale = wanted }
        @Suppress("DEPRECATION")
        res.updateConfiguration(config, res.displayMetrics)
        Log.i("KangooApp", "App language ${wanted.toLanguageTag()} (was ${current?.toLanguageTag()})")
    }

}
