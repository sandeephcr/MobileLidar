package com.polecheck.scan

import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.floor

/**
 * Accumulates coloured 3D points (ARCore world frame: metres, Y up) into a voxel grid so that
 * re-scanning the same surface doesn't pile up duplicates. One point is kept per voxel.
 *
 * Buffers are direct NIO buffers so the GL renderer can draw them without copying.
 * All access is synchronised on `this` (GL thread writes, JS-driven save reads).
 */
class PointFusion(
  private val voxel: Float = 0.01f,
  private val maxPoints: Int = 2_500_000,
  /** Frames that must see a voxel before it is saved (2 = drop one-off streak noise; 1 = keep all). */
  private val minHits: Int = 2,
  /**
   * Street (AI depth): frames place the same surface a few cm apart, so they rarely hit the EXACT
   * same voxel twice. With this on, a point is also confirmed if a DIFFERENT frame put a point in
   * a neighbouring voxel (real surfaces), while isolated one-frame ghosts are still dropped.
   */
  private val neighbourConfirm: Boolean = false,
) {

  var count = 0
    private set
  var xyz: FloatBuffer = newFloats(INITIAL * 3)
    private set
  var rgba: ByteBuffer = newBytes(INITIAL * 4)
    private set
  private val index = LongIntMap(INITIAL * 2)
  /** How many depth frames have hit each point's voxel. Streak noise is seen once; real surfaces repeat. */
  private var hits = ByteArray(INITIAL)
  /** Frame that last hit each voxel, so several pixels of ONE frame count as one hit. */
  private var lastFrame = IntArray(INITIAL)
  /** Frame that created each voxel (for neighbour confirmation). */
  private var firstFrame = IntArray(INITIAL)
  @Volatile private var frame = 0

  /** Call once per depth frame / keyframe before adding its points. */
  fun beginFrame() { frame++ }

  val isFull get() = count >= maxPoints

  @Synchronized
  fun clear() {
    count = 0
    index.clear()
    xyz.clear()
    rgba.clear()
  }

  /** Adds a point; returns false if its voxel is already occupied or the cloud is full. */
  @Synchronized
  fun add(x: Float, y: Float, z: Float, r: Int, g: Int, b: Int): Boolean {
    if (count >= maxPoints) return false
    val key = key(x, y, z)
    val existing = index.get(key)
    if (existing >= 0) {
      if (lastFrame[existing] != frame && hits[existing] < 120) { hits[existing]++; lastFrame[existing] = frame }
      return false
    }
    ensureCapacity(count + 1)
    index.put(key, count)
    hits[count] = 1
    lastFrame[count] = frame
    firstFrame[count] = frame
    xyz.put(count * 3, x).put(count * 3 + 1, y).put(count * 3 + 2, z)
    rgba.put(count * 4, r.toByte()).put(count * 4 + 1, g.toByte()).put(count * 4 + 2, b.toByte()).put(count * 4 + 3, 255.toByte())
    count++
    return true
  }

  private fun key(x: Float, y: Float, z: Float): Long {
    val ix = floor(x / voxel).toLong() + OFFSET
    val iy = floor(y / voxel).toLong() + OFFSET
    val iz = floor(z / voxel).toLong() + OFFSET
    return (ix shl 42) or (iy shl 21) or iz
  }

  private fun ensureCapacity(n: Int) {
    val cap = xyz.capacity() / 3
    if (n <= cap) return
    val newCap = minOf(maxPoints, maxOf(n, cap * 2))
    xyz = newFloats(newCap * 3).also { nb -> xyz.position(0); xyz.limit(count * 3); nb.put(xyz); nb.position(0); nb.limit(nb.capacity()) }
    rgba = newBytes(newCap * 4).also { nb -> rgba.position(0); rgba.limit(count * 4); nb.put(rgba); nb.position(0); nb.limit(nb.capacity()) }
    hits = hits.copyOf(newCap)
    lastFrame = lastFrame.copyOf(newCap)
    firstFrame = firstFrame.copyOf(newCap)
  }

  /** Which points to keep on save (call while holding the lock). */
  private fun confirmedMask(raw: Int): BooleanArray {
    val ok = BooleanArray(raw)
    for (i in 0 until raw) {
      if (hits[i] >= minHits) { ok[i] = true; continue }
      if (!neighbourConfirm) continue
      val ix = floor(xyz.get(i * 3) / voxel).toLong() + OFFSET
      val iy = floor(xyz.get(i * 3 + 1) / voxel).toLong() + OFFSET
      val iz = floor(xyz.get(i * 3 + 2) / voxel).toLong() + OFFSET
      search@ for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
        if (dx == 0 && dy == 0 && dz == 0) continue
        val j = index.get(((ix + dx) shl 42) or ((iy + dy) shl 21) or (iz + dz))
        if (j >= 0 && (firstFrame[j] != firstFrame[i] || hits[j] >= 2)) { ok[i] = true; break@search }
      }
    }
    return ok
  }

  /**
   * Writes <base>.ply, <base>.pcd and <base>.json. Files use the common survey convention
   * Z-up (x = east-ish/right, y = forward, z = up): ARCore (X, Y-up, Z-back) → (X, −Z, Y).
   */
  fun save(base: File, meta: JSONObject): JSONObject {
    val n: Int
    val pts: FloatArray
    val cols: ByteArray
    val raw: Int
    synchronized(this) {
      raw = count
      // Keep only points confirmed by >= minHits depth frames (drops one-off ray-streak noise).
      // If almost nothing is confirmed (very short scan), keep everything rather than save nothing.
      val ok = confirmedMask(raw)
      val confirmed = ok.count { it }
      val keepAll = confirmed < raw / 10
      n = if (keepAll) raw else confirmed
      pts = FloatArray(n * 3)
      cols = ByteArray(n * 4)
      var j = 0
      for (i in 0 until raw) {
        if (!keepAll && !ok[i]) continue
        pts[j * 3] = xyz.get(i * 3); pts[j * 3 + 1] = xyz.get(i * 3 + 1); pts[j * 3 + 2] = xyz.get(i * 3 + 2)
        for (k in 0..3) cols[j * 4 + k] = rgba.get(i * 4 + k)
        j++
      }
    }
    // Convert to Z-up and compute bounds.
    val min = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
    val max = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
    for (i in 0 until n) {
      val x = pts[i * 3]
      val y = -pts[i * 3 + 2]
      val z = pts[i * 3 + 1]
      pts[i * 3] = x; pts[i * 3 + 1] = y; pts[i * 3 + 2] = z
      for ((k, v) in floatArrayOf(x, y, z).withIndex()) { if (v < min[k]) min[k] = v; if (v > max[k]) max[k] = v }
    }
    base.parentFile?.mkdirs()

    val comment = "PoleCheck phone scan (ARCore depth), metres, Z up"
    // PLY (binary little endian) — opens in CloudCompare, MeshLab, Blender, most viewers.
    BufferedOutputStream(FileOutputStream(File(base.path + ".ply"))).use { out ->
      out.write(
        ("ply\nformat binary_little_endian 1.0\ncomment $comment\nelement vertex $n\n" +
          "property float x\nproperty float y\nproperty float z\n" +
          "property uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n").toByteArray(),
      )
      val bb = ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN)
      for (i in 0 until n) {
        bb.clear()
        bb.putFloat(pts[i * 3]).putFloat(pts[i * 3 + 1]).putFloat(pts[i * 3 + 2])
        bb.put(cols[i * 4]).put(cols[i * 4 + 1]).put(cols[i * 4 + 2])
        out.write(bb.array())
      }
    }
    // PCD v0.7 (binary) — the Point Cloud Library format; rgb packed into a float as PCL expects.
    BufferedOutputStream(FileOutputStream(File(base.path + ".pcd"))).use { out ->
      out.write(
        ("# .PCD v0.7 - $comment\nVERSION 0.7\nFIELDS x y z rgb\nSIZE 4 4 4 4\nTYPE F F F F\nCOUNT 1 1 1 1\n" +
          "WIDTH $n\nHEIGHT 1\nVIEWPOINT 0 0 0 1 0 0 0\nPOINTS $n\nDATA binary\n").toByteArray(),
      )
      val bb = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
      for (i in 0 until n) {
        val rgb = ((cols[i * 4].toInt() and 0xFF) shl 16) or ((cols[i * 4 + 1].toInt() and 0xFF) shl 8) or (cols[i * 4 + 2].toInt() and 0xFF)
        bb.clear()
        bb.putFloat(pts[i * 3]).putFloat(pts[i * 3 + 1]).putFloat(pts[i * 3 + 2]).putFloat(java.lang.Float.intBitsToFloat(rgb))
        out.write(bb.array())
      }
    }
    meta.put("points", n)
    meta.put("rawPoints", raw)
    meta.put("minHits", minHits)
    meta.put("voxelM", voxel.toDouble())
    meta.put("frame", "metres, Z up, origin = where the scan started")
    if (n > 0) {
      meta.put("min", org.json.JSONArray(min.map { it.toDouble() }))
      meta.put("max", org.json.JSONArray(max.map { it.toDouble() }))
      meta.put("heightM", (max[2] - min[2]).toDouble())
    }
    File(base.path + ".json").writeText(meta.toString(2))
    return meta
  }

  companion object {
    private const val INITIAL = 200_000
    private const val OFFSET = 1L shl 20
    private fun newFloats(n: Int): FloatBuffer = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    private fun newBytes(n: Int): ByteBuffer = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder())
  }
}

