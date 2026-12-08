package com.polecheck.measure

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import org.json.JSONObject
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Zero-shot pole detector: a YOLO-World model exported to ONNX with the text prompt baked in
 * (see ml/export_pole_model.py). Model + metadata live in assets/models/.
 *
 * Detection only says WHERE the pole is. The pole's axis is then measured by fitting a line
 * through its left/right edges inside the box (fitAxis), which is far more precise than the box.
 */
class PoleDetector(context: Context) {

  data class Box(val l: Float, val t: Float, val r: Float, val b: Float, val score: Float, val label: String)
  data class Axis(val bu: Double, val bv: Double, val tu: Double, val tv: Double)

  private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
  private var session: OrtSession? = null
  private var inputName = "images"
  var imgsz = 640
    private set
  private var labels: List<String> = listOf("utility pole")
  var loadError: String? = null
    private set
  val isLoaded get() = session != null

  init {
    try {
      val meta = runCatching {
        JSONObject(context.assets.open("models/pole_detector.json").bufferedReader().readText())
      }.getOrNull()
      meta?.let { m ->
        imgsz = m.optInt("imgsz", 640)
        val arr = m.optJSONArray("classes")
        if (arr != null) labels = List(arr.length()) { arr.getString(it) }
      }
      val bytes = context.assets.open("models/pole_detector.onnx").use { it.readBytes() }
      val opts = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(4)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
      }
      session = env.createSession(bytes, opts).also { inputName = it.inputNames.first() }
    } catch (e: Exception) {
      loadError = "AI model not installed (${e.javaClass.simpleName})"
      Log.w(TAG, "Model load failed", e)
    }
  }

  /** Runs the detector on an upright RGB bitmap; returns boxes in normalised [0..1] coords, best first. */
  fun detect(bmp: Bitmap, minScore: Float = 0.15f): List<Box> {
    val s = session ?: return emptyList()
    // Letterbox to imgsz×imgsz, grey padding like Ultralytics.
    val scale = min(imgsz.toFloat() / bmp.width, imgsz.toFloat() / bmp.height)
    val nw = (bmp.width * scale).toInt()
    val nh = (bmp.height * scale).toInt()
    val padX = (imgsz - nw) / 2f
    val padY = (imgsz - nh) / 2f
    val boxed = Bitmap.createBitmap(imgsz, imgsz, Bitmap.Config.ARGB_8888)
    Canvas(boxed).apply {
      drawColor(Color.rgb(114, 114, 114))
      drawBitmap(Bitmap.createScaledBitmap(bmp, nw, nh, true), padX, padY, Paint(Paint.FILTER_BITMAP_FLAG))
    }
    val px = IntArray(imgsz * imgsz)
    boxed.getPixels(px, 0, imgsz, 0, 0, imgsz, imgsz)
    val area = imgsz * imgsz
    val fb = FloatBuffer.allocate(3 * area)
    for (i in 0 until area) {
      val c = px[i]
      fb.put(i, ((c shr 16) and 0xFF) / 255f)
      fb.put(area + i, ((c shr 8) and 0xFF) / 255f)
      fb.put(2 * area + i, (c and 0xFF) / 255f)
    }
    val out = mutableListOf<Box>()
    OnnxTensor.createTensor(env, fb, longArrayOf(1, 3, imgsz.toLong(), imgsz.toLong())).use { input ->
      s.run(mapOf(inputName to input)).use { res ->
        // Ultralytics YOLO head: [1, 4 + numClasses, numAnchors], boxes as cx, cy, w, h in input pixels.
        @Suppress("UNCHECKED_CAST")
        val o = (res[0].value as Array<Array<FloatArray>>)[0]
        val nc = o.size - 4
        val n = o[0].size
        for (a in 0 until n) {
          var best = 0f
          var cls = 0
          for (c in 0 until nc) {
            val v = o[4 + c][a]
            if (v > best) { best = v; cls = c }
          }
          if (best < minScore) continue
          val cx = (o[0][a] - padX) / scale
          val cy = (o[1][a] - padY) / scale
          val w = o[2][a] / scale
          val h = o[3][a] / scale
          out += Box(
            ((cx - w / 2) / bmp.width).coerceIn(0f, 1f), ((cy - h / 2) / bmp.height).coerceIn(0f, 1f),
            ((cx + w / 2) / bmp.width).coerceIn(0f, 1f), ((cy + h / 2) / bmp.height).coerceIn(0f, 1f),
            best, labels.getOrElse(cls) { "pole" },
          )
        }
      }
    }
    return nms(out.sortedByDescending { it.score })
  }

  private fun nms(sorted: List<Box>, iouMax: Float = 0.5f): List<Box> {
    val keep = mutableListOf<Box>()
    for (b in sorted) {
      if (keep.none { iou(it, b) > iouMax }) keep += b
      if (keep.size >= 5) break
    }
    return keep
  }

  private fun iou(a: Box, b: Box): Float {
    val iw = max(0f, min(a.r, b.r) - max(a.l, b.l))
    val ih = max(0f, min(a.b, b.b) - max(a.t, b.t))
    val inter = iw * ih
    val union = (a.r - a.l) * (a.b - a.t) + (b.r - b.l) * (b.b - b.t) - inter
    return if (union <= 0) 0f else inter / union
  }

  companion object {
    private const val TAG = "PoleDetector"

    /**
     * Fits the pole's centre line inside a detection box (pixel coords of `bmp`).
     * Per row: strongest rising + falling horizontal edges = the pole's two sides; midpoint = axis.
     * Rows near the top are skipped (cross-arms, insulators). Robust least squares x = a·y + b.
     */
    fun fitAxis(bmp: Bitmap, box: Box): Axis? {
      val w = bmp.width
      val h = bmp.height
      val l = (box.l * w).toInt().coerceIn(1, w - 2)
      val r = (box.r * w).toInt().coerceIn(1, w - 2)
      val t = (box.t * h).toInt().coerceIn(0, h - 1)
      val b = (box.b * h).toInt().coerceIn(0, h - 1)
      val bw = r - l
      if (bw < 4 || b - t < 20) return null
      val y0 = t + ((b - t) * 0.2).toInt()
      val y1 = b - ((b - t) * 0.03).toInt()
      val rows = 48
      val ys = ArrayList<Double>()
      val xs = ArrayList<Double>()
      val line = IntArray(bw + 2)
      for (k in 0 until rows) {
        val y = y0 + (y1 - y0) * k / (rows - 1)
        bmp.getPixels(line, 0, bw + 2, l - 1, y, bw + 2, 1)
        var maxG = 0
        var minG = 0
        var xMax = -1
        var xMin = -1
        for (i in 1..bw) {
          val g = luma(line[i + 1]) - luma(line[i - 1])
          if (g > maxG) { maxG = g; xMax = i }
          if (g < minG) { minG = g; xMin = i }
        }
        if (maxG < 18 || -minG < 18 || xMax < 0 || xMin < 0) continue
        val sep = abs(xMax - xMin)
        if (sep < 2 || sep > bw * 0.7) continue
        ys += y.toDouble()
        xs += l - 1 + (xMax + xMin) / 2.0
      }
      if (ys.size < 10) return null
      var idx = ys.indices.toList()
      var a = 0.0
      var c = 0.0
      repeat(3) {
        val my = idx.sumOf { ys[it] } / idx.size
        val mx = idx.sumOf { xs[it] } / idx.size
        var num = 0.0
        var den = 0.0
        for (i in idx) { num += (ys[i] - my) * (xs[i] - mx); den += (ys[i] - my) * (ys[i] - my) }
        if (den == 0.0) return null
        a = num / den
        c = mx - a * my
        val res = idx.map { abs(xs[it] - (a * ys[it] + c)) }
        val med = res.sorted()[res.size / 2].coerceAtLeast(0.75)
        val next = idx.filterIndexed { j, _ -> res[j] <= 2.5 * med }
        if (next.size < 8) return@repeat
        idx = next
      }
      val vb = b.toDouble()
      val vt = t.toDouble()
      return Axis(a * vb + c, vb, a * vt + c, vt)
    }

    private fun luma(c: Int) = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
  }
}
