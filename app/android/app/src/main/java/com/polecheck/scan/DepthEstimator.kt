package com.polecheck.scan

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.nio.FloatBuffer

/**
 * On-device monocular depth: Depth Anything V2 Small (Apache-2.0), INT8 ONNX, from
 * huggingface.co/onnx-community/depth-anything-v2-small. Bundled in assets/models/.
 *
 * Output is RELATIVE inverse depth (bigger = nearer) with unknown scale and offset; ScanController
 * fits it to ARCore's metric depth on nearby surfaces each keyframe to make it metric.
 */
class DepthEstimator(context: Context) {
  companion object {
    /** Model input in sensor orientation (landscape 4:3), multiples of 14 as the ViT requires. */
    const val W = 392
    const val H = 294
    private const val ASSET = "models/depth_anything_v2_small_int8.onnx"
    private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)
  }

  private val env = OrtEnvironment.getEnvironment()
  private var session: OrtSession? = null
  private var inputName = "pixel_values"
  var loadError: String? = null
    private set
  val isLoaded get() = session != null

  init {
    try {
      val bytes = context.assets.open(ASSET).use { it.readBytes() }
      val opts = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(4)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
      }
      session = env.createSession(bytes, opts).also { inputName = it.inputNames.first() }
    } catch (e: Exception) {
      loadError = "Depth AI model failed to load: ${e.message}"
      Log.e("DepthEstimator", "load failed", e)
    }
  }

  /** rgb: W×H packed 0xRRGGBB. Returns W×H relative inverse depth (row-major), or null. */
  fun infer(rgb: IntArray): FloatArray? {
    val s = session ?: return null
    val area = W * H
    val fb = FloatBuffer.allocate(3 * area)
    for (i in 0 until area) {
      val c = rgb[i]
      fb.put(i, (((c shr 16) and 0xFF) / 255f - MEAN[0]) / STD[0])
      fb.put(area + i, (((c shr 8) and 0xFF) / 255f - MEAN[1]) / STD[1])
      fb.put(2 * area + i, ((c and 0xFF) / 255f - MEAN[2]) / STD[2])
    }
    OnnxTensor.createTensor(env, fb, longArrayOf(1, 3, H.toLong(), W.toLong())).use { input ->
      s.run(mapOf(inputName to input)).use { res ->
        val t = res[0] as OnnxTensor
        val buf = t.floatBuffer
        // Output is [1, H, W] (or [1, 1, H, W]); either way H×W floats in row-major order.
        if (buf.remaining() < area) return null
        val out = FloatArray(area)
        buf.get(out, 0, area)
        return out
      }
    }
  }
}
