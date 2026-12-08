package com.polecheck.scan

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.Log
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs
import android.view.ScaleGestureDetector
import android.view.Surface
import android.widget.FrameLayout
import com.facebook.react.bridge.ReactContext
import com.facebook.react.module.annotations.ReactModule
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import com.facebook.react.uimanager.ViewManagerDelegate
import com.facebook.react.uimanager.annotations.ReactProp
import com.facebook.react.viewmanagers.PointCloudViewManagerDelegate
import com.facebook.react.viewmanagers.PointCloudViewManagerInterface
import com.facebook.react.viewmanagers.ScanViewManagerDelegate
import com.facebook.react.viewmanagers.ScanViewManagerInterface
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

// ======================= Live scan view =======================

@SuppressLint("ViewConstructor")
class ScanHostView(context: Context, private val reactContext: ReactContext) : FrameLayout(context) {
  private val gl = GLSurfaceView(context).apply {
    preserveEGLContextOnPause = true
    setEGLContextClientVersion(2)
    setEGLConfigChooser(8, 8, 8, 8, 16, 0)
    setRenderer(ScanController)
    renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
  }
  private var active = false
  private var running = false

  init { addView(gl, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }

  fun setActive(v: Boolean) { active = v; sync() }

  override fun onAttachedToWindow() { super.onAttachedToWindow(); sync() }

  override fun onDetachedFromWindow() {
    super.onDetachedFromWindow()
    if (running) { gl.onPause(); ScanController.destroy(); running = false }
  }

  private fun sync() {
    if (active && isAttachedToWindow && !running) {
      ScanController.displayRotationValue = display?.rotation ?: Surface.ROTATION_0
      if (ScanController.resume(reactContext.currentActivity ?: context)) {
        gl.onResume()
        running = true
      }
    } else if (!active && running) {
      gl.onPause()
      ScanController.pause()
      running = false
    }
  }
}

@ReactModule(name = ScanViewManager.NAME)
class ScanViewManager : SimpleViewManager<ScanHostView>(), ScanViewManagerInterface<ScanHostView> {
  private val delegate = ScanViewManagerDelegate(this)
  override fun getDelegate(): ViewManagerDelegate<ScanHostView> = delegate
  override fun getName() = NAME
  override fun createViewInstance(c: ThemedReactContext) = ScanHostView(c, c)

  @ReactProp(name = "active")
  override fun setActive(view: ScanHostView, value: Boolean) = view.setActive(value)

  companion object { const val NAME = "ScanView" }
}

// ======================= Saved-cloud viewer =======================

/** Orbit viewer for the PLY files written by PointFusion (Z up). Drag = rotate, pinch = zoom. */
class CloudRenderer : GLSurfaceView.Renderer {
  @Volatile var pending: File? = null
  private var xyz: FloatBuffer? = null
  private var rgba: ByteBuffer? = null
  /** Per-object colours; when set, drawn instead of the gold height shading. */
  @Volatile var objectRgba: ByteBuffer? = null
  /** Loaded points (Z-up) for segmentation; null until the file has loaded. */
  fun cloud(): Pair<FloatBuffer, Int>? = xyz?.let { it to n }
  private var n = 0
  private var grid: FloatBuffer? = null
  private var gridCount = 0
  private val center = FloatArray(3)
  private var radius = 1f
  private var program = 0
  private val proj = FloatArray(16)
  private val view = FloatArray(16)
  private val mvp = FloatArray(16)
  private var aspect = 1f

  @Volatile var yaw = (-PI / 2).toFloat()
  @Volatile var pitch = 0.35f
  @Volatile var zoom = 1f

  override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
    GLES20.glClearColor(0.04f, 0.07f, 0.13f, 1f)
    GLES20.glEnable(GLES20.GL_DEPTH_TEST)
    program = Gl.program(Gl.POINTS_VS, Gl.POINTS_FS)
  }

  /** Camera of the last rendered frame, for the 2D measurement overlay and tap picking. */
  @Volatile var snapshot: FloatArray? = null
  @Volatile var viewW = 0
  @Volatile var viewH = 0
  var onFramed: (() -> Unit)? = null

