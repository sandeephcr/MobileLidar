package com.polecheck.scan

import android.content.Context
import android.media.Image
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.Log
import android.view.Surface
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs

/**
 * Live ARCore scan (singleton shared by ScanView and the JS module).
 *
 * Each depth frame (ARCore "raw depth": sparse but accurate, with per-pixel confidence) is
 * back-projected through the camera intrinsics, transformed by the camera pose into the
 * gravity-aligned metric world frame, coloured from the camera image, and fused into PointFusion.
 * Phones without Depth API support fall back to ARCore's sparse feature points.
 */
object ScanController : GLSurfaceView.Renderer {
  private const val TAG = "ScanController"
  /**
   * Dense mode uses ARCore's full depth image (a value for every pixel) instead of raw depth
   * (only high-confidence pixels, very sparse). Edge filtering below removes the "flying pixels"
   * that full depth smears between foreground and background.
   */
  private const val DENSE = true
  private const val MIN_CONFIDENCE = 60 // 0..255, raw mode only
  private const val MIN_DEPTH_MM = 200
  private const val MAX_DEPTH_MM = 5000 // phone depth gets unreliable beyond ~5 m
  /** Max depth jump to a neighbouring pixel, as a fraction of depth, before a pixel counts as an edge. */
  private const val EDGE_RATIO = 0.03f

  /** Point colour. Gold (#FFD700) by default; set USE_CAMERA_COLOUR = true for true camera RGB. */
  private const val USE_CAMERA_COLOUR = false
  private const val GOLD_R = 255
  private const val GOLD_G = 215
  private const val GOLD_B = 0

  /** Close-up: ARCore depth, 1 cm voxels. Street: AI depth to ~25 m, 3 cm voxels. */
  @Volatile var fusion = PointFusion()
    private set
  @Volatile var mode = "closeup"
    private set

  fun setMode(m: String) {
    val next = if (m == "street") "street" else "closeup"
    if (next == mode) return
    capturing = false
    mode = next
    // Street: 4 cm voxels, and a voxel must be seen by 2 keyframes to be saved (drops one-off ghosts).
    fusion = if (next == "street") PointFusion(voxel = 0.04f, maxPoints = 3_000_000, minHits = 2, neighbourConfirm = true) else PointFusion()
  }

  // ---- street-mode (AI depth) state ----
  private const val KEYFRAME_MS = 600L
  private const val MAX_RANGE_M = 25f
  private const val AR_FIT_MIN_MM = 300
  private const val AR_FIT_MAX_MM = 4500
  /** Keyframes whose depth fit is worse than this are skipped (they would create ghost layers). */
  private const val MAX_FIT_ERROR = 0.15
  private var depthAi: DepthEstimator? = null
  private val aiExecutor = Executors.newSingleThreadExecutor()
  @Volatile private var aiBusy = false
  private var lastKeyMs = 0L
  private val lastKeyPose = FloatArray(16)
  private var haveKeyPose = false
  @Volatile var aiMs = 0L
    private set
  @Volatile var skippedFrames = 0
    private set
  @Volatile var keyframes = 0
    private set
  /** Median relative error of the AI→ARCore scale fit on near surfaces (quality indicator). */
  @Volatile var fitError = Double.NaN
    private set

  @Volatile var capturing = false
  @Volatile var tracking = "starting"
    private set
  @Volatile var depthSupported = false
    private set
  @Volatile var message: String? = null
    private set
  @Volatile var lat = Double.NaN
  @Volatile var lng = Double.NaN
  @Volatile var accuracy = Double.NaN
  @Volatile var poleId = ""

  private var session: Session? = null
  private var appContext: Context? = null
  private var viewWidth = 0
  private var viewHeight = 0
  private var lastDepthTs = 0L
  private val ioExecutor = Executors.newSingleThreadExecutor()

  // ---------- availability / lifecycle (UI thread) ----------

  fun availability(context: Context): String = when (val a = ArCoreApk.getInstance().checkAvailability(context)) {
    ArCoreApk.Availability.SUPPORTED_INSTALLED -> "supported"
    ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD, ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED -> "needs_install"
    ArCoreApk.Availability.UNKNOWN_CHECKING, ArCoreApk.Availability.UNKNOWN_TIMED_OUT, ArCoreApk.Availability.UNKNOWN_ERROR -> "unknown"
    else -> "unsupported:${a.name}"
  }

