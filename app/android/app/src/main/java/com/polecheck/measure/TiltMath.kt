package com.polecheck.measure

import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.tan

/**
 * Kotlin port of src/lib/tilt.js (the JS version is unit-tested; keep the two in sync).
 * Device frame: x right, y up, z out of screen. Image frame: u right, v DOWN. Rear camera looks along -z.
 */
object TiltMath {
  private const val DEG = 180.0 / Math.PI

  data class Vec(val x: Double, val y: Double, val z: Double)
  data class Cam(val cx: Double, val cy: Double, val f: Double)

  fun upInDevice(g: FloatArray?): Vec? {
    if (g == null || g.size < 3) return null
    val s = if (g[1] >= 0) 1.0 else -1.0
    val n = Math.sqrt((g[0] * g[0] + g[1] * g[1] + g[2] * g[2]).toDouble())
    if (n < 1) return null
    return Vec(s * g[0] / n, s * g[1] / n, s * g[2] / n)
  }

  /** rollDeg = rotation in the screen plane, pitchDeg = camera above(+)/below(−) horizon. */
  fun deviceAngles(g: FloatArray?): Pair<Double, Double>? {
    val d = upInDevice(g) ?: return null
    return Pair(atan2(d.x, d.y) * DEG, atan2(-d.z, hypot(d.x, d.y)) * DEG)
  }

  fun camFor(width: Int, height: Int, longSideFovDeg: Double = 70.0): Cam {
    val f = maxOf(width, height) / 2.0 / tan(longSideFovDeg / 2 / DEG)
    return Cam(width / 2.0, height / 2.0, f)
  }

  /** Unit image-space direction of a true vertical through (u, v); y negative = up the image. */
  fun plumbDirectionAt(g: FloatArray?, u: Double, v: Double, cam: Cam): Pair<Double, Double> {
    val d = upInDevice(g) ?: Vec(0.0, 1.0, 0.0)
    val x = d.x + (u - cam.cx) * d.z / cam.f
    val y = -d.y + (v - cam.cy) * d.z / cam.f
    val n = hypot(x, y).takeIf { it > 0 } ?: 1.0
    return Pair(x / n, y / n)
  }

  /** Signed apparent tilt in degrees. Positive = top leans right. */
  fun poleTiltDeg(bu: Double, bv: Double, tu: Double, tv: Double, g: FloatArray?, cam: Cam): Double? {
    val (ux, uy) = plumbDirectionAt(g, bu, bv, cam)
    val px = tu - bu
    val py = tv - bv
    if (hypot(px, py) < 1) return null
    return atan2(ux * py - uy * px, ux * px + uy * py) * DEG
  }

  @Suppress("unused")
  fun combineViews(a: Double, b: Double): Double = atan(hypot(tan(a / DEG), tan(b / DEG))) * DEG
}
