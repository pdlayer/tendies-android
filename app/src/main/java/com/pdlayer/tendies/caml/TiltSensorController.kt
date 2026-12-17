package com.pdlayer.tendies.caml

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2

/**
 * Tracks device tilt using game rotation vector (or rotation vector / gravity fallback)
 * with a slowly adapting neutral baseline, emitting normalized values in [-1f, 1f].
 */
class TiltSensorController(
    context: Context,
    private val onTilt: (tx: Float, ty: Float) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor: Sensor? = sensorManager?.let { sm ->
        sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
    }

    private var active = false
    private var hasBaseline = false
    private var baseRoll = 0f
    private var basePitch = 0f

    private val rotationMatrix = FloatArray(9)
    private val orientation = FloatArray(3)

    fun start() {
        if (active || sensor == null || sensorManager == null) return
        hasBaseline = false
        active = sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        if (!active) return
        active = false
        hasBaseline = false
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val roll: Float
        val pitch: Float
        if (event.sensor.type == Sensor.TYPE_GRAVITY) {
            val gx = event.values[0]
            val gy = event.values[1]
            val gz = event.values[2]
            roll = atan2(gx, gz)
            pitch = atan2(gy, gz)
        } else {
            SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
            SensorManager.getOrientation(rotationMatrix, orientation)
            pitch = orientation[1]
            roll = orientation[2]
        }

        if (!hasBaseline) {
            baseRoll = roll
            basePitch = pitch
            hasBaseline = true
        } else {
            baseRoll += (roll - baseRoll) * 0.015f
            basePitch += (pitch - basePitch) * 0.015f
        }

        val maxRad = 0.45f
        val tx = ((roll - baseRoll) / maxRad).coerceIn(-1f, 1f)
        val ty = ((pitch - basePitch) / maxRad).coerceIn(-1f, 1f)
        onTilt(tx, ty)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
