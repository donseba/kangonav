package com.donseba.kangonav

import android.content.res.Configuration

/**
 * The launcher's theme (Settings > Weergave > Thema). Each theme has a light and a dark side, which
 * [Appearance] picks as before, and its own primary colour: [Apps.accent] is kept per theme, with
 * [defaultAccent] until the driver picks another. The themes besides the standard one come with a
 * licence ([Licentie.allowsThemes], [Apps.theme]).
 *
 * The standard colours are in values and values-night. Each other theme's are in a resource set of
 * its own UI-mode type ([uiModeType]): Outrun in values-appliance(-night), Catppuccin in
 * values-desk(-night), Gruvbox in values-car(-night); Outrun's panels also in drawable-appliance.
 * The launcher's screens set that type themselves ([DayNight.configuration]). Neither Android nor
 * the app's libraries have resources for these types, so only the launcher's colours change. Each
 * set lists every colour: a missing one would come from the theme's other side before the
 * standard ones.
 *
 * The built-in map follows too: MapLibre loads style-[mapName]light/dark.json, made with the
 * other styles. The route's edge and the other routes'
 * colour are [routeCasing] and [routeAlt], by day and by night.
 */
enum class AppTheme(
    val labelRes: Int,
    val defaultAccent: Accent,
    val uiModeType: Int,
    val swatch: Int,
    val mapName: String,
    val routeCasing: Pair<String, String>,
    val routeAlt: Pair<String, String>,
) {
    STANDARD(
        R.string.theme_standard, Accent.TEAL, Configuration.UI_MODE_TYPE_NORMAL, 0xFF119AAE.toInt(),
        "", "#4a4f5c" to "#141722", "#9aa1b0" to "#7d86a3",
    ),

    /** Synthwave: deep violet with neon pink and cyan by night, sunset pastels by day. */
    OUTRUN(
        R.string.theme_outrun, Accent.PINK, Configuration.UI_MODE_TYPE_APPLIANCE, 0xFFFF2A9D.toInt(),
        "outrun-", "#3a0f4d" to "#0b0218", "#b79bda" to "#7a5aa6",
    ),

    /** Catppuccin's pastels (MIT): its Latte by day and Mocha by night. */
    CATPPUCCIN(
        R.string.theme_catppuccin, Accent.PURPLE, Configuration.UI_MODE_TYPE_DESK, 0xFFCBA6F7.toInt(),
        "catppuccin-", "#4c4f69" to "#11111b", "#9ca0b0" to "#6c7086",
    ),

    /** Gruvbox's warm retro colours (MIT): cream and amber by day, dark brown and amber by night. */
    GRUVBOX(
        R.string.theme_gruvbox, Accent.ORANGE, Configuration.UI_MODE_TYPE_CAR, 0xFFFE8019.toInt(),
        "gruvbox-", "#3c3836" to "#1d2021", "#a89984" to "#7c6f64",
    ),
    ;

    companion object {
        /** The UI-mode types the themes claim; the standard theme never shows one of them. */
        val claimedTypes = entries.filter { it != STANDARD }.map { it.uiModeType }.toSet()
    }
}
