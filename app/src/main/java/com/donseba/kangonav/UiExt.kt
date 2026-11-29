package com.donseba.kangonav

import android.content.Context
import android.util.TypedValue
import android.widget.TextView

/** The theme's accent colour (?attr/accentColor, picked in Settings > Weergave). */
fun Context.accentColor(): Int {
    val tv = TypedValue()
    theme.resolveAttribute(R.attr.accentColor, tv, true)
    return tv.data
}

/** [value] dp in pixels. */
fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

/** Sets the text only when it differs, sparing a relayout for the once-a-second nav updates. */
fun TextView.setTextIfChanged(value: CharSequence) {
    if (text.toString() != value.toString()) text = value
}