  override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
    GLES20.glViewport(0, 0, w, h)
    aspect = w.toFloat() / max(1, h)
    viewW = w
    viewH = h
  }

  /**
   * Returns the cloud point under screen position (sx, sy) of the last frame, or null.
   * Prefers the point nearest the camera within a tight radius (so taps hit the visible
   * surface, not points behind it), else the nearest-on-screen point within a looser radius.
   */
  fun pick(sx: Float, sy: Float): FloatArray? {
    val pts = xyz ?: return null
    val m = snapshot ?: return null
    val w = viewW.toFloat()
    val h = viewH.toFloat()
    val count = n
    val tight = 18f * 18f
    val loose = 48f * 48f
    var bestTight = -1
    var bestTightW = Float.MAX_VALUE
    var bestLoose = -1
    var bestLooseD = Float.MAX_VALUE
    for (i in 0 until count) {
      val x = pts.get(i * 3)
      val y = pts.get(i * 3 + 1)
      val z = pts.get(i * 3 + 2)
      val cw = m[3] * x + m[7] * y + m[11] * z + m[15]
      if (cw <= 0f) continue
      val px = ((m[0] * x + m[4] * y + m[8] * z + m[12]) / cw * 0.5f + 0.5f) * w
      val py = (0.5f - (m[1] * x + m[5] * y + m[9] * z + m[13]) / cw * 0.5f) * h
      val d2 = (px - sx) * (px - sx) + (py - sy) * (py - sy)
      if (d2 < tight && cw < bestTightW) { bestTightW = cw; bestTight = i }
      if (d2 < loose && d2 < bestLooseD) { bestLooseD = d2; bestLoose = i }
    }
    val i = if (bestTight >= 0) bestTight else bestLoose
    if (i < 0) return null
    return floatArrayOf(pts.get(i * 3), pts.get(i * 3 + 1), pts.get(i * 3 + 2))
  }

  override fun onDrawFrame(gl: GL10?) {
    pending?.let { pending = null; load(it) }
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
    val pts = xyz ?: return
    val dist = radius * 2.6f * zoom
    val ex = center[0] + dist * cos(pitch) * cos(yaw)
    val ey = center[1] + dist * cos(pitch) * sin(yaw)
    val ez = center[2] + dist * sin(pitch)
    Matrix.perspectiveM(proj, 0, 50f, aspect, dist * 0.01f, dist * 20f)
    Matrix.setLookAtM(view, 0, ex, ey, ez, center[0], center[1], center[2], 0f, 0f, 1f)
    Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
    GLES20.glUseProgram(program)
    GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "u_Mvp"), 1, false, mvp, 0)
    val aPos = GLES20.glGetAttribLocation(program, "a_Pos")
    val aCol = GLES20.glGetAttribLocation(program, "a_Color")
    GLES20.glEnableVertexAttribArray(aPos)

    // 1 m ground grid at the cloud's lowest point, for scale.
    grid?.let { g ->
      GLES20.glDisableVertexAttribArray(aCol)
      GLES20.glVertexAttrib4f(aCol, 0.35f, 0.42f, 0.55f, 1f)
      g.position(0)
      GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, g)
      GLES20.glDrawArrays(GLES20.GL_LINES, 0, gridCount)
    }
    GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "u_Size"), 4f)
    GLES20.glEnableVertexAttribArray(aCol)
    val cols = objectRgba ?: rgba!!
    pts.position(0); cols.position(0)
    GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, pts)
    GLES20.glVertexAttribPointer(aCol, 4, GLES20.GL_UNSIGNED_BYTE, true, 0, cols)
    GLES20.glDrawArrays(GLES20.GL_POINTS, 0, n)
    GLES20.glDisableVertexAttribArray(aPos)
    GLES20.glDisableVertexAttribArray(aCol)
    snapshot = mvp.copyOf()
    onFramed?.invoke()
  }

  private fun load(file: File) {
    try {
      DataInputStream(BufferedInputStream(FileInputStream(file), 1 shl 16)).use { input ->
        var count = 0
        while (true) {
          val line = readLine(input)
          if (line.startsWith("element vertex")) count = line.split(" ").last().toInt()
          if (line == "end_header") break
        }
        val raw = ByteArray(count * 15)
        input.readFully(raw)
        val src = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val p = ByteBuffer.allocateDirect(count * 12).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val c = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder())
        val mn = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        val mx = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (i in 0 until count) {
          for (k in 0..2) {
            val v = src.float
            p.put(v)
            if (v < mn[k]) mn[k] = v
            if (v > mx[k]) mx[k] = v
          }
          src.position(src.position() + 3) // file colour ignored: viewer renders gold
        }
        // Gold (#FFD700) shaded by height (darker at the bottom, brighter at the top) so the
        // 3D shape stays readable even though every point has the same colour.
        val zLo = mn[2]
        val zSpan = max(1e-3f, mx[2] - mn[2])
        for (i in 0 until count) {
          val shade = 0.45f + 0.55f * ((p.get(i * 3 + 2) - zLo) / zSpan)
          c.put((255 * shade).toInt().toByte()).put((215 * shade).toInt().toByte()).put(0).put(255.toByte())
        }
        p.position(0); c.position(0)
        xyz = p; rgba = c; n = count; objectRgba = null
        for (k in 0..2) center[k] = (mn[k] + mx[k]) / 2
        radius = max(0.5f, sqrt((mx[0] - mn[0]).let { it * it } + (mx[1] - mn[1]).let { it * it } + (mx[2] - mn[2]).let { it * it }) / 2)
        buildGrid(mn[2])
      }
    } catch (e: Exception) {
      Log.e("CloudRenderer", "load failed", e)
      xyz = null; n = 0
    }
  }

  private fun buildGrid(z: Float) {
    val half = ceil(radius).toInt().coerceAtMost(25)
    val lines = ArrayList<Float>()
    val cx = Math.round(center[0]).toFloat()
    val cy = Math.round(center[1]).toFloat()
    for (i in -half..half) {
      lines += listOf(cx + i, cy - half, z, cx + i, cy + half, z)
      lines += listOf(cx - half, cy + i, z, cx + half, cy + i, z)
    }
    gridCount = lines.size / 3
    grid = ByteBuffer.allocateDirect(lines.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
      put(lines.toFloatArray()); position(0)
    }
  }

  private fun readLine(input: DataInputStream): String {
    val sb = StringBuilder()
    while (true) {
      val b = input.read()
      if (b < 0 || b == '\n'.code) break
      sb.append(b.toChar())
    }
    return sb.toString().trim()
  }
}

