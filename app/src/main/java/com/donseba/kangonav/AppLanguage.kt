package com.donseba.kangonav

import android.content.Context
import java.util.Locale

/**
 * The launcher's own language, independent of the unit's system language (English on this unit).
 * It also sets the language of the navigation instructions and the voice (see KangooApp).
 * Labels are each language's own name, so they read right whatever is chosen.
 */
enum class AppLanguage(val tag: String, val label: String) {
    NL("nl-NL", "Nederlands"),
    EN("en-GB", "English"),
    DE("de-DE", "Deutsch"),
    FR("fr-FR", "Français"),
    IT("it-IT", "Italiano"),
    ES("es-ES", "Español"),
    ;

    val locale: Locale get() = Locale.forLanguageTag(tag)

    /** The two-letter code, as Mapbox's directions want it. */
    val code: String get() = locale.language

    companion object {
        fun current(context: Context): AppLanguage = Apps(context).language
    }
}
