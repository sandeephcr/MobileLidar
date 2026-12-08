package com.polecheck.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Synthetic phone-like scene: floor, back wall, a pole, two boxes — with ±1 cm depth noise and
 * sparse "smeared edge" points bridging the pole to the wall (what ARCore depth produces).
 * Run: gradlew :app:testReleaseUnitTest --tests com.polecheck.scan.SegmenterTest
 */
class SegmenterTest {
  private val rnd = Random(1)
  private val pts = ArrayList<Float>()
  private fun noise() = (rnd.nextFloat() - 0.5f) * 0.02f
  private fun add(x: Float, y: Float, z: Float) { pts += x + noise(); pts += y + noise(); pts += z + noise() }

  private fun box(cx: Float, cy: Float, w: Float, d: Float, h: Float) {
    var a = -w / 2
    while (a <= w / 2) {
      var z = 0f
      while (z <= h) { add(cx + a, cy - d / 2, z); add(cx + a, cy + d / 2, z); z += 0.01f }
      var b = -d / 2
      while (b <= d / 2) { add(cx + a, cy + b, h); b += 0.01f }
      a += 0.01f
    }
    var b = -d / 2
    while (b <= d / 2) {
      var z = 0f
      while (z <= h) { add(cx - w / 2, cy + b, z); add(cx + w / 2, cy + b, z); z += 0.01f }
      b += 0.01f
    }
  }

