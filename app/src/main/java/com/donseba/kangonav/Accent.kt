package com.donseba.kangonav

/**
 * The primary (accent) colour, picked in Settings > Weergave. Each value maps to a theme variant
 * that only swaps the `accentColor` attribute, so one setTheme() recolours the whole UI. [swatch] is
 * the colour shown in the picker. Each [AppTheme] has its own shades of these (its colour sets).
 */
enum class Accent(val labelRes: Int, val themeRes: Int, val swatch: Int) {
    TEAL(R.string.accent_teal, R.style.Theme_Kangoo_Teal, R.color.accent_teal),
    BLUE(R.string.accent_blue, R.style.Theme_Kangoo_Blue, R.color.accent_blue),
    GREEN(R.string.accent_green, R.style.Theme_Kangoo_Green, R.color.accent_green),
    ORANGE(R.string.accent_orange, R.style.Theme_Kangoo_Orange, R.color.accent_orange),
    RED(R.string.accent_red, R.style.Theme_Kangoo_Red, R.color.accent_red),
    PURPLE(R.string.accent_purple, R.style.Theme_Kangoo_Purple, R.color.accent_purple),
    PINK(R.string.accent_pink, R.style.Theme_Kangoo_Pink, R.color.accent_pink),
}