/** A point-to-point measurement in file coordinates (metres, Z up). */
data class Measurement(val a: FloatArray, val b: FloatArray) {
  val dx get() = b[0] - a[0]
  val dy get() = b[1] - a[1]
  val dz get() = b[2] - a[2]
  val distance get() = sqrt(dx * dx + dy * dy + dz * dz)
  val horizontal get() = sqrt(dx * dx + dy * dy)
  val vertical get() = abs(dz)

  fun toJson(): JSONObject = JSONObject()
    .put("a", JSONArray(a.map { it.toDouble() }))
    .put("b", JSONArray(b.map { it.toDouble() }))
    .put("distanceM", distance.toDouble())
    .put("verticalM", vertical.toDouble())
    .put("horizontalM", horizontal.toDouble())
}

@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class CloudHostView(context: Context) : FrameLayout(context) {
  private val renderer = CloudRenderer()
  private val gl = GLSurfaceView(context).apply {
    setEGLContextClientVersion(2)
    setEGLConfigChooser(8, 8, 8, 8, 16, 0)
    setRenderer(renderer)
    renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
  }
  private val overlay = MeasureOverlay(context)
  private val picker = Executors.newSingleThreadExecutor()

  // Measurement state (UI thread only).
  val measurements = java.util.concurrent.CopyOnWriteArrayList<Measurement>() // read by the JS thread
  var pendingPoint: FloatArray? = null
    private set
  var measureMode = false
  var units = "m"
    set(v) { field = if (v == "cm") "cm" else "m"; overlay.invalidate() }
  private var measureFile: File? = null

  private var lastX = 0f
  private var lastY = 0f
  private var downX = 0f
  private var downY = 0f
  private var downTime = 0L
  private var multiTouch = false
  private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
    override fun onScale(d: ScaleGestureDetector): Boolean {
      renderer.zoom = (renderer.zoom / d.scaleFactor).coerceIn(0.05f, 6f)
      gl.requestRender()
      return true
    }
  })

  init {
    addView(gl, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    addView(overlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    renderer.onFramed = { overlay.postInvalidate() }
    gl.setOnTouchListener { _, e ->
      parent?.requestDisallowInterceptTouchEvent(true)
      scale.onTouchEvent(e)
      when (e.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          lastX = e.x; lastY = e.y; downX = e.x; downY = e.y
          downTime = e.eventTime; multiTouch = false
        }
        MotionEvent.ACTION_POINTER_DOWN -> multiTouch = true
        MotionEvent.ACTION_MOVE -> if (!scale.isInProgress && e.pointerCount == 1) {
          renderer.yaw -= (e.x - lastX) * 0.008f
          renderer.pitch = (renderer.pitch + (e.y - lastY) * 0.008f).coerceIn(-1.5f, 1.5f)
          lastX = e.x; lastY = e.y
          gl.requestRender()
        }
        MotionEvent.ACTION_POINTER_UP -> { lastX = e.x; lastY = e.y }
        MotionEvent.ACTION_UP -> {
          val moved = abs(e.x - downX) + abs(e.y - downY)
          val isTap = !multiTouch && moved < 24f && e.eventTime - downTime < 400
          if (isTap && measureMode) pickAt(e.x, e.y)
        }
      }
      true
    }
  }

  private fun pickAt(x: Float, y: Float) {
    picker.execute {
      val p = renderer.pick(x, y) ?: return@execute
      post {
        val first = pendingPoint
        if (first == null) {
          pendingPoint = p
        } else {
          measurements += Measurement(first, p)
          pendingPoint = null
          persist()
        }
        overlay.invalidate()
      }
    }
  }

  fun undo() {
    if (pendingPoint != null) pendingPoint = null
    else if (measurements.isNotEmpty()) { measurements.removeAt(measurements.size - 1); persist() }
    overlay.invalidate()
  }

  fun clearMeasurements() {
    pendingPoint = null
    measurements.clear()
    persist()
    overlay.invalidate()
  }

  // ---- object colouring ----
  @Volatile private var segStatus = "idle" // idle | running | done | error
  @Volatile private var segJson: JSONArray = JSONArray()
  @Volatile private var segResult: Segmenter.Result? = null
  private var sourceBase: String? = null

  var colorMode = "gold"
    set(v) {
      field = if (v == "objects") "objects" else "gold"
      if (field == "gold") { renderer.objectRgba = null; gl.requestRender() } else applyObjects()
    }

  private fun applyObjects() {
    segResult?.let { r ->
      renderer.cloud()?.let { (pts, n) -> renderer.objectRgba = Segmenter.colours(pts, n, r) }
      gl.requestRender(); return
    }
    if (segStatus == "running") return
    segStatus = "running"
    picker.execute {
      try {
        // The file may still be loading on the GL thread; wait briefly for it.
        var cloud = renderer.cloud()
        var waited = 0
        while (cloud == null && waited < 100) { Thread.sleep(50); waited++; cloud = renderer.cloud() }
        val (pts, n) = cloud ?: throw IllegalStateException("cloud not loaded")
        val r = Segmenter.run(pts, n)
        val cols = Segmenter.colours(pts, n, r)
        sourceBase?.let { Segmenter.save(it, pts, n, r) }
        segResult = r
        segJson = JSONArray(r.segments.map { it.toJson() })
        segStatus = "done"
        post {
          if (colorMode == "objects") { renderer.objectRgba = cols; gl.requestRender() }
        }
      } catch (e: Exception) {
        Log.e("CloudHostView", "segmentation failed", e)
        segStatus = "error"
      }
    }
  }

  fun segmentsJson(): String = JSONObject().put("status", segStatus).put("segments", segJson).toString()

  fun measurementsJson(): String = JSONObject()
    .put("pending", pendingPoint != null)
    .put("items", JSONArray(measurements.map { it.toJson() }))
    .toString()

  private fun persist() {
    val f = measureFile ?: return
    try {
      if (measurements.isEmpty()) { f.delete(); return }
      f.writeText(
        JSONObject()
          .put("units", "metres")
          .put("frame", "Z up, same coordinates as the .pcd/.ply")
          .put("measurements", JSONArray(measurements.map { it.toJson() }))
          .toString(2),
      )
    } catch (e: Exception) {
      Log.w("CloudHostView", "could not save measurements", e)
    }
  }

  private fun loadMeasurements(f: File) {
    measurements.clear()
    pendingPoint = null
    if (!f.exists()) return
    try {
      val arr = JSONObject(f.readText()).getJSONArray("measurements")
      for (i in 0 until arr.length()) {
        val o = arr.getJSONObject(i)
        val a = o.getJSONArray("a")
        val b = o.getJSONArray("b")
        measurements += Measurement(
          FloatArray(3) { a.getDouble(it).toFloat() },
          FloatArray(3) { b.getDouble(it).toFloat() },
        )
      }
    } catch (e: Exception) {
      Log.w("CloudHostView", "could not read measurements", e)
    }
  }

  fun setSource(path: String?) {
    if (path.isNullOrBlank()) return
    val file = File(path.removePrefix("file://"))
    sourceBase = file.path.removeSuffix(".ply")
    segResult = null; segJson = JSONArray(); segStatus = "idle"
    renderer.pending = file
    measureFile = File(file.path.removeSuffix(".ply") + ".measurements.json").also { loadMeasurements(it) }
    gl.requestRender()
  }

  override fun onAttachedToWindow() { super.onAttachedToWindow(); current = this; gl.onResume() }
  override fun onDetachedFromWindow() {
    if (current === this) current = null
    gl.onPause()
    super.onDetachedFromWindow()
  }

  /** Draws measurement lines, endpoints and distance labels on top of the GL view. */
  private inner class MeasureOverlay(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(34, 211, 238); strokeWidth = 3f * density; style = Paint.Style.STROKE
      strokeCap = Paint.Cap.ROUND
    }
    private val dotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val dotRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(34, 211, 238); style = Paint.Style.STROKE; strokeWidth = 2.5f * density
    }
    private val pill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 15, 23, 42) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 14f * density; isFakeBoldText = true }
    private val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(203, 213, 225); textSize = 11f * density }
    private val tmp = FloatArray(2)

    init { setWillNotDraw(false) }

    private fun len(m: Float, unit: Boolean = true): String =
      (if (units == "cm") "%.1f".format(m * 100) else "%.2f".format(m)) + if (unit) " $units" else ""

    /** Projects a 3D point with the last frame's camera; false if it's behind the camera. */
    private fun project(p: FloatArray, m: FloatArray): Boolean {
      val cw = m[3] * p[0] + m[7] * p[1] + m[11] * p[2] + m[15]
      if (cw <= 0f) return false
      tmp[0] = ((m[0] * p[0] + m[4] * p[1] + m[8] * p[2] + m[12]) / cw * 0.5f + 0.5f) * width
      tmp[1] = (0.5f - (m[1] * p[0] + m[5] * p[1] + m[9] * p[2] + m[13]) / cw * 0.5f) * height
      return true
    }

    override fun onDraw(canvas: Canvas) {
      val m = renderer.snapshot ?: return
      val r = 6f * density
      measurements.forEachIndexed { idx, ms ->
        if (!project(ms.a, m)) return@forEachIndexed
        val ax = tmp[0]; val ay = tmp[1]
        if (!project(ms.b, m)) return@forEachIndexed
        val bx = tmp[0]; val by = tmp[1]
        canvas.drawLine(ax, ay, bx, by, line)
        canvas.drawCircle(ax, ay, r, dotFill); canvas.drawCircle(ax, ay, r, dotRing)
        canvas.drawCircle(bx, by, r, dotFill); canvas.drawCircle(bx, by, r, dotRing)
        val main = "M${idx + 1}  ${len(ms.distance)}"
        val detail = "↕ ${len(ms.vertical, false)}  ↔ ${len(ms.horizontal, false)}"
        val tw = max(text.measureText(main), sub.measureText(detail))
        val cx = (ax + bx) / 2
        val cy = (ay + by) / 2
        val pad = 6f * density
        canvas.drawRoundRect(
          RectF(cx - tw / 2 - pad, cy - text.textSize - pad, cx + tw / 2 + pad, cy + sub.textSize + pad * 1.2f),
          8f * density, 8f * density, pill,
        )
        canvas.drawText(main, cx - text.measureText(main) / 2, cy - 2f * density, text)
        canvas.drawText(detail, cx - sub.measureText(detail) / 2, cy + sub.textSize, sub)
      }
      pendingPoint?.let { p ->
        if (project(p, m)) {
          canvas.drawCircle(tmp[0], tmp[1], r * 1.4f, dotRing)
          canvas.drawCircle(tmp[0], tmp[1], r * 0.7f, dotFill)
        }
      }
    }
  }

  companion object {
    /** The viewer currently on screen (the JS module's measure commands act on it). */
    @Volatile var current: CloudHostView? = null
  }
}

@ReactModule(name = PointCloudViewManager.NAME)
class PointCloudViewManager : SimpleViewManager<CloudHostView>(), PointCloudViewManagerInterface<CloudHostView> {
  private val delegate = PointCloudViewManagerDelegate(this)
  override fun getDelegate(): ViewManagerDelegate<CloudHostView> = delegate
  override fun getName() = NAME
  override fun createViewInstance(c: ThemedReactContext) = CloudHostView(c)

  @ReactProp(name = "source")
  override fun setSource(view: CloudHostView, value: String?) = view.setSource(value)

  @ReactProp(name = "measureMode")
  override fun setMeasureMode(view: CloudHostView, value: Boolean) { view.measureMode = value }

  @ReactProp(name = "colorMode")
  override fun setColorMode(view: CloudHostView, value: String?) { view.colorMode = value ?: "gold" }

  @ReactProp(name = "units")
  override fun setUnits(view: CloudHostView, value: String?) { view.units = value ?: "m" }

  companion object { const val NAME = "PointCloudView" }
}
