package com.polecheck.measure

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.effects.OverlayEffect
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Live measurement camera (singleton shared by the view and the JS module).
 *
 *   camera ─┬─ Preview ──────┐
 *           ├─ VideoCapture ─┴─ OverlayEffect draws measurements into BOTH (what you see is what's recorded)
 *           └─ ImageAnalysis ── YOLO-World pole detector → edge line-fit → tilt via gravity sensor
 */
object MeasurePipeline : SensorEventListener {
  private const val TAG = "MeasurePipeline"
  private const val TILT_WARN = 3.0
  private const val TILT_CRITICAL = 7.0

  // ---------- shared state (written by analysis / sensors / JS, read by the overlay) ----------
  data class Result(
    val box: PoleDetector.Box?,
    val axisN: DoubleArray?, // base u,v, top u,v normalised to the upright analysis frame
    val plumbN: DoubleArray?, // end point of the true-vertical line from the base, normalised
    val tiltDeg: Double?,
    val atMs: Long,
  )

  @Volatile private var result: Result? = null
  @Volatile private var gravity: FloatArray? = null
  @Volatile private var smoothTilt: Double? = null
  @Volatile var aiFps = 0.0
    private set
  @Volatile var poleId: String = ""
  /**
   * Clean recording for 3D reconstruction: draw NOTHING into the video. Burned-in text/boxes stay
   * fixed on screen while the scene moves, which breaks photogrammetry (COLMAP) camera solving.
   */
  @Volatile var cleanMode = false
  @Volatile var lat = Double.NaN
  @Volatile var lng = Double.NaN
  @Volatile var accuracy = Double.NaN
  @Volatile var lastError: String? = null
    private set

  private var detector: PoleDetector? = null
  val modelLoaded get() = detector?.isLoaded == true
  val modelError get() = detector?.loadError

  // ---------- camera ----------
  private var provider: ProcessCameraProvider? = null
  private var group: UseCaseGroup? = null
  private var recorder: Recorder? = null
  private var videoCapture: VideoCapture<Recorder>? = null
  private var recording: Recording? = null
  @Volatile var recordingStartMs = 0L
    private set
  val isRecording get() = recording != null
  private var onFinalized: ((String?, String?) -> Unit)? = null

  private var analysisExecutor: ExecutorService? = null
  private var overlayThread: HandlerThread? = null
  private var effect: OverlayEffect? = null
  private var sensorManager: SensorManager? = null

  fun bind(context: Context, owner: LifecycleOwner, previewView: PreviewView) {
    val app = context.applicationContext
    if (detector == null) detector = PoleDetector(app)
    startSensors(app)
    val future = ProcessCameraProvider.getInstance(app)
    future.addListener({
      try {
        val p = future.get()
        provider = p
        unbindOurs()
        val rs43 = ResolutionSelector.Builder()
          .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
          .build()
        val preview = Preview.Builder().setResolutionSelector(rs43).build().also {
          it.surfaceProvider = previewView.surfaceProvider
        }
        val rec = Recorder.Builder()
          .setQualitySelector(QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)))
          .setAspectRatio(AspectRatio.RATIO_4_3)
          .build()
        recorder = rec
        val vc = VideoCapture.withOutput(rec)
        videoCapture = vc
        val analysis = ImageAnalysis.Builder()
          .setResolutionSelector(
            ResolutionSelector.Builder()
              .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
              .setResolutionStrategy(
                ResolutionStrategy(android.util.Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
              )
              .build(),
          )
          .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
          .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
          .build()
        val exec = Executors.newSingleThreadExecutor().also { analysisExecutor = it }
        analysis.setAnalyzer(exec) { proxy ->
          try {
            val rot = proxy.imageInfo.rotationDegrees
            val raw = proxy.toBitmap()
            val upright = if (rot == 0) raw else Bitmap.createBitmap(
              raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(rot.toFloat()) }, true,
            )
            analyze(upright)
          } catch (e: Exception) {
            Log.w(TAG, "analysis failed", e)
          } finally {
            proxy.close()
          }
        }
        val thread = HandlerThread("PoleOverlay").also { it.start(); overlayThread = it }
        val fx = OverlayEffect(
          CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE, 0, Handler(thread.looper),
        ) { t -> lastError = "Overlay: ${t.message}"; Log.e(TAG, "overlay error", t) }
        fx.setOnDrawListener { frame ->
          drawOverlay(frame.overlayCanvas, frame.size.width, frame.size.height, frame.rotationDegrees)
          true
        }
        effect = fx
        val g = UseCaseGroup.Builder()
          .addUseCase(preview).addUseCase(vc).addUseCase(analysis)
          .addEffect(fx)
          .build()
        group = g
        p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, g)
        lastError = null
      } catch (e: Exception) {
        lastError = "Camera: ${e.message}"
        Log.e(TAG, "bind failed", e)
      }
    }, ContextCompat.getMainExecutor(app))
  }

  fun unbind() {
    recording?.stop()
    unbindOurs()
    effect?.close(); effect = null
    analysisExecutor?.shutdown(); analysisExecutor = null
    overlayThread?.quitSafely(); overlayThread = null
    sensorManager?.unregisterListener(this); sensorManager = null
    result = null
    smoothTilt = null
  }

  private fun unbindOurs() {
    val g = group ?: return
    provider?.unbind(*g.useCases.toTypedArray())
    group = null
  }

  // ---------- recording ----------
  @SuppressLint("MissingPermission") // no audio is recorded
  fun startRecording(context: Context): String? {
    val rec = recorder ?: return "Camera not ready"
    if (recording != null) return "Already recording"
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val kind = if (cleanMode) "3D" else "measure"
    val name = "PoleCheck_${kind}_${poleId.ifBlank { "pole" }}_$stamp".replace(Regex("[^A-Za-z0-9_-]"), "_")
    val cv = ContentValues().apply {
      put(MediaStore.Video.Media.DISPLAY_NAME, name)
      put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/PoleCheck")
    }
    val out = MediaStoreOutputOptions.Builder(context.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
      .setContentValues(cv)
      .build()
    recordingStartMs = System.currentTimeMillis()
    recording = rec.prepareRecording(context, out).start(ContextCompat.getMainExecutor(context)) { ev ->
      if (ev is VideoRecordEvent.Finalize) {
        recording = null
        val cb = onFinalized
        onFinalized = null
        if (ev.hasError() && ev.error != VideoRecordEvent.Finalize.ERROR_NONE) {
          cb?.invoke(null, "Recording error ${ev.error}: ${ev.cause?.message ?: ""}")
        } else {
          cb?.invoke(ev.outputResults.outputUri.toString(), null)
        }
      }
    }
    return null
  }

  fun stopRecording(done: (uri: String?, error: String?) -> Unit) {
    val r = recording ?: return done(null, "Not recording")
    onFinalized = done
    r.stop()
  }

  // ---------- sensors ----------
  private fun startSensors(context: Context) {
    if (sensorManager != null) return
    val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    val s = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
    sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
    sensorManager = sm
  }

  override fun onSensorChanged(e: SensorEvent) {
    val g = gravity
    val k = 0.2f
    gravity = if (g == null) floatArrayOf(e.values[0], e.values[1], e.values[2])
    else floatArrayOf(g[0] + (e.values[0] - g[0]) * k, g[1] + (e.values[1] - g[1]) * k, g[2] + (e.values[2] - g[2]) * k)
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

  // ---------- analysis ----------
  private var lastAnalyzeMs = 0L
  private var lastSeenMs = 0L

  private fun analyze(bmp: Bitmap) {
    val det = detector ?: return
    val now = System.currentTimeMillis()
    if (lastAnalyzeMs > 0) aiFps = aiFps * 0.8 + 0.2 * (1000.0 / max(1L, now - lastAnalyzeMs))
    lastAnalyzeMs = now
    if (!det.isLoaded) { result = null; return }

    val boxes = det.detect(bmp)
    // Prefer the most confident pole near the horizontal centre (that's what the worker is aiming at).
    val box = boxes.maxByOrNull { it.score * (1.0f - abs((it.l + it.r) / 2 - 0.5f)) }
    if (box == null) {
      if (now - lastSeenMs > 1000) smoothTilt = null
      result = Result(null, null, null, null, now)
      return
    }
    lastSeenMs = now
    val axis = PoleDetector.fitAxis(bmp, box)
    var tilt: Double? = null
    var axisN: DoubleArray? = null
    var plumbN: DoubleArray? = null
    if (axis != null) {
      val cam = TiltMath.camFor(bmp.width, bmp.height)
      val g = gravity
      tilt = TiltMath.poleTiltDeg(axis.bu, axis.bv, axis.tu, axis.tv, g, cam)
      val (ux, uy) = TiltMath.plumbDirectionAt(g, axis.bu, axis.bv, cam)
      val len = axis.bv - axis.tv
      val w = bmp.width.toDouble()
      val h = bmp.height.toDouble()
      axisN = doubleArrayOf(axis.bu / w, axis.bv / h, axis.tu / w, axis.tv / h)
      plumbN = doubleArrayOf((axis.bu + ux * len) / w, (axis.bv + uy * len) / h)
    }
    if (tilt != null) {
      val s = smoothTilt
      smoothTilt = if (s == null) tilt else s + (tilt - s) * 0.3
    }
    result = Result(box, axisN, plumbN, smoothTilt.takeIf { tilt != null }, now)
  }

  /** Snapshot for JS polling. */
  fun state(): Map<String, Any?> {
    val r = result
    val fresh = r != null && System.currentTimeMillis() - r.atMs < 1500
    return mapOf(
      "modelLoaded" to modelLoaded,
      "modelError" to modelError,
      "recording" to isRecording,
      "seconds" to if (isRecording) (System.currentTimeMillis() - recordingStartMs) / 1000.0 else 0.0,
      "detected" to (fresh && r?.box != null),
      "confidence" to if (fresh) r?.box?.score?.toDouble() else null,
      "tiltDeg" to if (fresh) r?.tiltDeg else null,
      "aiFps" to aiFps,
      "error" to lastError,
    )
  }

  // ---------- overlay (drawn into preview + recorded video) ----------
  private val paintBox = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.rgb(250, 204, 21) }
  private val paintPole = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.rgb(249, 115, 22); strokeCap = Paint.Cap.ROUND }
  private val paintPlumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.rgb(34, 211, 238) }
  private val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; isFakeBoldText = true }
  private val paintBand = Paint().apply { color = Color.argb(150, 0, 0, 0) }
  private val paintChip = Paint(Paint.ANTI_ALIAS_FLAG)
  private val clock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

  private fun drawOverlay(canvas: android.graphics.Canvas, bw: Int, bh: Int, rotation: Int) {
    canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
    if (cleanMode) return
    // Work in upright (portrait) coordinates; map them onto the sensor-oriented buffer.
    val toUpright = Matrix().apply { postRotate(rotation.toFloat()) }
    val rect = RectF(0f, 0f, bw.toFloat(), bh.toFloat())
    toUpright.mapRect(rect)
    toUpright.postTranslate(-rect.left, -rect.top)
    val toBuffer = Matrix().also { toUpright.invert(it) }
    canvas.save()
    canvas.concat(toBuffer)
    val w = rect.width()
    val h = rect.height()
    val u = w / 100f // 1% of width — scales everything with resolution

    paintText.textSize = 3.4f * u
    paintBox.strokeWidth = 0.5f * u
    paintPole.strokeWidth = 1.0f * u
    paintPlumb.strokeWidth = 0.7f * u
    paintPlumb.pathEffect = DashPathEffect(floatArrayOf(2.5f * u, 1.8f * u), 0f)

    val r = result?.takeIf { System.currentTimeMillis() - it.atMs < 1500 }
    val box = r?.box
    if (box != null) {
      canvas.drawRect(box.l * w, box.t * h, box.r * w, box.b * h, paintBox)
      canvas.drawText("${box.label} ${(box.score * 100).toInt()}%", box.l * w, box.t * h - 1.2f * u, paintText)
    }
    val a = r?.axisN
    val pl = r?.plumbN
    if (a != null && pl != null) {
      canvas.drawLine((a[0] * w).toFloat(), (a[1] * h).toFloat(), (pl[0] * w).toFloat(), (pl[1] * h).toFloat(), paintPlumb)
      canvas.drawLine((a[0] * w).toFloat(), (a[1] * h).toFloat(), (a[2] * w).toFloat(), (a[3] * h).toFloat(), paintPole)
    }
    val tilt = r?.tiltDeg
    if (tilt != null) {
      val mag = abs(tilt)
      paintChip.color = when {
        mag >= TILT_CRITICAL -> Color.rgb(185, 28, 28)
        mag >= TILT_WARN -> Color.rgb(194, 65, 12)
        else -> Color.rgb(21, 128, 61)
      }
      val label = "TILT %.1f° %s".format(mag, if (tilt > 0.05) "→" else if (tilt < -0.05) "←" else "")
      val big = paintText.textSize
      paintText.textSize = 5.5f * u
      val tw = paintText.measureText(label)
      val x = min(max(((a?.get(2) ?: 0.5) * w).toFloat() - tw / 2, 2 * u), w - tw - 2 * u)
      val y = max(((a?.get(3) ?: 0.3) * h).toFloat() - 4 * u, 22 * u)
      canvas.drawRoundRect(x - 1.5f * u, y - 5.5f * u, x + tw + 1.5f * u, y + 1.8f * u, u, u, paintChip)
      canvas.drawText(label, x, y, paintText)
      paintText.textSize = big
    } else if (box == null) {
      val msg = if (detector?.isLoaded == true) "Point the camera at a pole" else (modelError ?: "AI model not loaded")
      canvas.drawText(msg, (w - paintText.measureText(msg)) / 2, h / 2, paintText)
    }

    // Header band: when / where / which pole.
    canvas.drawRect(0f, 0f, w, 16f * u, paintBand)
    val line = 4.6f * u
    canvas.drawText("PoleCheck  ${clock.format(Date())}", 2 * u, 1.2f * line, paintText)
    val gps = if (lat.isNaN()) "GPS: no fix" else "%.6f, %.6f  ±%.0f m".format(lat, lng, accuracy)
    canvas.drawText(gps, 2 * u, 2.2f * line, paintText)
    if (poleId.isNotBlank()) canvas.drawText("Pole $poleId", 2 * u, 3.2f * line, paintText)
    if (isRecording) {
      val secs = (System.currentTimeMillis() - recordingStartMs) / 1000
      val rec = "● REC %02d:%02d".format(secs / 60, secs % 60)
      paintText.color = Color.rgb(248, 113, 113)
      canvas.drawText(rec, w - paintText.measureText(rec) - 2 * u, 1.2f * line, paintText)
      paintText.color = Color.WHITE
    }

    // Footer band: phone attitude + method, so a reviewer knows how the number was produced.
    canvas.drawRect(0f, h - 10f * u, w, h, paintBand)
    val ang = TiltMath.deviceAngles(gravity)
    val att = if (ang == null) "Gravity sensor unavailable" else "Phone roll %.1f°  pitch %.0f°".format(ang.first, ang.second)
    canvas.drawText(att, 2 * u, h - 5.6f * u, paintText)
    canvas.drawText("AI: YOLO-World zero-shot · tilt: edge fit + gravity", 2 * u, h - 1.6f * u, paintText)
    canvas.restore()
  }
}
