package com.polecheck.scan

import com.facebook.react.BaseReactPackage
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.NativeModule
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.UiThreadUtil
import com.facebook.react.bridge.WritableMap
import com.facebook.react.module.model.ReactModuleInfo
import com.facebook.react.module.model.ReactModuleInfoProvider
import com.facebook.react.uimanager.ViewManager
import com.polecheck.specs.NativeScanSpec

class ScanModule(private val context: ReactApplicationContext) : NativeScanSpec(context) {
  override fun getName() = NAME

  override fun availability(): String = ScanController.availability(context)

  override fun setCapturing(on: Boolean) { ScanController.capturing = on }

  override fun reset() = ScanController.reset()

  override fun setMode(mode: String) = ScanController.setMode(mode)

  override fun setInfo(poleId: String, lat: Double, lng: Double, accuracy: Double) {
    ScanController.poleId = poleId
    ScanController.lat = lat
    ScanController.lng = lng
    ScanController.accuracy = accuracy
  }

  override fun save(promise: Promise) {
    ScanController.save { meta, err ->
      if (meta != null) promise.resolve(meta.toString()) else promise.reject("E_SCAN", err ?: "Save failed")
    }
  }

  override fun getState(): WritableMap = Arguments.createMap().apply {
    putString("tracking", ScanController.tracking)
    putDouble("points", ScanController.fusion.count.toDouble())
    putBoolean("capturing", ScanController.capturing)
    putBoolean("depthSupported", ScanController.depthSupported)
    putBoolean("full", ScanController.fusion.isFull)
    putString("mode", ScanController.mode)
    putDouble("keyframes", ScanController.keyframes.toDouble())
    putDouble("skipped", ScanController.skippedFrames.toDouble())
    putDouble("aiMs", ScanController.aiMs.toDouble())
    putDouble("fitError", ScanController.fitError)
    ScanController.message?.let { putString("message", it) } ?: putNull("message")
  }

  override fun measureUndo() { UiThreadUtil.runOnUiThread { CloudHostView.current?.undo() } }

  override fun measureClear() { UiThreadUtil.runOnUiThread { CloudHostView.current?.clearMeasurements() } }

  override fun getMeasurements(): String = CloudHostView.current?.measurementsJson() ?: "{\"pending\":false,\"items\":[]}"

  override fun getSegments(): String = CloudHostView.current?.segmentsJson() ?: "{\"status\":\"idle\",\"segments\":[]}"

  companion object { const val NAME = NativeScanSpec.NAME }
}

class ScanPackage : BaseReactPackage() {
  override fun getModule(name: String, reactContext: ReactApplicationContext): NativeModule? =
    if (name == ScanModule.NAME) ScanModule(reactContext) else null

  override fun getReactModuleInfoProvider() = ReactModuleInfoProvider {
    mapOf(ScanModule.NAME to ReactModuleInfo(ScanModule.NAME, ScanModule.NAME, false, false, false, true))
  }

  override fun createViewManagers(reactContext: ReactApplicationContext): List<ViewManager<*, *>> =
    listOf(ScanViewManager(), PointCloudViewManager())
}
