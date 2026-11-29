package com.donseba.kangonav

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper

/**
 * The ambient light sensor, if the unit has one, smoothed so a bridge or a passing shadow does not
 * flip the screen: it only reports dark after [HOLD_MS] of dark, and light after [HOLD_MS] of light.
 * Readings between the two thresholds keep the current state.
 */
class LightSensor(context: Context, private val onChange: () -> Unit) : SensorEventListener {
    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? = sensors.getDefaultSensor(Sensor.TYPE_LIGHT)
    private val handler = Handler(Looper.getMainLooper())
    private var pending: Boolean? = null

    private val commit = Runnable {
        pending?.let {
            dark = it
            pending = null
            onChange()
        }
    }

    fun start() {
        sensor?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
    }

    fun stop() {
        sensors.unregisterListener(this)
        handler.removeCallbacks(commit)
        pending = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        val lux = event.values[0]
        val looksDark = when {
            lux < DARK_LUX -> true
            lux > LIGHT_LUX -> false
            else -> dark
        }
        when {
            looksDark == dark -> {
                handler.removeCallbacks(commit)
                pending = null
            }
            pending != looksDark -> {
                pending = looksDark
                handler.removeCallbacks(commit)
                handler.postDelayed(commit, HOLD_MS)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        // Starting points, to be tuned on the unit: a tunnel or parking garage is typically well
        // under 30 lux at the dashboard, an overcast day well over 150.
        private const val DARK_LUX = 30f
        private const val LIGHT_LUX = 150f
        private const val HOLD_MS = 15_000L

        /**
         * What the sensor said last. Kept for the whole process, because switching between light
         * and dark rebuilds the screen and with it this object.
         */
        var dark = false
            private set
    }
}
