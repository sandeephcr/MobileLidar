package com.polecheck.gravity

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.WritableArray
import com.polecheck.specs.NativeGravitySpec

/**
 * Exposes the gravity vector to JS. Prefers the fused TYPE_GRAVITY sensor (accelerometer + gyro,
 * hand-shake filtered by the OS); falls back to the raw accelerometer on phones without it.
 * JS polls read() — cheaper and simpler than streaming events for a ~20 Hz UI.
 */
class GravityModule(context: ReactApplicationContext) : NativeGravitySpec(context), SensorEventListener {

  private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
  private val sensor: Sensor? =
    sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
      ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

  @Volatile private var latest: FloatArray? = null
  private var listening = false

  override fun getName() = NAME

  override fun isAvailable(): Boolean = sensor != null

  override fun start() {
    val s = sensor ?: return
    if (listening) return
    listening = sensorManager.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
  }

  override fun stop() {
    if (!listening) return
    sensorManager.unregisterListener(this)
    listening = false
  }

  override fun read(): WritableArray {
    val out = Arguments.createArray()
    latest?.let { v -> v.forEach { out.pushDouble(it.toDouble()) } }
    return out
  }

  override fun onSensorChanged(event: SensorEvent) {
    latest = floatArrayOf(event.values[0], event.values[1], event.values[2])
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

  override fun invalidate() {
    stop()
    super.invalidate()
  }

  companion object {
    const val NAME = "NativeGravity"
  }
}
