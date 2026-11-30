package com.donseba.kangonav

import android.content.Context
import android.content.res.Configuration
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/** How the launcher looks: light by day and dark at night, or always one of the two. */
enum class Appearance(val labelRes: Int) {
    AUTO(R.string.appearance_auto),
    LIGHT(R.string.appearance_light),
    DARK(R.string.appearance_dark),

    /** Dark while the car's lights are on, light while they are off (see [CarLights]). */
    LIGHTS(R.string.appearance_lights),

    /** Always the dark screens; only the map follows the light outside: day, dusk or night. */
    MIXED(R.string.appearance_mixed),
}

/**
 * Day or night from sunrise and sunset, with NOAA's sun formulas. The position is the middle of the
 * Netherlands: across the country sunset differs by a few minutes at most, and it spares the
 * launcher a location permission.
 */
object DayNight {
    private const val LATITUDE = 52.1
    private const val LONGITUDE = 5.3

    /**
     * Dark after sunset, and by day when the light sensor (if any) has been reading dark for a
     * while: a tunnel or a parking garage. The fixed Light and Dark choices ignore both.
     */
    fun wantsNight(appearance: Appearance) =
        isNight(appearance) || (appearance == Appearance.AUTO && LightSensor.dark)

    /**
     * The map's light, one of Mapbox Standard's presets: "day", "dawn", "dusk" or "night". With
     * [Appearance.MIXED] the screens stay dark and only the map follows the light: night when the sun
     * is well down, dawn and dusk around sunrise and sunset, and dusk too when the car's lights are on
     * by day (rain, a tunnel, or daytime lights where the law asks for them), otherwise day.
     */
    fun mapPreset(appearance: Appearance): String {
        if (appearance != Appearance.MIXED) return if (wantsNight(appearance)) "night" else "day"
        val now = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        val lightsOn = CarLights.on == true || LightSensor.dark
        val (sunrise, sunset) = sunriseSunset(now.get(Calendar.DAY_OF_YEAR)) ?: return if (lightsOn) "dusk" else "day"
        val minutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return when {
            minutes < sunrise - TWILIGHT_MIN || minutes > sunset + TWILIGHT_MIN -> "night"
            minutes < sunrise + TWILIGHT_MIN -> "dawn"
            minutes > sunset - TWILIGHT_MIN -> "dusk"
            lightsOn -> "dusk"
            else -> "day"
        }
    }

    // Dawn and dusk last from this long before sunrise / sunset to this long after.
    private const val TWILIGHT_MIN = 35

    /**
     * A screen's configuration override: the theme's light (values) or dark (values-night) colours,
     * chosen here rather than by the system (the unit's Android may have no dark mode, and the
     * launcher follows the sun), and the launcher's own language. The theme is a UI-mode type
     * ([AppTheme.uiModeType]); the standard theme keeps the unit's own type.
     */
    fun configuration(base: Context, night: Boolean) = Configuration().apply {
        val current = base.resources.configuration.uiMode
        val ownType = current and Configuration.UI_MODE_TYPE_MASK
        val type = when (val theme = Apps(base).theme) {
            AppTheme.STANDARD -> if (ownType in AppTheme.claimedTypes) Configuration.UI_MODE_TYPE_NORMAL else ownType
            else -> theme.uiModeType
        }
        uiMode = (current and (Configuration.UI_MODE_NIGHT_MASK or Configuration.UI_MODE_TYPE_MASK).inv()) or type or
            if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        setLocale(AppLanguage.current(base).locale)
    }

    fun isNight(appearance: Appearance): Boolean = when (appearance) {
        Appearance.LIGHT -> false
        Appearance.DARK, Appearance.MIXED -> true
        Appearance.AUTO -> isDark(Calendar.getInstance(TimeZone.getTimeZone("UTC")))
        // Where the unit can't tell (no car status), the sun decides.
        Appearance.LIGHTS -> CarLights.on ?: isDark(Calendar.getInstance(TimeZone.getTimeZone("UTC")))
    }

    private fun isDark(nowUtc: Calendar): Boolean {
        val (sunrise, sunset) = sunriseSunset(nowUtc.get(Calendar.DAY_OF_YEAR)) ?: return false
        val minutes = nowUtc.get(Calendar.HOUR_OF_DAY) * 60 + nowUtc.get(Calendar.MINUTE)
        return minutes < sunrise || minutes > sunset
    }

    /** Sunrise and sunset in minutes after midnight UTC, or null on a day without either. */
    fun sunriseSunset(
        dayOfYear: Int,
        latitude: Double = LATITUDE,
        longitude: Double = LONGITUDE,
    ): Pair<Double, Double>? {
        val gamma = 2 * PI / 365 * (dayOfYear - 1)
        val equationOfTime = 229.18 * (
            0.000075 + 0.001868 * cos(gamma) - 0.032077 * sin(gamma) -
                0.014615 * cos(2 * gamma) - 0.040849 * sin(2 * gamma)
            )
        val declination = 0.006918 - 0.399912 * cos(gamma) + 0.070257 * sin(gamma) -
            0.006758 * cos(2 * gamma) + 0.000907 * sin(2 * gamma) -
            0.002697 * cos(3 * gamma) + 0.00148 * sin(3 * gamma)
        val lat = Math.toRadians(latitude)
        val cosHourAngle = cos(Math.toRadians(90.833)) / (cos(lat) * cos(declination)) - tan(lat) * tan(declination)
        if (cosHourAngle !in -1.0..1.0) return null
        val hourAngle = Math.toDegrees(acos(cosHourAngle))
        val sunrise = 720 - 4 * (longitude + hourAngle) - equationOfTime
        val sunset = 720 - 4 * (longitude - hourAngle) - equationOfTime
        return sunrise to sunset
    }
}
