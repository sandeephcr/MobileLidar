package com.polecheck.measure

import android.annotation.SuppressLint
import android.content.Context
import android.widget.FrameLayout
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import com.facebook.react.bridge.ReactContext
import com.facebook.react.module.annotations.ReactModule
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.ViewManagerDelegate
import com.facebook.react.uimanager.annotations.ReactProp
import com.facebook.react.viewmanagers.MeasureCameraViewManagerDelegate
import com.facebook.react.viewmanagers.MeasureCameraViewManagerInterface

/**
 * Hosts CameraX's PreviewView. React Native lays views out itself and ignores the
 * requestLayout() calls PreviewView makes when its surface appears, so we measure/lay out manually.
 */
@SuppressLint("ViewConstructor")
class MeasureCameraHostView(context: Context, private val reactContext: ReactContext) : FrameLayout(context) {
  private val preview = PreviewView(context).apply {
    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
    scaleType = PreviewView.ScaleType.FIT_CENTER // show the full 4:3 frame = exactly what's recorded
  }
  private var active = false
  private var bound = false

  init {
    addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
  }

  fun setActive(value: Boolean) {
    active = value
    sync()
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    sync()
  }

  override fun onDetachedFromWindow() {
    super.onDetachedFromWindow()
    if (bound) { MeasurePipeline.unbind(); bound = false }
  }

  private fun sync() {
    val owner = reactContext.currentActivity as? LifecycleOwner
    if (active && isAttachedToWindow && !bound && owner != null) {
      MeasurePipeline.bind(context, owner, preview)
      bound = true
    } else if ((!active || !isAttachedToWindow) && bound) {
      MeasurePipeline.unbind()
      bound = false
    }
  }

  private val measureAndLayout = Runnable {
    measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
    layout(left, top, right, bottom)
  }

  override fun requestLayout() {
    super.requestLayout()
    post(measureAndLayout)
  }
}

@ReactModule(name = MeasureCameraViewManager.NAME)
class MeasureCameraViewManager :
  SimpleViewManager<MeasureCameraHostView>(),
  MeasureCameraViewManagerInterface<MeasureCameraHostView> {

  private val delegate = MeasureCameraViewManagerDelegate(this)

  override fun getDelegate(): ViewManagerDelegate<MeasureCameraHostView> = delegate

  override fun getName() = NAME

  override fun createViewInstance(context: ThemedReactContext) = MeasureCameraHostView(context, context)

  @ReactProp(name = "active")
  override fun setActive(view: MeasureCameraHostView, value: Boolean) = view.setActive(value)

  companion object {
    const val NAME = "MeasureCameraView"
  }
}
