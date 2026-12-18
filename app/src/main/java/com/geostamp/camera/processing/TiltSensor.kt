package com.geostamp.camera.processing

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * Reads how far the phone is tilted from level (roll, in degrees) for auto-level. Same convention
 * as the on-screen level: 0 when the phone is upright or exactly sideways.
 */
class TiltSensor(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var running = false

    /** Latest smoothed roll, or null before the first reading (or with no sensor). */
    @Volatile
    var rollDegrees: Float? = null
        private set

    val available get() = sensor != null

    fun start() {
        if (running || sensor == null) return
        running = true
        sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    fun stop() {
        if (!running) return
        running = false
        sm.unregisterListener(this)
        rollDegrees = null
    }

    override fun onSensorChanged(e: SensorEvent) {
        val deg = rollFromGravity(e.values[0], e.values[1])
        val prev = rollDegrees
        rollDegrees = if (prev == null) deg else prev * 0.7f + deg * 0.3f
    }

    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit

    companion object {
        /** Roll from the gravity vector's x/y parts, measured from the nearest upright or sideways position. */
        fun rollFromGravity(x: Float, y: Float): Float {
            var deg = Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat()
            deg -= (deg / 90f).roundToInt() * 90f
            return deg
        }
    }
}