  private fun scene(): Pair<FloatBuffer, Int> {
    // Floor 5 × 5 m
    var x = -2.5f
    while (x <= 2.5f) { var y = -2.5f; while (y <= 2.5f) { add(x, y, 0f); y += 0.01f }; x += 0.01f }
    // Back wall at y = 2.5, 2.5 m tall
    x = -2.5f
    while (x <= 2.5f) { var z = 0f; while (z <= 2.5f) { add(x, 2.5f, z); z += 0.01f }; x += 0.01f }
    // Pole: r = 0.12 m, 3 m tall, 1.2 m in front of the wall
    var z = 0f
    while (z <= 3f) {
      for (k in 0 until 76) { val t = 2 * PI * k / 76; add(0.5f + 0.12f * cos(t).toFloat(), 1.3f + 0.12f * sin(t).toFloat(), z) }
      z += 0.01f
    }
    // Two boxes on the floor
    box(-1.2f, -1.0f, 0.6f, 0.6f, 0.8f)
    box(1.4f, 0.0f, 0.5f, 0.4f, 0.5f)
    // Smeared edge pixels bridging pole → wall (sparse, like ARCore flying pixels)
    repeat(800) {
      val t = rnd.nextFloat()
      add(0.5f, 1.42f + t * (2.5f - 1.42f), 1.0f + rnd.nextFloat() * 1.5f)
    }
    val n = pts.size / 3
    val fb = ByteBuffer.allocateDirect(pts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    pts.forEach { fb.put(it) }
    fb.position(0)
    return fb to n
  }

  private fun cylinder(cx: Float, cy: Float, r: Float, z0: Float, h: Float) {
    val steps = maxOf(24, (2 * PI * r / 0.01).toInt())
    var z = z0
    while (z <= z0 + h) {
      for (k in 0 until steps) { val t = 2 * PI * k / steps; add(cx + r * cos(t).toFloat(), cy + r * sin(t).toFloat(), z) }
      z += 0.01f
    }
    // lid
    var rr = 0f
    while (rr <= r) { for (k in 0 until 24) { val t = 2 * PI * k / 24; add(cx + rr * cos(t).toFloat(), cy + rr * sin(t).toFloat(), z0 + h) }; rr += 0.01f }
  }

  /** Table top with a bottle and a cup, a wall behind, and ARCore-style ray streaks off the bottle. */
  private fun tableScene(): Pair<FloatBuffer, Int> {
    pts.clear()
    val top = 0.75f
    var x = -0.5f
    while (x <= 0.5f) { var y = -0.35f; while (y <= 0.35f) { add(x, y, top); y += 0.01f }; x += 0.01f } // table top
    x = -0.5f
    while (x <= 0.5f) { var z = top; while (z <= 1.5f) { add(x, 0.45f, z); z += 0.01f }; x += 0.01f } // wall behind
    cylinder(0f, 0f, 0.035f, top, 0.30f) // bottle: 7 cm wide, 30 cm tall
    cylinder(0.28f, 0.1f, 0.04f, top, 0.10f) // cup
    // Ray streaks: from the camera through the bottle's silhouette edges, smeared backwards (sparse).
    val cam = floatArrayOf(0f, -0.8f, 1.1f)
    repeat(600) {
      val side = if (rnd.nextBoolean()) 0.035f else -0.035f
      val ez = top + rnd.nextFloat() * 0.30f
      val t = 1.0f + rnd.nextFloat() * 0.45f // beyond the edge, toward the wall
      add(cam[0] + (side - cam[0]) * t, cam[1] + (0f - cam[1]) * t, cam[2] + (ez - cam[2]) * t)
    }
    val n = pts.size / 3
    val fb = ByteBuffer.allocateDirect(pts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    pts.forEach { fb.put(it) }
    fb.position(0)
    return fb to n
  }

  @Test
  fun separatesBottleAndCupFromTableWallAndStreaks() {
    val (fb, n) = tableScene()
    val r = Segmenter.run(fb, n)
    val segs = r.segments.filter { it.count > 0 }
    segs.forEach { s ->
      println("table scene ${s.id}: ${s.kind}  points=${s.count}  size=%.3f × %.3f × %.3f".format(s.max[0] - s.min[0], s.max[1] - s.min[1], s.max[2] - s.min[2]))
    }
    val objects = segs.filter { it.kind == "object" }
    assertEquals("bottle + cup as two separate objects", 2, objects.size)
    val bottle = objects.maxByOrNull { it.max[2] - it.min[2] }!!
    assertTrue("bottle ~30 cm tall", bottle.max[2] - bottle.min[2] in 0.27f..0.34f)
    assertTrue("bottle ~7 cm wide (streaks not merged in)", bottle.max[0] - bottle.min[0] < 0.12f)
    assertTrue("bottle depth not stretched by streaks", bottle.max[1] - bottle.min[1] < 0.12f)
  }

  /**
   * Real-scan wall: tracking drift between passes leaves the right half as a second layer 3 cm
   * off the first, the wall bows 2 cm, and noise is ±1.5 cm. Must stay ONE wall, not a patchwork.
   */
  @Test
  fun driftedLayeredWallStaysOneSurface() {
    pts.clear()
    fun n15() = (rnd.nextFloat() - 0.5f) * 0.03f
    var x = -0.7f
    while (x <= 0.7f) { var y = -0.8f; while (y <= 0.6f) { pts += x; pts += y; pts += n15(); y += 0.01f }; x += 0.01f } // floor
    x = -0.7f
    while (x <= 0.7f) {
      var z = 0f
      while (z <= 1.5f) {
        val bow = 0.02f * (1 - (x / 0.7f) * (x / 0.7f)) // 2 cm bulge in the middle
        val layer = if (x > 0f) 0.03f else 0f // right half drifted 3 cm
        pts += x; pts += 0.6f + bow + layer + n15(); pts += z
        z += 0.01f
      }
      x += 0.01f
    }
    box(0.2f, -0.3f, 0.3f, 0.3f, 0.4f) // a real object in front of the wall
    val n = pts.size / 3
    val fb = ByteBuffer.allocateDirect(pts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    pts.forEach { fb.put(it) }
    fb.position(0)
    val r = Segmenter.run(fb, n)
    val segs = r.segments.filter { it.count > 0 }
    segs.forEach { s ->
      println("drift scene ${s.id}: ${s.kind}  points=${s.count}  size=%.2f × %.2f × %.2f".format(s.max[0] - s.min[0], s.max[1] - s.min[1], s.max[2] - s.min[2]))
    }
    val wall = segs.filter { it.kind == "wall" }
    assertEquals("one wall", 1, wall.size)
    val wallPts = wall[0].count
    val wallTotal = 141 * 151 // generated wall points
    assertTrue("wall keeps ≥ 85% of its points (no patchwork), got $wallPts / $wallTotal", wallPts >= wallTotal * 0.85)
    val objects = segs.filter { it.kind == "object" }
    assertEquals("only the box is an object", 1, objects.size)
    assertTrue("box ~40 cm tall", objects[0].max[2] - objects[0].min[2] in 0.3f..0.48f)
  }

  /** A wall bent 8° in the middle (two flat halves) must come out as ONE wall, not two. */
  @Test
  fun bentWallMergesIntoOneSurface() {
    pts.clear()
    var x = -1.2f
    while (x <= 1.2f) { var y = -1.0f; while (y <= 0.9f) { add(x, y, 0f); y += 0.01f }; x += 0.01f } // floor
    val bend = Math.toRadians(8.0)
    x = -1.2f
    while (x <= 1.2f) {
      // right half rotates 8° away from the left half around the vertical line at x = 0
      val yWall = if (x <= 0f) 1.0f else 1.0f + (x * kotlin.math.tan(bend)).toFloat()
      var z = 0f
      while (z <= 2.0f) { add(x, yWall, z); z += 0.01f }
      x += 0.01f
    }
    val n = pts.size / 3
    val fb = ByteBuffer.allocateDirect(pts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    pts.forEach { fb.put(it) }
    fb.position(0)
    val segs = Segmenter.run(fb, n).segments.filter { it.count > 0 }
    segs.forEach { s -> println("bent scene ${s.id}: ${s.kind}  points=${s.count}") }
    assertEquals("bent wall is one wall", 1, segs.count { it.kind == "wall" })
    assertEquals("no fake objects", 0, segs.count { it.kind == "object" })
  }

  @Test
  fun separatesFloorWallPoleAndBoxes() {
    pts.clear()
    val (fb, n) = scene()
    val r = Segmenter.run(fb, n)
    val kinds = r.segments.filter { it.count > 0 }
    kinds.forEach { s ->
      println("segment ${s.id}: ${s.kind}  points=${s.count}  size=%.2f × %.2f × %.2f".format(s.max[0] - s.min[0], s.max[1] - s.min[1], s.max[2] - s.min[2]))
    }
    assertEquals("one floor", 1, kinds.count { it.kind == "ground / floor" })
    assertEquals("one wall", 1, kinds.count { it.kind == "wall" })
    val poles = kinds.filter { it.kind == "pole / post" }
    assertEquals("one pole", 1, poles.size)
    assertTrue("pole is ~3 m tall", poles[0].max[2] - poles[0].min[2] in 2.7f..3.2f)
    assertEquals("two boxes", 2, kinds.count { it.kind == "object" })
  }
}
