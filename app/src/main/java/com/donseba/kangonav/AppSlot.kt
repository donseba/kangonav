package com.donseba.kangonav

/**
 * An app the launcher opens from a button: today only "Link" (phone projection) on the nav rail.
 * The candidates are guesses at common head unit package names; the first installed one is used,
 * unless an earlier version of the launcher saved a choice.
 */
enum class AppSlot(val candidates: List<String>) {
    ANDROID_AUTO(
        listOf(
            "com.zjinnova.zlink", // ZLINK
            "gb.xxy.hr", // Headunit Reloaded
            "cn.manstep.phonemirrorBox", // AutoKit (Carlinkit dongle)
        ),
    ),
}