  fun resume(context: Context): Boolean {
    appContext = context.applicationContext
    try {
      val s = session ?: Session(context).also { session = it }
      depthSupported = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
      val cfg = Config(s).apply {
        depthMode = if (depthSupported) Config.DepthMode.AUTOMATIC else Config.DepthMode.DISABLED
        focusMode = Config.FocusMode.AUTO
        updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
        planeFindingMode = Config.PlaneFindingMode.DISABLED
        lightEstimationMode = Config.LightEstimationMode.DISABLED
      }
      s.configure(cfg)
      s.resume()
      message = if (depthSupported) null else "This phone has no ARCore Depth: using sparse feature points only"
      return true
    } catch (e: Exception) {
      message = "AR unavailable: ${e.javaClass.simpleName} ${e.message ?: ""}".trim()
      Log.e(TAG, "resume failed", e)
      session?.close(); session = null
      return false
    }
  }

  fun pause() {
    capturing = false
    session?.pause()
  }

  fun destroy() {
    pause()
    session?.close()
    session = null
    tracking = "stopped"
  }

  fun reset() {
    fusion.clear()
    keyframes = 0
    skippedFrames = 0
    haveKeyPose = false
    fitError = Double.NaN
  }

  /** Saves the current cloud; returns metadata JSON (with "base" = path without extension). */
  fun save(done: (JSONObject?, String?) -> Unit) {
    val ctx = appContext ?: return done(null, "Scanner not started")
    if (fusion.count == 0) return done(null, "Nothing captured yet")
    ioExecutor.execute {
      try {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val safeId = poleId.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val base = File(File(ctx.filesDir, "scans"), "scan_${stamp}${if (safeId.isBlank()) "" else "_$safeId"}")
        val meta = JSONObject().apply {
          put("createdAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).format(Date()))
          put("poleId", poleId)
          put(
            "depthMode",
            when {
              mode == "street" -> "ai_depth_anything_v2_small+arcore"
              !depthSupported -> "arcore_feature_points"
              DENSE -> "arcore_full_depth"
              else -> "arcore_raw_depth"
            },
          )
          if (mode == "street") { put("keyframes", keyframes); put("skippedFrames", skippedFrames); if (!fitError.isNaN()) put("aiFitMedianRelError", fitError) }
          if (!lat.isNaN()) put("gps", JSONObject().put("lat", lat).put("lng", lng).put("accuracyM", accuracy))
        }
        val out = fusion.save(base, meta)
        out.put("base", base.path)
        done(out, null)
      } catch (e: Exception) {
        Log.e(TAG, "save failed", e)
        done(null, e.message ?: "Save failed")
      }
    }
  }

  // ---------- GL renderer (GL thread) ----------

  private var bgTexture = 0
  private var bgProgram = 0
  private var ptProgram = 0
  private val ndc = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
  private val ndcBuf: FloatBuffer = direct(ndc)
  private val texBuf: FloatBuffer = direct(FloatArray(8))
  private val proj = FloatArray(16)
  private val view = FloatArray(16)
  private val mvp = FloatArray(16)
  private val pose = FloatArray(16)

  override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
    GLES20.glClearColor(0f, 0f, 0f, 1f)
    val t = IntArray(1)
    GLES20.glGenTextures(1, t, 0)
    bgTexture = t[0]
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, bgTexture)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    bgProgram = Gl.program(
      """
      attribute vec4 a_Pos; attribute vec2 a_Tex; varying vec2 v_Tex;
      void main() { gl_Position = a_Pos; v_Tex = a_Tex; }""",
      """
      #extension GL_OES_EGL_image_external : require
      precision mediump float; uniform samplerExternalOES u_Tex; varying vec2 v_Tex;
      void main() { gl_FragColor = texture2D(u_Tex, v_Tex) * 0.75; }""", // dimmed so points stand out
    )
    ptProgram = Gl.program(Gl.POINTS_VS, Gl.POINTS_FS)
    session?.setCameraTextureName(bgTexture)
  }

  override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
    GLES20.glViewport(0, 0, width, height)
    viewWidth = width
    viewHeight = height
    session?.setDisplayGeometry(displayRotation(), width, height)
  }

  override fun onDrawFrame(gl: GL10?) {
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
    val s = session ?: return
    try {
      s.setCameraTextureName(bgTexture)
      val frame = s.update()
      val camera = frame.camera
      if (frame.hasDisplayGeometryChanged()) {
        frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, ndcBuf, Coordinates2d.TEXTURE_NORMALIZED, texBuf)
      }
      if (frame.timestamp != 0L) drawBackground()
      tracking = when (camera.trackingState) {
        TrackingState.TRACKING -> "tracking"
        TrackingState.PAUSED -> "paused:${camera.trackingFailureReason.name}"
        else -> "stopped"
      }
      if (camera.trackingState != TrackingState.TRACKING) return
      if (capturing && !fusion.isFull) {
        when {
          mode == "street" && depthSupported -> maybeKeyframe(frame)
          depthSupported -> fuseDepth(frame)
          else -> fuseFeaturePoints(frame)
        }
      }
      camera.getProjectionMatrix(proj, 0, 0.05f, 50f)
      camera.getViewMatrix(view, 0)
      Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
      drawPoints()
    } catch (e: Exception) {
      Log.w(TAG, "frame failed", e)
    }
  }

  private fun drawBackground() {
    GLES20.glDisable(GLES20.GL_DEPTH_TEST)
    GLES20.glDepthMask(false)
    GLES20.glUseProgram(bgProgram)
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, bgTexture)
    GLES20.glUniform1i(GLES20.glGetUniformLocation(bgProgram, "u_Tex"), 0)
    val aPos = GLES20.glGetAttribLocation(bgProgram, "a_Pos")
    val aTex = GLES20.glGetAttribLocation(bgProgram, "a_Tex")
    ndcBuf.position(0); texBuf.position(0)
    GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, ndcBuf)
    GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texBuf)
    GLES20.glEnableVertexAttribArray(aPos)
    GLES20.glEnableVertexAttribArray(aTex)
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    GLES20.glDisableVertexAttribArray(aPos)
    GLES20.glDisableVertexAttribArray(aTex)
    GLES20.glDepthMask(true)
  }

  private fun drawPoints() {
    val n = fusion.count
    if (n == 0) return
    GLES20.glEnable(GLES20.GL_DEPTH_TEST)
    GLES20.glUseProgram(ptProgram)
    GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(ptProgram, "u_Mvp"), 1, false, mvp, 0)
    GLES20.glUniform1f(GLES20.glGetUniformLocation(ptProgram, "u_Size"), 6f)
    val aPos = GLES20.glGetAttribLocation(ptProgram, "a_Pos")
    val aCol = GLES20.glGetAttribLocation(ptProgram, "a_Color")
    val xyz = fusion.xyz.also { it.position(0) }
    val rgba = fusion.rgba.also { it.position(0) }
    GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 0, xyz)
    GLES20.glVertexAttribPointer(aCol, 4, GLES20.GL_UNSIGNED_BYTE, true, 0, rgba)
    GLES20.glEnableVertexAttribArray(aPos)
    GLES20.glEnableVertexAttribArray(aCol)
    GLES20.glDrawArrays(GLES20.GL_POINTS, 0, n)
    GLES20.glDisableVertexAttribArray(aPos)
    GLES20.glDisableVertexAttribArray(aCol)
  }

  // ---------- depth → points ----------

  private fun fuseDepth(frame: Frame) {
    val depth: Image
    try {
      depth = if (DENSE) frame.acquireDepthImage16Bits() else frame.acquireRawDepthImage16Bits()
    } catch (_: NotYetAvailableException) {
      return
    }
    depth.use { d ->
      if (d.timestamp == lastDepthTs) return
      lastDepthTs = d.timestamp
      val conf: Image? = if (DENSE) null
      else try { frame.acquireRawDepthConfidenceImage() } catch (_: NotYetAvailableException) { return }
      try {
        val c = conf
        val color = if (!USE_CAMERA_COLOUR) null
        else try { frame.acquireCameraImage() } catch (_: NotYetAvailableException) { null }
        try {
          fusion.beginFrame()
          backProject(frame, d, c, color)
        } finally {
          color?.close()
        }
      } finally {
        conf?.close()
      }
    }
  }

  private fun backProject(frame: Frame, depth: Image, conf: Image?, color: Image?) {
    val dw = depth.width
    val dh = depth.height
    // Depth images are aligned with the GPU camera texture; scale its intrinsics to depth resolution.
    val intr = frame.camera.textureIntrinsics
    val tdim = intr.imageDimensions
    val fx = intr.focalLength[0] * dw / tdim[0]
    val fy = intr.focalLength[1] * dh / tdim[1]
    val cx = intr.principalPoint[0] * dw / tdim[0]
    val cy = intr.principalPoint[1] * dh / tdim[1]
    frame.camera.pose.toMatrix(pose, 0)

    // Map depth-normalised coords → CPU colour image pixels (both sensor-oriented, so it's axis-aligned).
    var ax = 0f; var bx = 0f; var ay = 0f; var by = 0f
    if (color != null) {
      val inBuf = direct(floatArrayOf(0f, 0f, 1f, 1f))
      val outBuf = direct(FloatArray(4))
      frame.transformCoordinates2d(Coordinates2d.TEXTURE_NORMALIZED, inBuf, Coordinates2d.IMAGE_PIXELS, outBuf)
      bx = outBuf.get(0); ax = outBuf.get(2) - bx
      by = outBuf.get(1); ay = outBuf.get(3) - by
    }
    val yPlane = color?.planes?.get(0)
    val uPlane = color?.planes?.get(1)
    val vPlane = color?.planes?.get(2)

    val dPlane = depth.planes[0]
    val dBuf = dPlane.buffer.order(ByteOrder.nativeOrder())
    val dRow = dPlane.rowStride
    val dPix = dPlane.pixelStride
    val cPlane = conf?.planes?.get(0)
    val cBuf = cPlane?.buffer
    val cRow = cPlane?.rowStride ?: 0
    val cPix = cPlane?.pixelStride ?: 0
    fun depthAt(u: Int, v: Int) = dBuf.getShort(v * dRow + u * dPix).toInt() and 0xFFFF

    // Skip the 1-pixel border so every pixel has 4 neighbours for the edge test.
    for (v in 1 until dh - 1) {
      for (u in 1 until dw - 1) {
        if (cBuf != null) {
          val c = cBuf.get(v * cRow + u * cPix).toInt() and 0xFF
          if (c < MIN_CONFIDENCE) continue
        }
        val mm = depthAt(u, v)
        if (mm < MIN_DEPTH_MM || mm > MAX_DEPTH_MM) continue
        // Edge / flying-pixel filter: reject if any neighbour jumps by more than EDGE_RATIO of depth.
        val tol = mm * EDGE_RATIO + 20
        if (abs(depthAt(u - 1, v) - mm) > tol || abs(depthAt(u + 1, v) - mm) > tol ||
          abs(depthAt(u, v - 1) - mm) > tol || abs(depthAt(u, v + 1) - mm) > tol
        ) continue
        val z = mm / 1000f
        // Camera space: x right, y up, looking down −z (ARCore convention).
        val xc = (u - cx) * z / fx
        val yc = -(v - cy) * z / fy
        val zc = -z
        val wx = pose[0] * xc + pose[4] * yc + pose[8] * zc + pose[12]
        val wy = pose[1] * xc + pose[5] * yc + pose[9] * zc + pose[13]
        val wz = pose[2] * xc + pose[6] * yc + pose[10] * zc + pose[14]
        var r = GOLD_R; var g = GOLD_G; var b = GOLD_B
        if (color != null && yPlane != null && uPlane != null && vPlane != null) {
          val px = (bx + ax * (u + 0.5f) / dw).toInt().coerceIn(0, color.width - 1)
          val py = (by + ay * (v + 0.5f) / dh).toInt().coerceIn(0, color.height - 1)
          val yy = yPlane.buffer.get(py * yPlane.rowStride + px * yPlane.pixelStride).toInt() and 0xFF
          val uu = (uPlane.buffer.get((py / 2) * uPlane.rowStride + (px / 2) * uPlane.pixelStride).toInt() and 0xFF) - 128
          val vv = (vPlane.buffer.get((py / 2) * vPlane.rowStride + (px / 2) * vPlane.pixelStride).toInt() and 0xFF) - 128
          r = (yy + 1.402f * vv).toInt().coerceIn(0, 255)
          g = (yy - 0.344f * uu - 0.714f * vv).toInt().coerceIn(0, 255)
          b = (yy + 1.772f * uu).toInt().coerceIn(0, 255)
        }
        fusion.add(wx, wy, wz, r, g, b)
      }
    }
  }

  private fun fuseFeaturePoints(frame: Frame) {
    frame.acquirePointCloud().use { pc ->
      val buf = pc.points // x, y, z, confidence
      while (buf.remaining() >= 4) {
        val x = buf.get(); val y = buf.get(); val z = buf.get(); val conf = buf.get()
        if (conf >= 0.3f) fusion.add(x, y, z, GOLD_R, GOLD_G, GOLD_B)
      }
    }
  }

  // ---------- street mode: AI depth keyframes ----------

  /**
   * GL thread. Every ~0.6 s (and only after the phone has moved/turned a little) grab the camera
   * image + ARCore depth + pose, then hand off to the AI thread so rendering never stalls.
   */
  private fun maybeKeyframe(frame: Frame) {
    if (aiBusy) return
    val now = System.currentTimeMillis()
    if (now - lastKeyMs < KEYFRAME_MS) return
    val ctx = appContext ?: return
    val ai = depthAi
    if (ai == null) {
      aiBusy = true
      message = "Loading depth AI…"
      aiExecutor.execute {
        val est = DepthEstimator(ctx)
        depthAi = est
        message = est.loadError
        aiBusy = false
      }
      return
    }
    if (!ai.isLoaded) return
    val cam = frame.camera
    val pose = FloatArray(16).also { cam.pose.toMatrix(it, 0) }
    if (haveKeyPose) {
      val dx = pose[12] - lastKeyPose[12]; val dy = pose[13] - lastKeyPose[13]; val dz = pose[14] - lastKeyPose[14]
      val moved = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
      val facing = pose[8] * lastKeyPose[8] + pose[9] * lastKeyPose[9] + pose[10] * lastKeyPose[10] // cos(turn)
      if (moved < 0.10f && facing > 0.995f) return // nothing new in view
    }
    val img = try { frame.acquireCameraImage() } catch (_: NotYetAvailableException) { return }
    try {
      val dimg = try { frame.acquireDepthImage16Bits() } catch (_: NotYetAvailableException) { return }
      dimg.use { d ->
        val iw = img.width; val ih = img.height
        // Camera image → model-resolution RGB (nearest neighbour from YUV_420_888).
        val W = DepthEstimator.W; val H = DepthEstimator.H
        val rgb = IntArray(W * H)
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        for (v in 0 until H) {
          val py = ((v + 0.5f) * ih / H).toInt()
          for (u in 0 until W) {
            val px = ((u + 0.5f) * iw / W).toInt()
            val yy = yP.buffer.get(py * yP.rowStride + px * yP.pixelStride).toInt() and 0xFF
            val uu = (uP.buffer.get((py / 2) * uP.rowStride + (px / 2) * uP.pixelStride).toInt() and 0xFF) - 128
            val vv = (vP.buffer.get((py / 2) * vP.rowStride + (px / 2) * vP.pixelStride).toInt() and 0xFF) - 128
            val r = (yy + 1.402f * vv).toInt().coerceIn(0, 255)
            val g = (yy - 0.344f * uu - 0.714f * vv).toInt().coerceIn(0, 255)
            val b = (yy + 1.772f * uu).toInt().coerceIn(0, 255)
            rgb[v * W + u] = (r shl 16) or (g shl 8) or b
          }
        }
        // ARCore metric depth (mm) copy.
        val dw = d.width; val dh = d.height
        val dp = d.planes[0]
        val dbuf = dp.buffer.order(ByteOrder.nativeOrder())
        val ar = ShortArray(dw * dh)
        for (v in 0 until dh) for (u in 0 until dw) ar[v * dw + u] = dbuf.getShort(v * dp.rowStride + u * dp.pixelStride)
        // Camera-image pixel → depth-image (texture) normalised coords; both sensor-oriented → axis-aligned.
        val inB = direct(floatArrayOf(0f, 0f, iw.toFloat(), ih.toFloat()))
        val outB = direct(FloatArray(4))
        frame.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS, inB, Coordinates2d.TEXTURE_NORMALIZED, outB)
        val tex = floatArrayOf(outB.get(0), outB.get(1), outB.get(2), outB.get(3))
        val intr = cam.imageIntrinsics
        val sx = iw.toFloat() / intr.imageDimensions[0]; val sy = ih.toFloat() / intr.imageDimensions[1]
        val k = floatArrayOf(intr.focalLength[0] * sx, intr.focalLength[1] * sy, intr.principalPoint[0] * sx, intr.principalPoint[1] * sy)

        aiBusy = true
        lastKeyMs = now
        pose.copyInto(lastKeyPose)
        haveKeyPose = true
        aiExecutor.execute {
          try {
            processKeyframe(ai, rgb, iw, ih, ar, dw, dh, tex, k, pose)
          } catch (e: Exception) {
            Log.w(TAG, "keyframe failed", e)
          } finally {
            aiBusy = false
          }
        }
      }
    } finally {
      img.close()
    }
  }

  /**
   * AI thread. Runs depth AI, fits its relative inverse depth to ARCore's metric depth on near
   * surfaces (1/Z = s·d + t, robust least squares), then back-projects every pixel to world space.
   * Near pixels with valid ARCore depth use ARCore's value (more accurate); far ones use the AI.
   */
  private fun processKeyframe(
    ai: DepthEstimator, rgb: IntArray, iw: Int, ih: Int,
    ar: ShortArray, dw: Int, dh: Int, tex: FloatArray, k: FloatArray, pose: FloatArray,
  ) {
    val t0 = System.currentTimeMillis()
    val dmap = ai.infer(rgb) ?: return
    val W = DepthEstimator.W; val H = DepthEstimator.H
    fun arMm(px: Float, py: Float): Int {
      val tx = tex[0] + px / iw * (tex[2] - tex[0])
      val ty = tex[1] + py / ih * (tex[3] - tex[1])
      val du = (tx * dw).toInt(); val dv = (ty * dh).toInt()
      if (du < 0 || dv < 0 || du >= dw || dv >= dh) return 0
      return ar[dv * dw + du].toInt() and 0xFFFF
    }

    // ---- scale fit: ARCore metric depth (near) + the cloud built so far (consistency) ----
    // Each AI frame has its own unknown scale; fitting it ONLY to ARCore's near field lets frames
    // disagree by 15–25 cm at 3–5 m, which stacks the same wall into several "ghost" sheets.
    // Also fitting it to where the existing cloud already says surfaces are removes that layering.
    val xs = ArrayList<Float>(12000); val ys = ArrayList<Float>(12000)
    val hasAr = BooleanArray(W * H)
    var arCount = 0
    for (v in 0 until H step 2) for (u in 0 until W step 2) {
      val mm = arMm((u + 0.5f) * iw / W, (v + 0.5f) * ih / H)
      if (mm < AR_FIT_MIN_MM || mm > AR_FIT_MAX_MM) continue
      hasAr[v * W + u] = true
      // ARCore samples count double: they are the metric anchor.
      repeat(2) { xs += dmap[v * W + u]; ys += 1000f / mm }
      arCount++
    }
    val mapZ = renderCloudDepth(pose, k, iw, ih, W, H)
    var mapCount = 0
    for (v in 0 until H step 2) for (u in 0 until W step 2) {
      val z = mapZ[v * W + u]
      if (hasAr[v * W + u] || z < 1f || z > MAX_RANGE_M) continue
      xs += dmap[v * W + u]; ys += 1f / z
      mapCount++
    }
    if (arCount < 150 && mapCount < 500) {
      skippedFrames++
      message = "Street mode: keep something within ~4 m in view (ground, wall, pole base) to set the scale"
      return
    }
    var keep = BooleanArray(xs.size) { true }
    var s = 0.0; var t = 0.0
    repeat(3) {
      var n = 0; var mx = 0.0; var my = 0.0
      for (i in xs.indices) if (keep[i]) { n++; mx += xs[i]; my += ys[i] }
      if (n < 100) return
      mx /= n; my /= n
      var num = 0.0; var den = 0.0
      for (i in xs.indices) if (keep[i]) { val dx = xs[i] - mx; num += dx * (ys[i] - my); den += dx * dx }
      if (den <= 0) return
      s = num / den; t = my - s * mx
      val res = FloatArray(xs.size) { i -> kotlin.math.abs((s * xs[i] + t - ys[i]).toFloat()) }
      val sorted = res.filterIndexed { i, _ -> keep[i] }.sorted()
      val mad = sorted[sorted.size / 2].coerceAtLeast(1e-4f)
      keep = BooleanArray(xs.size) { res[it] <= 2.5f * mad }
    }
    if (s <= 0) return
    // Fit quality: median relative depth error over the fitted samples (near + cloud).
    val rel = xs.indices.filter { keep[it] }.map {
      val zFit = 1.0 / (s * xs[it] + t); val zRef = 1.0 / ys[it]
      kotlin.math.abs(zFit - zRef) / zRef
    }.sorted()
    if (rel.isEmpty()) return
    val err = rel[rel.size / 2]
    if (err > MAX_FIT_ERROR) {
      // This frame disagrees with the near-field depth / existing cloud: adding it would create ghosts.
      skippedFrames++
      message = "Frame skipped (depth fit ±${(err * 100).toInt()}%): move slower, keep near ground in view"
      return
    }
    fitError = err
    message = null

    // ---- back-project ----
    fusion.beginFrame()
    // Extrapolation guard: the scale is only anchored where ARCore measured (≤ ~4.5 m). Beyond about
    // 2× that distance the inverse-depth fit blows up (a small error → metres), producing slabs.
    // ARCore samples are the first 2·arCount entries (each added twice).
    var arMaxZ = 0f
    for (i in 0 until minOf(2 * arCount, xs.size)) if (keep[i]) arMaxZ = maxOf(arMaxZ, 1f / ys[i])
    val rangeCap = if (arMaxZ > 0f) (2f * arMaxZ).coerceIn(3f, MAX_RANGE_M) else MAX_RANGE_M * 0.5f
    val minInv = 1.0 / rangeCap
    for (v in 1 until H - 1) for (u in 1 until W - 1) {
      val dv = dmap[v * W + u]
      // Depth-discontinuity filter: skip pixels on object edges (where AI depth smears).
      val tol = 0.08f * kotlin.math.abs(dv) + 1e-3f
      if (kotlin.math.abs(dmap[v * W + u - 1] - dv) > tol || kotlin.math.abs(dmap[v * W + u + 1] - dv) > tol ||
        kotlin.math.abs(dmap[(v - 1) * W + u] - dv) > tol || kotlin.math.abs(dmap[(v + 1) * W + u] - dv) > tol
      ) continue
      val inv = s * dv + t
      if (inv < minInv) continue // beyond range / sky
      val px = (u + 0.5f) * iw / W
      val py = (v + 0.5f) * ih / H
      val mm = arMm(px, py)
      val z = if (mm in AR_FIT_MIN_MM..4000) mm / 1000f else (1.0 / inv).toFloat()
      if (z < 0.3f) continue
      val xc = (px - k[2]) * z / k[0]
      val yc = -(py - k[3]) * z / k[1]
      val zc = -z
      fusion.add(
        pose[0] * xc + pose[4] * yc + pose[8] * zc + pose[12],
        pose[1] * xc + pose[5] * yc + pose[9] * zc + pose[13],
        pose[2] * xc + pose[6] * yc + pose[10] * zc + pose[14],
        GOLD_R, GOLD_G, GOLD_B,
      )
    }
    keyframes++
    aiMs = System.currentTimeMillis() - t0
  }

  /**
   * Renders the cloud built so far into this keyframe's camera (nearest depth per model pixel).
   * Returns metres per pixel, 0 where the cloud has nothing. Pose is camera→world (column-major).
   */
  private fun renderCloudDepth(pose: FloatArray, k: FloatArray, iw: Int, ih: Int, W: Int, H: Int): FloatArray {
    val zbuf = FloatArray(W * H)
    val f = fusion
    val n = f.count
    val pts = f.xyz
    val tx = pose[12]; val ty = pose[13]; val tz = pose[14]
    val sx = W.toFloat() / iw; val sy = H.toFloat() / ih
    for (i in 0 until n) {
      val dx = pts.get(i * 3) - tx; val dy = pts.get(i * 3 + 1) - ty; val dz = pts.get(i * 3 + 2) - tz
      // world → camera = Rᵀ·d (columns of R are the camera axes in world space)
      val cz = pose[8] * dx + pose[9] * dy + pose[10] * dz
      val z = -cz
      if (z < 0.3f || z > MAX_RANGE_M) continue
      val cx = pose[0] * dx + pose[1] * dy + pose[2] * dz
      val cy = pose[4] * dx + pose[5] * dy + pose[6] * dz
      val u = ((k[0] * cx / z + k[2]) * sx).toInt()
      val v = ((-k[1] * cy / z + k[3]) * sy).toInt()
      if (u < 0 || v < 0 || u >= W || v >= H) continue
      val idx = v * W + u
      if (zbuf[idx] == 0f || z < zbuf[idx]) zbuf[idx] = z
    }
    return zbuf
  }

  // ---------- utils ----------

  /** Set by ScanView from its own Display (an application Context has no display on Android 11+). */
  @Volatile var displayRotationValue = Surface.ROTATION_0

  private fun displayRotation(): Int = displayRotationValue

  private fun direct(a: FloatArray): FloatBuffer =
    ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }
}
