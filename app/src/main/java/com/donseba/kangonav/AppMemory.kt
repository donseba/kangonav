package com.donseba.kangonav

import android.content.Context
import android.os.Build
import android.os.Debug
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What the launcher's own process uses, readable on the unit, which has no adb (Settings > Systeem,
 * and the diagnostics export). The budget on the 2 GB unit is about [BUDGET_MB]. Besides "now" it
 * keeps the highest value seen: the home screen samples once a minute, also while driving, and
 * notes in which state that was.
 */
object AppMemory {
    const val BUDGET_MB = 600

    /** What the home screen was doing when the highest value was seen. */
    enum class State(val labelRes: Int) {
        MAP(R.string.app_memory_map),
        PREVIEW(R.string.app_memory_preview),
        DRIVING(R.string.app_memory_driving),
    }

    data class Usage(val totalMb: Int, val javaMb: Int, val nativeMb: Int, val graphicsMb: Int)

    data class Peak(val mb: Int, val at: Long, val state: State)

    private const val PREFS = "app_memory"
    private const val KEY_PEAK = "peak_mb"
    private const val KEY_PEAK_AT = "peak_at"
    private const val KEY_PEAK_STATE = "peak_state"

    /** Reads it now. Walks the process's memory maps (up to a few hundred ms): never on the main thread. */
    fun read(): Usage {
        val info = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        fun stat(name: String) =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) (info.getMemoryStat(name)?.toIntOrNull() ?: 0) / 1024 else 0
        return Usage(
            totalMb = info.totalPss / 1024,
            javaMb = stat("summary.java-heap"),
            nativeMb = stat("summary.native-heap"),
            graphicsMb = stat("summary.graphics"),
        )
    }

    /** Reads it and keeps it when it is the highest so far. Off the main thread. */
    fun sample(context: Context, state: State): Usage {
        val usage = read()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (usage.totalMb > prefs.getInt(KEY_PEAK, 0)) {
            prefs.edit()
                .putInt(KEY_PEAK, usage.totalMb)
                .putLong(KEY_PEAK_AT, System.currentTimeMillis())
                .putString(KEY_PEAK_STATE, state.name)
                .apply()
        }
        return usage
    }

    /** The highest value seen since it was last cleared, or null. */
    fun peak(context: Context): Peak? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val mb = prefs.getInt(KEY_PEAK, 0).takeIf { it > 0 } ?: return null
        val state = runCatching { State.valueOf(prefs.getString(KEY_PEAK_STATE, null).orEmpty()) }.getOrDefault(State.MAP)
        return Peak(mb, prefs.getLong(KEY_PEAK_AT, 0L), state)
    }

    fun clearPeak(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()

    /** One line for the diagnostics export. Off the main thread. */
    fun report(context: Context): String {
        val now = read()
        val peak = peak(context)?.let {
            ", hoogste ${it.mb} MB (${it.state.name}, ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(it.at))})"
        }.orEmpty()
        return "Geheugen van deze app: ${now.totalMb} MB (Java ${now.javaMb}, native ${now.nativeMb}, " +
            "grafisch ${now.graphicsMb})$peak; doel onder $BUDGET_MB MB"
    }
}
