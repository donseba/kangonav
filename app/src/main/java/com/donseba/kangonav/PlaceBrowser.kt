package com.donseba.kangonav

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The list under a destination search. Before typing: the kinds of place to look for (fuel,
 * parking…), then home, work, the starred and the recent destinations. After typing: the results;
 * after a kind of place: those along the route ([along]) or around the car ([near]). Used by the
 * search bar on the map and by the stop picker; picking a row calls [onPick].
 */
class PlaceBrowser(
    private val activity: Activity,
    private val apps: Apps,
    private val container: LinearLayout,
    private val scroll: View,
    private val near: () -> LatLon?,
    private val along: () -> List<LatLon>,
    private val onPick: (Geocoder.Place) -> Unit,
) {
    private val search = PlaceSearch(activity) { places -> if (places == null) showSuggestions() else showResults(places) }

    // The kind of place being shown, for the list's heading; null for a text search.
    private var category: PoiCategory? = null

    /** The text changed: results after a pause, or the suggestions again when it's (nearly) empty. */
    fun typed(text: String) {
        category = null
        search.typed(text, near)
    }

    /** Search right away (the keyboard's search key). */
    fun now(text: String) {
        category = null
        search.now(text, near())
    }

    /** Forget what's on its way and hide the list. */
    fun hide() {
        search.cancel()
        category = null
        scroll.visibility = View.GONE
    }

    val showing: Boolean get() = scroll.visibility == View.VISIBLE

    /** The kinds of place, then home, work, starred and recent destinations. */
    fun showSuggestions() {
        category = null
        container.removeAllViews()
        container.addView(categoryChips())
        val home = MyPlace.entries.mapNotNull { which -> apps.place(which)?.let { which to it } }
        home.forEach { (which, place) ->
            container.addView(row(which.iconRes, getString(which.labelRes), place.name, null) { pick(place.copy(name = getString(which.labelRes))) })
        }
        val favorites = apps.favoritePlaces
        favorites.asReversed().forEach { place ->
            container.addView(row(R.drawable.ic_star_on, place.name, place.detail, true) { pick(place) }.withStar(place))
        }
        apps.recentPlaces.filterNot { r -> favorites.any { it.near(r) } }.forEach { place ->
            container.addView(row(R.drawable.ic_history, place.name, place.detail, false) { pick(place) }.withStar(place))
        }
        scroll.visibility = View.VISIBLE
    }

    private fun showResults(places: List<Geocoder.Place>) {
        container.removeAllViews()
        category?.let { cat -> container.addView(heading(cat)) }
        if (places.isEmpty()) {
            val missing = category != null && !OsmIndex.available(activity)
            container.addView(activity.placeHint(getString(if (missing) R.string.index_missing else R.string.nav_no_results)))
        } else {
            places.forEach { place -> container.addView(activity.placeRow(place) { onPick(place) }) }
        }
        scroll.visibility = View.VISIBLE
    }

    private fun showCategory(cat: PoiCategory) {
        category = cat
        container.removeAllViews()
        container.addView(heading(cat))
        container.addView(activity.placeHint(getString(R.string.searching)))
        search.category(cat, near(), along())
    }

    private fun pick(place: SavedPlace) = onPick(Geocoder.Place(place.name, place.detail, place.point))

    // --- Rows ------------------------------------------------------------------------------------

    /** "‹ Tankstation langs de route": back to the suggestions. */
    private fun heading(cat: PoiCategory): View = TextView(activity).apply {
        val label = getString(cat.labelRes)
        text = "‹  " + getString(if (along().size >= 2) R.string.cat_along else R.string.cat_near, label)
        setTextColor(activity.accentColor())
        textSize = 16f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(activity.dp(14), activity.dp(12), activity.dp(14), activity.dp(8))
        setBackgroundResource(R.drawable.bg_plain_ripple)
        setOnClickListener { search.cancel(); showSuggestions() }
    }

    private fun categoryChips(): View {
        val strip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(activity.dp(8), activity.dp(6), activity.dp(8), activity.dp(6))
        }
        PoiCategory.entries.forEach { cat ->
            strip.addView(
                TextView(activity).apply {
                    text = getString(cat.labelRes)
                    setTextColor(activity.getColor(R.color.text))
                    textSize = 15f
                    setPadding(activity.dp(14), activity.dp(9), activity.dp(14), activity.dp(9))
                    background = GradientDrawable().apply {
                        cornerRadius = activity.dp(18).toFloat()
                        setStroke(activity.dp(1), activity.getColor(R.color.text_secondary))
                    }
                    foreground = activity.getDrawable(R.drawable.bg_plain_ripple)
                    setOnClickListener { showCategory(cat) }
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { rightMargin = activity.dp(8) },
            )
        }
        return HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(strip)
        }
    }

    /** A shortcut row: icon, name and detail; [starred] null = no star (home, work). */
    private fun row(icon: Int, name: String, detail: String?, starred: Boolean?, onClick: () -> Unit): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_plain_ripple)
            setPadding(activity.dp(14), activity.dp(8), activity.dp(4), activity.dp(8))
            setOnClickListener { onClick() }
            addView(
                ImageView(activity).apply {
                    setImageResource(icon)
                    imageTintList = android.content.res.ColorStateList.valueOf(
                        if (starred == true || starred == null) activity.accentColor() else activity.getColor(R.color.text_secondary),
                    )
                },
                LinearLayout.LayoutParams(activity.dp(22), activity.dp(22)),
            )
            val texts = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(activity.dp(14), 0, 0, 0)
                addView(text(name, 17f, R.color.text, medium = true))
                if (!detail.isNullOrEmpty()) addView(text(detail, 14f, R.color.text_secondary))
            }
            addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

    /** The star at the end of a favorite or recent row: tap to star or unstar it. */
    private fun LinearLayout.withStar(place: SavedPlace): LinearLayout {
        val starred = apps.isFavorite(place)
        addView(
            ImageView(activity).apply {
                setImageResource(if (starred) R.drawable.ic_star_on else R.drawable.ic_star)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    if (starred) activity.accentColor() else activity.getColor(R.color.text_secondary),
                )
                contentDescription = getString(if (starred) R.string.favorite_remove else R.string.favorite_add)
                setPadding(activity.dp(12), activity.dp(12), activity.dp(12), activity.dp(12))
                setBackgroundResource(R.drawable.bg_plain_ripple)
                setOnClickListener {
                    apps.toggleFavorite(place)
                    showSuggestions()
                }
            },
            LinearLayout.LayoutParams(activity.dp(48), activity.dp(48)),
        )
        return this
    }

    private fun text(value: String, size: Float, color: Int, medium: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(activity.getColor(color))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun getString(res: Int) = activity.getString(res)
    private fun getString(res: Int, vararg args: Any) = activity.getString(res, *args)
}