/** Minimal open-addressing Long→Int hash map (avoids boxing ~1M entries). */
internal class LongIntMap(initial: Int) {
  private var keys = LongArray(cap(initial))
  private var vals = IntArray(keys.size)
  private var used = BooleanArray(keys.size)
  private var size = 0

  private fun cap(n: Int): Int { var c = 16; while (c < n * 2) c = c shl 1; return c }
  private fun slot(k: Long, mask: Int): Int { var h = k * -0x61c8864680b583ebL; h = h xor (h ushr 29); return (h.toInt()) and mask }

  fun clear() { used.fill(false); size = 0 }

  fun get(k: Long): Int {
    val mask = keys.size - 1
    var i = slot(k, mask)
    while (used[i]) { if (keys[i] == k) return vals[i]; i = (i + 1) and mask }
    return -1
  }

  fun put(k: Long, v: Int) {
    if ((size + 1) * 2 > keys.size) grow()
    val mask = keys.size - 1
    var i = slot(k, mask)
    while (used[i]) { if (keys[i] == k) { vals[i] = v; return }; i = (i + 1) and mask }
    used[i] = true; keys[i] = k; vals[i] = v; size++
  }

  private fun grow() {
    val ok = keys; val ov = vals; val ou = used
    keys = LongArray(ok.size * 2); vals = IntArray(keys.size); used = BooleanArray(keys.size); size = 0
    for (i in ok.indices) if (ou[i]) put(ok[i], ov[i])
  }
}
