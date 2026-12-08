package com.polecheck.scan

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Geometric object segmentation for a Z-up point cloud — no AI model needed.
 *
 *  1. Downsample into 6 cm cells.
 *  2. Ground = dominant near-horizontal plane (RANSAC over cell centroids).
 *  3. Remaining cells are grouped into objects by connectivity (touching cells = same object).
 *  4. Each object is classified by shape: tall & thin → pole/post; tall & flat → wall/panel;
 *     anything else → object. Tiny clusters are noise.
 *
 * This separates objects; it doesn't know WHAT they are (pole vs tree trunk). Semantic names
 * need an image model and can be layered on top later.
 */
object Segmenter {
  private const val MAX_PLANES = 6
  // Scale-dependent settings (cell size, plane tolerance, thresholds) are computed per scan in run():
  // ~2 cm cells for table-top objects up to 6 cm for poles/rooms, so small things aren't one cell wide.

  data class Segment(
    val id: Int, val kind: String, val color: Int,
    var count: Int = 0,
    val min: FloatArray = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE),
    val max: FloatArray = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE),
  ) {
    fun toJson(): JSONObject = JSONObject()
      .put("id", id).put("kind", kind).put("color", String.format("#%06X", color and 0xFFFFFF))
      .put("points", count)
      .put("sizeM", JSONArray(listOf(max[0] - min[0], max[1] - min[1], max[2] - min[2]).map { it.toDouble() }))
  }

  /** labels[i] = index into segments for point i. */
  class Result(val labels: IntArray, val segments: List<Segment>)

  private val PALETTE = intArrayOf(
    0x22C55E, 0xA855F7, 0x06B6D4, 0xEC4899, 0x84CC16, 0xF43F5E, 0x14B8A6, 0xEAB308, 0x8B5CF6, 0x10B981,
  )
  private const val GROUND_COLOR = 0x94A3B8
  private const val POLE_COLOR = 0xF97316
  private val WALL_COLORS = intArrayOf(0x3B82F6, 0x60A5FA, 0x1D4ED8, 0x93C5FD)
  private const val PLATFORM_COLOR = 0xCBD5E1
  private const val SLOPE_COLOR = 0x64748B
  /** Noise is drawn almost the same as the viewer background, so it effectively disappears. */
  const val NOISE_COLOR = 0x111A2E
  private const val WEAK_JOIN_MIN = 3

  fun run(pts: FloatBuffer, n: Int): Result {
    // ---- 0. scale: cell size from the scene's bounding-box diagonal ----
    val lo = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
    val hi = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
    for (i in 0 until n) for (k in 0..2) {
      val v = pts.get(i * 3 + k)
      if (v < lo[k]) lo[k] = v
      if (v > hi[k]) hi[k] = v
    }
    val ex = hi[0] - lo[0]; val ey = hi[1] - lo[1]; val ez = hi[2] - lo[2]
    val diag = sqrt(ex * ex + ey * ey + ez * ez)
    val CELL = (diag / 70f).coerceIn(0.02f, 0.06f)
    val PLANE_TOL = max(0.015f, CELL * 0.7f)
    // Planes must cover a meaningful area for this scene size (small scenes → smaller planes count).
    val minPlaneArea = (0.04f * diag * diag).coerceIn(0.05f, 1.0f)
    // A cell must be this well filled (1 cm voxels) to link objects; sparse cells are smeared edges.
    // (a real surface crossing a cell fills roughly (CELL/1cm)² voxels; streak fans fill far fewer)
    // Upper bound assumes 1 cm points; the actual value is set after cells are built from the
    // cloud's real density (street scans use 3 cm voxels, so cells hold far fewer points).
    val STRONG_CAP = max(3, ((CELL / 0.01f) * (CELL / 0.01f) * 0.25f).toInt())
    // A real floor/wall/table is wide in BOTH in-plane directions (rejects strips of curved surfaces).
    val MIN_PLANE_WIDTH = max(0.25f, 6 * CELL)
    // Looser tolerance used when growing an accepted plane across its whole physical surface.
    val GROW_TOL = max(0.04f, PLANE_TOL * 2.5f)
    // Smallest real object ≈ 40 cm² of surface.
    val MIN_CELLS = max(8, (0.004f / (CELL * CELL)).toInt())
    // ---- 1. cells ----
    val cellOf = IntArray(n)
    val map = LongIntMap(1 shl 16)
    var cx = IntArray(1 shl 14); var cy = IntArray(cx.size); var cz = IntArray(cx.size)
    var sx = FloatArray(cx.size); var sy = FloatArray(cx.size); var sz = FloatArray(cx.size); var cnt = IntArray(cx.size)
    var cells = 0
    for (i in 0 until n) {
      val x = pts.get(i * 3); val y = pts.get(i * 3 + 1); val z = pts.get(i * 3 + 2)
      val ix = floor(x / CELL).toInt(); val iy = floor(y / CELL).toInt(); val iz = floor(z / CELL).toInt()
      val k = key(ix, iy, iz)
      var c = map.get(k)
      if (c < 0) {
        if (cells == cx.size) {
          val ns = cx.size * 2
          cx = cx.copyOf(ns); cy = cy.copyOf(ns); cz = cz.copyOf(ns)
          sx = sx.copyOf(ns); sy = sy.copyOf(ns); sz = sz.copyOf(ns); cnt = cnt.copyOf(ns)
        }
        c = cells++
        map.put(k, c)
        cx[c] = ix; cy[c] = iy; cz[c] = iz
      }
      sx[c] += x; sy[c] += y; sz[c] += z; cnt[c]++
      cellOf[i] = c
    }
    // "Well-filled" = at least half of a typical SURFACE cell's count (75th percentile, so sparse
    // edge/streak cells don't drag it down), capped by the 1 cm rule.
    val p75 = cnt.copyOf(cells).also { it.sort() }.let { if (cells > 0) it[(cells * 3) / 4] else 1 }
    val STRONG_POINTS = if (p75 >= STRONG_CAP) STRONG_CAP.toFloat() else max(2f, p75 * 0.5f)
    val px = FloatArray(cells) { sx[it] / cnt[it] }
    val py = FloatArray(cells) { sy[it] / cnt[it] }
    val pz = FloatArray(cells) { sz[it] / cnt[it] }

    // ---- 2. large flat surfaces: floor/ground, walls, platforms (iterative RANSAC) ----
    // Removing these first is what lets objects separate: on phone depth, floor + walls + furniture
    // otherwise all touch and merge into one blob.
    val cellSeg = IntArray(cells) { -1 }
    val segments = ArrayList<Segment>()
    val rnd = Random(7)
    val minPlaneCells = max(40, (minPlaneArea / (CELL * CELL)).toInt())
    val planeNormals = ArrayList<FloatArray>() // nx, ny, nz, d, meanZ
    val planeMembers = ArrayList<IntArray>()
    val inPlane = BooleanArray(cells)
    val blocked = BooleanArray(cells) // patches rejected as "not a real plane" — excluded from further plane search
    val strictPlane = BooleanArray(cells) // tight-fit plane cells (vs cells added by region growing)
    var accepted = 0
    for (round in 0 until MAX_PLANES * 3) {
      if (accepted >= MAX_PLANES) break
      // Only well-filled cells can form a plane: sparse streak/bridge sheets must not become "walls".
      val free = IntArray(cells).let { buf ->
        var k = 0
        for (c in 0 until cells) if (!inPlane[c] && !blocked[c] && cnt[c] >= STRONG_POINTS) buf[k++] = c
        buf.copyOf(k)
      }
      if (free.size < minPlaneCells) break
      val sample = if (free.size <= 15000) free else IntArray(15000) { free[rnd.nextInt(free.size)] }
      var best = 0
      var bp = floatArrayOf(0f, 0f, 1f, 0f)
      repeat(250) {
        val a = sample[rnd.nextInt(sample.size)]; val b = sample[rnd.nextInt(sample.size)]; val c = sample[rnd.nextInt(sample.size)]
        val ux = px[b] - px[a]; val uy = py[b] - py[a]; val uz = pz[b] - pz[a]
        val vx = px[c] - px[a]; val vy = py[c] - py[a]; val vz = pz[c] - pz[a]
        var nx = uy * vz - uz * vy; var ny = uz * vx - ux * vz; var nz = ux * vy - uy * vx
        val len = sqrt(nx * nx + ny * ny + nz * nz)
        if (len < 1e-6f) return@repeat
        nx /= len; ny /= len; nz /= len
        val d = -(nx * px[a] + ny * py[a] + nz * pz[a])
        var inl = 0
        for (s in sample) if (abs(nx * px[s] + ny * py[s] + nz * pz[s] + d) < PLANE_TOL) inl++
        if (inl > best) { best = inl; bp = floatArrayOf(nx, ny, nz, d) }
      }
      if (best.toLong() * free.size / sample.size < minPlaneCells) break
      // Inliers, then keep only the largest connected patch (so a coplanar box side elsewhere isn't swallowed).
      val isIn = BooleanArray(cells)
      for (c in free) if (abs(bp[0] * px[c] + bp[1] * py[c] + bp[2] * pz[c] + bp[3]) < PLANE_TOL) isIn[c] = true
      val patch = largestPatch(free, isIn, cx, cy, cz, map)
      if (patch.size < minPlaneCells) break
      // In-plane extents: axis u ⟂ normal (horizontal where possible), v = n × u.
      var ux = -bp[1]; var uy = bp[0]; var uz = 0f
      if (ux * ux + uy * uy < 1e-4f) { ux = 1f; uy = 0f; uz = 0f } // horizontal plane: any horizontal axis
      val ul = sqrt(ux * ux + uy * uy + uz * uz); ux /= ul; uy /= ul; uz /= ul
      val vx = bp[1] * uz - bp[2] * uy; val vy = bp[2] * ux - bp[0] * uz; val vz = bp[0] * uy - bp[1] * ux
      var uMin = Float.MAX_VALUE; var uMax = -Float.MAX_VALUE; var vMin = Float.MAX_VALUE; var vMax = -Float.MAX_VALUE
      for (c in patch) {
        val u = px[c] * ux + py[c] * uy + pz[c] * uz
        val v = px[c] * vx + py[c] * vy + pz[c] * vz
        if (u < uMin) uMin = u; if (u > uMax) uMax = u
        if (v < vMin) vMin = v; if (v > vMax) vMax = v
      }
      if (min(uMax - uMin, vMax - vMin) < MIN_PLANE_WIDTH) {
        for (c in patch) blocked[c] = true // a strip of a curved object, not a wall/floor
        continue
      }
      accepted++
      // Re-centre the plane on its patch, then REGION-GROW: absorb connected cells within a looser
      // tolerance. Real phone walls are layered (tracking drift between passes) and slightly bowed,
      // so a strict fit alone leaves the surface as a patchwork of "wall" and "object".
      bp[3] = -patch.map { (bp[0] * px[it] + bp[1] * py[it] + bp[2] * pz[it]).toDouble() }.average().toFloat()
      val grown = ArrayList<Int>(patch.size * 2)
      val inGrow = BooleanArray(cells)
      for (c in patch) { inGrow[c] = true; grown += c; strictPlane[c] = true }
      var head = 0
      while (head < grown.size) {
        val c = grown[head++]
        for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
          val nb = map.get(key(cx[c] + dx, cy[c] + dy, cz[c] + dz))
          if (nb < 0 || inGrow[nb] || inPlane[nb]) continue
          if (abs(bp[0] * px[nb] + bp[1] * py[nb] + bp[2] * pz[nb] + bp[3]) < GROW_TOL) { inGrow[nb] = true; grown += nb }
        }
      }
      val members = grown.toIntArray()
      for (c in members) inPlane[c] = true
      planeNormals += floatArrayOf(bp[0], bp[1], bp[2], bp[3], members.map { pz[it] }.average().toFloat())
      planeMembers += members
    }
    // Name the planes: lowest horizontal = ground/floor; other horizontal = platform; vertical = wall.
    // ---- merge nearly-parallel planes that touch (one bowed/bent wall fitted as two planes) ----
    if (planeNormals.size > 1) {
      val owner = IntArray(cells) { -1 }
      for (i in planeMembers.indices) for (c in planeMembers[i]) owner[c] = i
      val parent = IntArray(planeNormals.size) { it }
      fun find(x: Int): Int { var a = x; while (parent[a] != a) a = parent[a]; return a }
      fun centroid(m: IntArray) = floatArrayOf(
        m.map { px[it] }.average().toFloat(), m.map { py[it] }.average().toFloat(), m.map { pz[it] }.average().toFloat(),
      )
      fun offset(p: FloatArray, c: FloatArray) = abs(p[0] * c[0] + p[1] * c[1] + p[2] * c[2] + p[3])
      val cents = planeMembers.map { centroid(it) }
      for (i in planeNormals.indices) for (j in i + 1 until planeNormals.size) {
        val a = planeNormals[i]; val b = planeNormals[j]
        if (abs(a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) < 0.978f) continue // > ~12° apart
        if (offset(a, cents[j]) > 2 * GROW_TOL || offset(b, cents[i]) > 2 * GROW_TOL) continue // parallel but separate (e.g. floor vs table)
        val (small, other) = if (planeMembers[i].size <= planeMembers[j].size) i to j else j to i
        var touch = false
        loop@ for (c in planeMembers[small]) for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
          val nb = map.get(key(cx[c] + dx, cy[c] + dy, cz[c] + dz))
          if (nb >= 0 && owner[nb] == other) { touch = true; break@loop }
        }
        if (touch) parent[find(j)] = find(i)
      }
      val groups = planeNormals.indices.groupBy { find(it) }
      if (groups.size < planeNormals.size) {
        val newN = ArrayList<FloatArray>(); val newM = ArrayList<IntArray>()
        for ((_, idxs) in groups) {
          val main = idxs.maxByOrNull { planeMembers[it].size }!!
          val members = idxs.flatMap { planeMembers[it].asIterable() }.toIntArray()
          val n0 = planeNormals[main]
          val d = -members.map { (n0[0] * px[it] + n0[1] * py[it] + n0[2] * pz[it]).toDouble() }.average().toFloat()
          newN += floatArrayOf(n0[0], n0[1], n0[2], d, members.map { pz[it] }.average().toFloat())
          newM += members
        }
        planeNormals.clear(); planeNormals.addAll(newN)
        planeMembers.clear(); planeMembers.addAll(newM)
      }
    }

    val planeSegIds = IntArray(planeNormals.size)
    val horizontal = planeNormals.indices.filter { abs(planeNormals[it][2]) > 0.9f }
    val floorIdx = horizontal.minByOrNull { planeNormals[it][4] }
    var wallN = 0
    for (i in planeNormals.indices) {
      val nz = abs(planeNormals[i][2])
      val (kind, color) = when {
        i == floorIdx -> "ground / floor" to GROUND_COLOR
        nz > 0.9f -> "platform / table top" to PLATFORM_COLOR
        nz < 0.3f -> "wall" to WALL_COLORS[wallN++ % WALL_COLORS.size]
        else -> "sloped surface" to SLOPE_COLOR
      }
      val s = Segment(segments.size, kind, color)
      segments += s
      for (c in planeMembers[i]) cellSeg[c] = s.id
      planeSegIds[i] = s.id
      if (i == floorIdx) {
        // Also take depth noise just under the floor (up to 30 cm below it).
        val p = planeNormals[i]
        val up = if (p[2] > 0) 1f else -1f
        for (c in 0 until cells) if (cellSeg[c] < 0) {
          val h = (p[0] * px[c] + p[1] * py[c] + p[2] * pz[c] + p[3]) * up
          if (h < PLANE_TOL && h > -0.3f) cellSeg[c] = s.id
        }
      }
    }

    // ---- 3. connected components through well-filled cells only ----
    // Sparse cells are mostly smeared edge pixels; linking through them glues objects together.
    val comp = IntArray(cells) { -1 }
    val compCells = ArrayList<IntArray>()
    val queue = IntArray(cells)
    fun strong(c: Int) = cnt[c] >= STRONG_POINTS
    for (start in 0 until cells) {
      if (cellSeg[start] >= 0 || comp[start] >= 0 || !strong(start)) continue
      val id = compCells.size
      var head = 0; var tail = 0
      queue[tail++] = start; comp[start] = id
      while (head < tail) {
        val c = queue[head++]
        for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
          if (dx == 0 && dy == 0 && dz == 0) continue
          val nb = map.get(key(cx[c] + dx, cy[c] + dy, cz[c] + dz))
          if (nb >= 0 && cellSeg[nb] < 0 && comp[nb] < 0 && strong(nb)) { comp[nb] = id; queue[tail++] = nb }
        }
      }
      compCells += queue.copyOfRange(0, tail)
    }
    // A weak cell joins an object only if it is clearly part of its surface: touching at least
    // WEAK_JOIN_MIN well-filled cells of that same object. Otherwise it's noise (ray streaks,
    // flying pixels) and is kept OUT of the objects.
    val weakJoin = IntArray(cells) { -1 }
    val nbIds = IntArray(27)
    for (c in 0 until cells) {
      if (cellSeg[c] >= 0 || comp[c] >= 0) continue
      var m = 0
      for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
        val nb = map.get(key(cx[c] + dx, cy[c] + dy, cz[c] + dz))
        if (nb >= 0 && comp[nb] >= 0) nbIds[m++] = comp[nb]
      }
      // Count votes per object among the (at most 26) neighbours.
      var bestComp = -1
      var bestVotes = 0
      for (i in 0 until m) {
        var votes = 0
        for (j in 0 until m) if (nbIds[j] == nbIds[i]) votes++
        if (votes > bestVotes) { bestVotes = votes; bestComp = nbIds[i] }
      }
      if (bestVotes >= WEAK_JOIN_MIN) weakJoin[c] = bestComp
    }

    // ---- 4. classify components by shape ----
    var noise: Segment? = null
    var paletteIdx = 0
    val compSeg = IntArray(compCells.size) { -1 }
    for (ci in compCells.indices.sortedByDescending { compCells[it].size }) {
      val members = compCells[ci]
      if (members.size < MIN_CELLS) {
        val ns = noise ?: Segment(segments.size, "noise", NOISE_COLOR).also { noise = it; segments += it }
        for (c in members) cellSeg[c] = ns.id
        compSeg[ci] = ns.id
        continue
      }
      // Leftover piece of a wall/floor (e.g. a drifted layer)? If most of it lies within a plane's
      // grow tolerance, give it back to that plane instead of calling it an object.
      var mergedInto = -1
      for (pi in planeNormals.indices) {
        val p = planeNormals[pi]
        var near = 0
        for (c in members) if (abs(p[0] * px[c] + p[1] * py[c] + p[2] * pz[c] + p[3]) < GROW_TOL * 1.5f) near++
        if (near >= members.size * 0.7f) { mergedInto = planeSegIds[pi]; break }
      }
      if (mergedInto >= 0) {
        for (c in members) cellSeg[c] = mergedInto
        compSeg[ci] = mergedInto
        continue
      }
      var zmin = Float.MAX_VALUE; var zmax = -Float.MAX_VALUE
      var mx = 0.0; var my = 0.0
      for (c in members) { zmin = min(zmin, pz[c]); zmax = max(zmax, pz[c]); mx += px[c]; my += py[c] }
      mx /= members.size; my /= members.size
      var sxx = 0.0; var syy = 0.0; var sxy = 0.0
      for (c in members) { val ddx = px[c] - mx; val ddy = py[c] - my; sxx += ddx * ddx; syy += ddy * ddy; sxy += ddx * ddy }
      sxx /= members.size; syy /= members.size; sxy /= members.size
      // Horizontal PCA: length along the main axis and thickness across it, orientation-independent.
      val tr = sxx + syy
      val det = sxx * syy - sxy * sxy
      val disc = sqrt(max(0.0, tr * tr / 4 - det))
      val length = 4 * sqrt(max(0.0, tr / 2 + disc)).toFloat()
      val thick = 4 * sqrt(max(0.0, tr / 2 - disc)).toFloat()
      val h = zmax - zmin + CELL
      val (kind, color) = when {
        h >= 1.0f && h >= 3f * max(length, CELL * 2) -> "pole / post" to POLE_COLOR
        h >= 0.8f && length >= 1.0f && thick < 0.25f * length -> "wall / panel" to WALL_COLORS[0]
        else -> "object" to PALETTE[paletteIdx++ % PALETTE.size]
      }
      val s = Segment(segments.size, kind, color)
      segments += s
      for (c in members) cellSeg[c] = s.id
      compSeg[ci] = s.id
    }
    for (c in 0 until cells) if (cellSeg[c] < 0 && weakJoin[c] >= 0) cellSeg[c] = compSeg[weakJoin[c]]

    // Region growing can swallow the bottom few cm of objects standing on a surface. Find grown
    // (non-strict) plane cells next to an object; later, per POINT, the ones that rise above the
    // plane surface go back to the object and the ones on the surface stay with the plane.
    val planeOfSeg = IntArray(segments.size) { -1 }
    for (pi in planeSegIds.indices) planeOfSeg[planeSegIds[pi]] = pi
    fun isObjectSeg(id: Int) = id >= 0 && planeOfSeg[id] < 0 && segments[id].kind != "noise"
    val reclaim = IntArray(cells) { -1 } // object segment that may own the raised points of this cell
    repeat(3) {
      val next = reclaim.copyOf()
      for (c in 0 until cells) {
        val sId = cellSeg[c]
        if (sId < 0 || planeOfSeg[sId] < 0 || strictPlane[c] || reclaim[c] >= 0) continue
        loop@ for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
          val nb = map.get(key(cx[c] + dx, cy[c] + dy, cz[c] + dz))
          if (nb < 0) continue
          val t = if (isObjectSeg(cellSeg[nb])) cellSeg[nb] else reclaim[nb]
          if (t >= 0) { next[c] = t; break@loop }
        }
      }
      next.copyInto(reclaim)
    }
    if (noise == null && (0 until cells).any { cellSeg[it] < 0 }) {
      noise = Segment(segments.size, "noise", NOISE_COLOR).also { segments += it }
    }

    // Which side of each plane an object sits on (+1 / −1), from the object's cell centroid.
    val objSum = HashMap<Int, FloatArray>()
    val objBox = HashMap<Int, FloatArray>() // minX, minY, minZ, maxX, maxY, maxZ of object cell centroids
    for (c in 0 until cells) {
      val id = cellSeg[c]
      if (!isObjectSeg(id)) continue
      val a = objSum.getOrPut(id) { FloatArray(4) }
      a[0] += px[c]; a[1] += py[c]; a[2] += pz[c]; a[3] += 1f
      val b = objBox.getOrPut(id) { floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE) }
      b[0] = min(b[0], px[c]); b[1] = min(b[1], py[c]); b[2] = min(b[2], pz[c])
      b[3] = max(b[3], px[c]); b[4] = max(b[4], py[c]); b[5] = max(b[5], pz[c])
    }
    /** Is the point inside the object's footprint, extended toward the plane by the grow tolerance? */
    fun inFootprint(obj: Int, plane: Int, x: Float, y: Float, z: Float): Boolean {
      val b = objBox[obj] ?: return false
      val p = planeNormals[plane]
      val v = floatArrayOf(x, y, z)
      for (k in 0..2) {
        val m = max(CELL, abs(p[k]) * (GROW_TOL + CELL)) // reach toward the plane only along its normal
        if (v[k] < b[k] - m || v[k] > b[k + 3] + m) return false
      }
      return true
    }
    val sideCache = HashMap<Long, Float>()
    fun objSideOf(obj: Int, plane: Int): Float = sideCache.getOrPut(obj.toLong() * 64 + plane) {
      val a = objSum[obj] ?: return@getOrPut 1f
      val p = planeNormals[plane]
      if (p[0] * a[0] / a[3] + p[1] * a[1] / a[3] + p[2] * a[2] / a[3] + p[3] >= 0) 1f else -1f
    }

    // ---- per-point labels + stats ----
    val labels = IntArray(n)
    for (i in 0 until n) {
      val c = cellOf[i]
      var sId = cellSeg[c].let { if (it < 0) (noise?.id ?: 0) else it }
      val target = reclaim[c]
      if (target >= 0 && planeOfSeg.getOrElse(sId) { -1 } >= 0) {
        // Raised above the plane surface → part of the object standing on it.
        val p = planeNormals[planeOfSeg[sId]]
        val d = p[0] * pts.get(i * 3) + p[1] * pts.get(i * 3 + 1) + p[2] * pts.get(i * 3 + 2) + p[3]
        val objSide = objSideOf(target, planeOfSeg[sId])
        // Only points on the object's side of the surface (e.g. above a table), clearly off it.
        if (d * objSide > PLANE_TOL &&
          inFootprint(target, planeOfSeg[sId], pts.get(i * 3), pts.get(i * 3 + 1), pts.get(i * 3 + 2))
        ) sId = target
      }
      labels[i] = sId
      val s = segments.getOrNull(sId) ?: continue
      s.count++
      for (k in 0..2) {
        val v = pts.get(i * 3 + k)
        if (v < s.min[k]) s.min[k] = v
        if (v > s.max[k]) s.max[k] = v
      }
    }
    return Result(labels, segments)
  }

  /** Colours for display: segment colour, lightly shaded by height for depth perception. */
  fun colours(pts: FloatBuffer, n: Int, r: Result): ByteBuffer {
    var zlo = Float.MAX_VALUE; var zhi = -Float.MAX_VALUE
    for (i in 0 until n) { val z = pts.get(i * 3 + 2); if (z < zlo) zlo = z; if (z > zhi) zhi = z }
    val span = max(1e-3f, zhi - zlo)
    val out = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
    for (i in 0 until n) {
      val c = r.segments[r.labels[i]].color
      val shade = 0.7f + 0.3f * ((pts.get(i * 3 + 2) - zlo) / span)
      out.put((((c shr 16) and 0xFF) * shade).toInt().toByte())
        .put((((c shr 8) and 0xFF) * shade).toInt().toByte())
        .put(((c and 0xFF) * shade).toInt().toByte())
        .put(255.toByte())
    }
    out.position(0)
    return out
  }

  /** Writes <base>.objects.ply / .pcd (colour + per-point label) and <base>.objects.json (legend). */
  fun save(base: String, pts: FloatBuffer, n: Int, r: Result) {
    val legend = JSONObject()
      .put("method", "geometric: ground plane (RANSAC) + connected components + shape rules")
      .put("segments", JSONArray(r.segments.map { it.toJson() }))
    BufferedOutputStream(FileOutputStream(File("$base.objects.ply"))).use { out ->
      out.write(
        ("ply\nformat binary_little_endian 1.0\ncomment PoleCheck object segmentation, metres, Z up\n" +
          "element vertex $n\nproperty float x\nproperty float y\nproperty float z\n" +
          "property uchar red\nproperty uchar green\nproperty uchar blue\nproperty int label\nend_header\n").toByteArray(),
      )
      val bb = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
      for (i in 0 until n) {
        val c = r.segments[r.labels[i]].color
        bb.clear()
        bb.putFloat(pts.get(i * 3)).putFloat(pts.get(i * 3 + 1)).putFloat(pts.get(i * 3 + 2))
        bb.put(((c shr 16) and 0xFF).toByte()).put(((c shr 8) and 0xFF).toByte()).put((c and 0xFF).toByte())
        bb.putInt(r.labels[i])
        out.write(bb.array())
      }
    }
    BufferedOutputStream(FileOutputStream(File("$base.objects.pcd"))).use { out ->
      out.write(
        ("# .PCD v0.7 - PoleCheck object segmentation, metres, Z up\nVERSION 0.7\nFIELDS x y z rgb label\n" +
          "SIZE 4 4 4 4 4\nTYPE F F F F U\nCOUNT 1 1 1 1 1\nWIDTH $n\nHEIGHT 1\nVIEWPOINT 0 0 0 1 0 0 0\n" +
          "POINTS $n\nDATA binary\n").toByteArray(),
      )
      val bb = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
      for (i in 0 until n) {
        bb.clear()
        bb.putFloat(pts.get(i * 3)).putFloat(pts.get(i * 3 + 1)).putFloat(pts.get(i * 3 + 2))
        bb.putFloat(java.lang.Float.intBitsToFloat(r.segments[r.labels[i]].color and 0xFFFFFF))
        bb.putInt(r.labels[i])
        out.write(bb.array())
      }
    }
    File("$base.objects.json").writeText(legend.toString(2))
  }

  /** Largest 26-connected group among the cells flagged in `isIn`. */
  private fun largestPatch(free: IntArray, isIn: BooleanArray, cx: IntArray, cy: IntArray, cz: IntArray, map: LongIntMap): IntArray {
    val seen = BooleanArray(isIn.size)
    val queue = IntArray(free.size)
    var best = IntArray(0)
    for (start in free) {
      if (!isIn[start] || seen[start]) continue
      var head = 0; var tail = 0
      queue[tail++] = start; seen[start] = true
      while (head < tail) {
        val c = queue[head++]
        for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
          val nb = map.get(key(cx[c] + dx, cy[c] + dy, cz[c] + dz))
          if (nb >= 0 && isIn[nb] && !seen[nb]) { seen[nb] = true; queue[tail++] = nb }
        }
      }
      if (tail > best.size) best = queue.copyOfRange(0, tail)
    }
    return best
  }

  private fun key(ix: Int, iy: Int, iz: Int): Long =
    ((ix + (1 shl 20)).toLong() shl 42) or ((iy + (1 shl 20)).toLong() shl 21) or (iz + (1 shl 20)).toLong()
}
