package com.polecheck.measure

import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.UiThreadUtil
import com.facebook.react.bridge.WritableMap
import com.polecheck.specs.NativeMeasureCameraSpec

class MeasureCameraModule(private val context: ReactApplicationContext) : NativeMeasureCameraSpec(context) {

  override fun getName() = NAME

  override fun setInfo(poleId: String, lat: Double, lng: Double, accuracy: Double) {
    MeasurePipeline.poleId = poleId
    MeasurePipeline.lat = lat
    MeasurePipeline.lng = lng
    MeasurePipeline.accuracy = accuracy
  }

  override fun setClean(clean: Boolean) {
    MeasurePipeline.cleanMode = clean
  }

  override fun startRecording(promise: Promise) {
    UiThreadUtil.runOnUiThread {
      val err = MeasurePipeline.startRecording(context)
      if (err == null) promise.resolve(null) else promise.reject("E_RECORD", err)
    }
  }

  override fun stopRecording(promise: Promise) {
    UiThreadUtil.runOnUiThread {
      MeasurePipeline.stopRecording { uri, err ->
        if (uri != null) promise.resolve(uri) else promise.reject("E_RECORD", err ?: "Unknown error")
      }
    }
  }

  override fun getState(): WritableMap {
    val map = Arguments.createMap()
    MeasurePipeline.state().forEach { (k, v) ->
      when (v) {
        null -> map.putNull(k)
        is Boolean -> map.putBoolean(k, v)
        is Double -> map.putDouble(k, v)
        is Number -> map.putDouble(k, v.toDouble())
        else -> map.putString(k, v.toString())
      }
    }
    return map
  }

  companion object {
    const val NAME = NativeMeasureCameraSpec.NAME
  }
}
