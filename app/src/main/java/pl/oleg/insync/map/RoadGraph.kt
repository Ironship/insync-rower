package pl.oleg.insync.map

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class LatLon(val lat: Double, val lon: Double)

data class RegionMeta(
    val centerLat: Double,
    val centerLon: Double,
    val radiusM: Double,
    val createdAt: Long,
    val nodeCount: Int,
    val edgeCount: Int,
)

data class RangeResult(
    val geoJson: String?,
    val areaKm2: Double,
    val reachableNodes: Int,
    val clipped: Boolean,
)

data class LevelRangeResult(
    val level: Int,
    val bandGeoJson: String?,
    val reachableGeoJson: String?,
    val reachableAreaKm2: Double,
    val bandAreaKm2: Double,
    val reachableNodes: Int,
    val clipped: Boolean,
)

/** Compact road graph: nodes with elevation, directed edges with length and elevation delta. */
class RoadGraph(
    val lat: FloatArray,
    val lon: FloatArray,
    val ele: FloatArray,
    val offsets: IntArray,
    val to: IntArray,
    val lenM: FloatArray,
    val dEle: FloatArray,
) {
    val nodeCount: Int get() = lat.size
    val directedEdgeCount: Int get() = to.size

    fun nearestNode(lat0: Double, lon0: Double): Pair<Int, Double> {
        var best = Int.MAX_VALUE
        var bestDist = Double.MAX_VALUE
        val cosLat = cos(Math.toRadians(lat0))
        for (i in lat.indices) {
            val dy = (lat[i] - lat0) * 110540.0
            val dx = (lon[i] - lon0) * 111320.0 * cosLat
            val d2 = dx * dx + dy * dy
            if (d2 < bestDist) {
                bestDist = d2
                best = i
            }
        }
        return Pair(best, sqrt(bestDist))
    }

    fun save(file: File) {
        file.parentFile?.mkdirs()
        DataOutputStream(BufferedOutputStream(file.outputStream())).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(VERSION)
            out.writeInt(nodeCount)
            for (i in lat.indices) {
                out.writeFloat(lat[i])
                out.writeFloat(lon[i])
                out.writeFloat(ele[i])
            }
            for (v in offsets) out.writeInt(v)
            out.writeInt(to.size)
            for (e in to.indices) {
                out.writeInt(to[e])
                out.writeFloat(lenM[e])
                out.writeFloat(dEle[e])
            }
        }
    }

    companion object {
        private const val MAGIC = 0x494E5347
        private const val VERSION = 1

        fun load(file: File): RoadGraph? {
            if (!file.isFile) return null
            return try {
                DataInputStream(BufferedInputStream(file.inputStream())).use { inp ->
                    if (inp.readInt() != MAGIC) return null
                    if (inp.readInt() != VERSION) return null
                    val n = inp.readInt()
                    if (n <= 0 || n > 2_000_000) return null
                    val lat = FloatArray(n)
                    val lon = FloatArray(n)
                    val ele = FloatArray(n)
                    for (i in 0 until n) {
                        lat[i] = inp.readFloat()
                        lon[i] = inp.readFloat()
                        ele[i] = inp.readFloat()
                    }
                    val offsets = IntArray(n + 1)
                    for (i in 0..n) offsets[i] = inp.readInt()
                    val e = inp.readInt()
                    if (e < 0 || e > 4_000_000) return null
                    val to = IntArray(e)
                    val len = FloatArray(e)
                    val dEle = FloatArray(e)
                    for (i in 0 until e) {
                        to[i] = inp.readInt()
                        len[i] = inp.readFloat()
                        dEle[i] = inp.readFloat()
                    }
                    RoadGraph(lat, lon, ele, offsets, to, len, dEle)
                }
            } catch (_: Throwable) {
                null
            }
        }
    }
}

object RangeEngine {
    private const val EPS = 1e-9

    /**
     * Battery-aware range polygon: Dijkstra over the road graph where each edge costs
     * flat consumption + climbing energy, then a buffered grid mask around reachable
     * roads converted into smoothed GeoJSON polygons.
     */
    fun compute(
        graph: RoadGraph,
        meta: RegionMeta,
        startLat: Double,
        startLon: Double,
        budgetWh: Double,
        baseWhPerKm: Double,
        climbWhPerM: Double,
        onStage: ((String) -> Unit)? = null,
    ): RangeResult {
        val one = computeLevels(
            graph, meta, startLat, startLon, budgetWh, baseWhPerKm, climbWhPerM,
            doubleArrayOf(1.0), onStage,
        ).firstOrNull() ?: return RangeResult(null, 0.0, 0, false)
        return RangeResult(one.reachableGeoJson, one.reachableAreaKm2, one.reachableNodes, one.clipped)
    }

    /**
     * Computes range masks for several assist/consumption factors in one pass.
     * factors[i] is the relative consumption multiplier of level i + 1; factors must be
     * positive and non-decreasing (higher assist -> smaller range).
     *
     * Returns, for each level, the full reachable polygon (used for its outline) and the
     * band polygon (area reachable at this level but not at the next higher level), so the
     * map can paint distinct concentric zones from green (level 1) to red (highest level).
     */
    fun computeLevels(
        graph: RoadGraph,
        meta: RegionMeta,
        startLat: Double,
        startLon: Double,
        budgetWh: Double,
        baseWhPerKm: Double,
        climbWhPerM: Double,
        factors: DoubleArray,
        onStage: ((String) -> Unit)? = null,
    ): List<LevelRangeResult> {
        if (factors.isEmpty()) return emptyList()
        if (budgetWh <= 0.5 || graph.nodeCount == 0) {
            return factors.indices.map {
                LevelRangeResult(it + 1, null, null, 0.0, 0.0, 0, false)
            }
        }
        val count = factors.size
        val safeFactors = DoubleArray(count) {
            val f = factors[it]
            if (f.isFinite() && f > 0.0) f else 1.0
        }
        val minFactor = safeFactors.minOrNull() ?: 1.0
        val maxThreshold = budgetWh / minFactor

        val n = graph.nodeCount
        val dist = DoubleArray(n) { Double.POSITIVE_INFINITY }
        val (startNode, _) = graph.nearestNode(startLat, startLon)
        dist[startNode] = 0.0
        val heap = MinHeap(1024)
        heap.push(startNode, 0.0)
        while (!heap.isEmpty) {
            val u = heap.pop()
            val du = heap.lastCost
            if (du > dist[u] + EPS) continue
            if (du > maxThreshold + EPS) break
            val from = graph.offsets[u]
            val until = graph.offsets[u + 1]
            for (e in from until until) {
                val v = graph.to[e]
                val cost = edgeCost(graph.lenM[e], graph.dEle[e], baseWhPerKm, climbWhPerM)
                val nd = du + cost
                if (nd <= maxThreshold + EPS && nd < dist[v] - EPS) {
                    dist[v] = nd
                    heap.push(v, nd)
                }
            }
        }

        // Grid covering the downloaded region (approx. square cells in metres).
        val cosLat = cos(Math.toRadians(meta.centerLat))
        val dLat = meta.radiusM / 111320.0
        val dLon = meta.radiusM / (111320.0 * cosLat)
        val latN = meta.centerLat + dLat
        val latS = meta.centerLat - dLat
        val lonW = meta.centerLon - dLon
        val lonE = meta.centerLon + dLon
        val cols = max(48, Math.ceil(2.0 * meta.radiusM / 160.0).toInt()).coerceAtMost(180)
        val rows = cols
        val cellM = 2.0 * meta.radiusM / cols
        val cellAreaKm2 = (cellM / 1000.0) * (cellM / 1000.0)

        fun gx(lon: Double): Int = ((lon - lonW) / (lonE - lonW) * cols).toInt().coerceIn(0, cols - 1)
        fun gy(lat: Double): Int = ((latN - lat) / (latN - latS) * rows).toInt().coerceIn(0, rows - 1)

        val startGx = gx(startLon)
        val startGy = gy(startLat)
        val clipLimit = meta.radiusM * 0.92

        val masks = Array(count) { BooleanArray(cols * rows) }
        val reachableNodes = IntArray(count)
        val clippedFlags = BooleanArray(count)

        for (idx in 0 until count) {
            val threshold = budgetWh / safeFactors[idx]
            val mask = masks[idx]

            fun mark(ix: Int, iy: Int) {
                for (dy in -1..1) {
                    val y = iy + dy
                    if (y !in 0 until rows) continue
                    for (dx in -1..1) {
                        val x = ix + dx
                        if (x in 0 until cols) mask[y * cols + x] = true
                    }
                }
            }

            fun line(ax: Int, ay: Int, bx: Int, by: Int) {
                var x = ax
                var y = ay
                val dx = abs(bx - ax)
                val sx = if (ax < bx) 1 else -1
                val dy = -abs(by - ay)
                val sy = if (ay < by) 1 else -1
                var err = dx + dy
                while (true) {
                    mark(x, y)
                    if (x == bx && y == by) break
                    val e2 = 2 * err
                    if (e2 >= dy) {
                        err += dy
                        x += sx
                    }
                    if (e2 <= dx) {
                        err += dx
                        y += sy
                    }
                }
            }

            mark(startGx, startGy)
            var reach = 0
            var clipped = false
            for (u in 0 until n) {
                val du = dist[u]
                if (du > threshold + EPS) continue
                reach++
                val latU = graph.lat[u].toDouble()
                val lonU = graph.lon[u].toDouble()
                val ax = gx(lonU)
                val ay = gy(latU)
                if (distanceM(meta.centerLat, meta.centerLon, latU, lonU) > clipLimit) clipped = true
                val from = graph.offsets[u]
                val until = graph.offsets[u + 1]
                for (e in from until until) {
                    val v = graph.to[e]
                    val latV = graph.lat[v].toDouble()
                    val lonV = graph.lon[v].toDouble()
                    val cost = edgeCost(graph.lenM[e], graph.dEle[e], baseWhPerKm, climbWhPerM)
                    if (cost <= EPS) continue
                    if (du + cost <= threshold + EPS) {
                        line(ax, ay, gx(lonV), gy(latV))
                    } else {
                        val frac = ((threshold - du) / cost).toFloat()
                        if (frac > 0.02f) {
                            val latP = latU + (latV - latU) * frac
                            val lonP = lonU + (lonV - lonU) * frac
                            line(ax, ay, gx(lonP), gy(latP))
                        }
                    }
                }
            }
            reachableNodes[idx] = reach
            clippedFlags[idx] = clipped
        }

        onStage?.invoke("Rysuję obszar zasięgu…")
        val results = ArrayList<LevelRangeResult>(count)
        for (idx in 0 until count) {
            val mask = masks[idx]
            var filled = 0
            for (b in mask) if (b) filled++
            val (reachableGeo, reachablePolyArea) = if (filled > 0) {
                buildGeoJson(mask, cols, rows, latN, latS, lonW, lonE)
            } else {
                Pair(null, 0.0)
            }
            val bandMask = if (idx < count - 1) {
                val inner = masks[idx + 1]
                BooleanArray(mask.size) { i -> mask[i] && !inner[i] }
            } else {
                mask
            }
            var bandFilled = 0
            for (b in bandMask) if (b) bandFilled++
            val (bandGeo, bandPolyArea) = if (bandFilled > 0) {
                buildGeoJson(bandMask, cols, rows, latN, latS, lonW, lonE)
            } else {
                Pair(null, 0.0)
            }
            results.add(
                LevelRangeResult(
                    level = idx + 1,
                    bandGeoJson = bandGeo,
                    reachableGeoJson = reachableGeo,
                    reachableAreaKm2 = if (reachableGeo != null) reachablePolyArea else filled * cellAreaKm2,
                    bandAreaKm2 = if (bandGeo != null) bandPolyArea else bandFilled * cellAreaKm2,
                    reachableNodes = reachableNodes[idx],
                    clipped = clippedFlags[idx],
                ),
            )
        }
        return results
    }

    private fun edgeCost(lenM: Float, dEle: Float, baseWhPerKm: Double, climbWhPerM: Double): Double {
        return (lenM / 1000.0) * baseWhPerKm + max(0f, dEle).toDouble() * climbWhPerM
    }

    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * r * Math.asin(min(1.0, sqrt(a)))
    }

    // ---- grid mask -> GeoJSON polygons ----

    private data class DPoint(val x: Double, val y: Double)

    private fun buildGeoJson(
        mask: BooleanArray,
        cols: Int,
        rows: Int,
        latN: Double,
        latS: Double,
        lonW: Double,
        lonE: Double,
    ): Pair<String?, Double> {
        val edges = HashMap<Long, ArrayList<Long>>()
        fun key(x: Int, y: Int): Long = (x.toLong() shl 32) or (y.toLong() and 0xffffffffL)
        fun xOf(k: Long): Int = (k shr 32).toInt()
        fun yOf(k: Long): Int = k.toInt()
        fun cornerIndex(x: Int, y: Int): Long = y.toLong() * (cols + 1) + x
        fun addEdge(ax: Int, ay: Int, bx: Int, by: Int) {
            val k = key(ax, ay)
            edges.getOrPut(k) { ArrayList() }.add(key(bx, by))
        }
        for (y in 0 until rows) {
            for (x in 0 until cols) {
                if (!mask[y * cols + x]) continue
                if (y == 0 || !mask[(y - 1) * cols + x]) addEdge(x, y, x + 1, y)
                if (x == cols - 1 || !mask[y * cols + x + 1]) addEdge(x + 1, y, x + 1, y + 1)
                if (y == rows - 1 || !mask[(y + 1) * cols + x]) addEdge(x + 1, y + 1, x, y + 1)
                if (x == 0 || !mask[y * cols + x - 1]) addEdge(x, y + 1, x, y)
            }
        }
        if (edges.isEmpty()) return Pair(null, 0.0)

        val used = HashSet<Long>()
        fun pairKey(a: Long, b: Long): Long {
            val ai = cornerIndex(xOf(a), yOf(a))
            val bi = cornerIndex(xOf(b), yOf(b))
            return (ai shl 32) or bi
        }
        val loops = ArrayList<List<DPoint>>()
        for (startKey in edges.keys.toList()) {
            val outs = edges[startKey] ?: continue
            for (first in outs.toList()) {
                val ek = pairKey(startKey, first)
                if (used.contains(ek)) continue
                used.add(ek)
                val ring = ArrayList<Long>()
                ring.add(startKey)
                var prev = startKey
                var cur = first
                var closed = false
                while (true) {
                    ring.add(cur)
                    if (cur == startKey) {
                        closed = true
                        break
                    }
                    val nexts = edges[cur] ?: break
                    var next: Long? = null
                    for (cand in nexts) {
                        val k = pairKey(cur, cand)
                        if (!used.contains(k)) {
                            used.add(k)
                            next = cand
                            break
                        }
                    }
                    if (next == null) break
                    prev = cur
                    cur = next
                }
                if (closed && ring.size >= 5) {
                    ring.removeAt(ring.size - 1)
                    if (ring.size >= 4) {
                        loops.add(ring.map { DPoint(xOf(it).toDouble(), yOf(it).toDouble()) })
                    }
                }
            }
        }
        if (loops.isEmpty()) return Pair(null, 0.0)

        fun signedArea(r: List<DPoint>): Double {
            var s = 0.0
            for (i in r.indices) {
                val a = r[i]
                val b = r[(i + 1) % r.size]
                s += a.x * b.y - b.x * a.y
            }
            return s / 2.0
        }

        fun pointInRing(p: DPoint, ring: List<DPoint>): Boolean {
            var inside = false
            var j = ring.size - 1
            for (i in ring.indices) {
                val a = ring[i]
                val b = ring[j]
                if ((a.y > p.y) != (b.y > p.y)) {
                    val xCross = (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x
                    if (p.x < xCross) inside = !inside
                }
                j = i
            }
            return inside
        }

        fun smooth(ring: List<DPoint>): List<DPoint> {
            var cur = ring
            repeat(3) {
                val out = ArrayList<DPoint>(cur.size * 2)
                for (i in cur.indices) {
                    val a = cur[i]
                    val b = cur[(i + 1) % cur.size]
                    out.add(DPoint(0.75 * a.x + 0.25 * b.x, 0.75 * a.y + 0.25 * b.y))
                    out.add(DPoint(0.25 * a.x + 0.75 * b.x, 0.25 * a.y + 0.75 * b.y))
                }
                cur = out
            }
            return simplifyClosed(cur, 0.14)
        }

        data class Poly(val outer: List<DPoint>, val area: Double, val holes: MutableList<List<DPoint>> = ArrayList())

        val outers = ArrayList<Poly>()
        val holes = ArrayList<List<DPoint>>()
        for (loop in loops) {
            val a = signedArea(loop)
            if (a > 0) outers.add(Poly(loop, a)) else holes.add(loop)
        }
        // smooth everything first, keeping containment classification on smoothed rings
        val smoothedOuters = outers.map { it.copy(outer = smooth(it.outer)) }
        val smoothedHoles = holes.map { smooth(it) }
        for (h in smoothedHoles) {
            if (h.isEmpty()) continue
            var target: Poly? = null
            var targetArea = Double.MAX_VALUE
            for (o in smoothedOuters) {
                if (o.area < targetArea && pointInRing(h[0], o.outer)) {
                    target = o
                    targetArea = o.area
                }
            }
            target?.holes?.add(h)
        }

        // Powierzchnia faktycznie narysowanego poligonu (obrysy minus dziury),
        // przeliczona z jednostek siatki na km² w przybliżeniu prostokątnym.
        val midLat = (latN + latS) / 2.0
        val cellLonM = (lonE - lonW) / cols * 111320.0 * cos(Math.toRadians(midLat))
        val cellLatM = (latN - latS) / rows * 111320.0
        var netCells = 0.0
        for (poly in smoothedOuters) {
            if (poly.outer.size < 3) continue
            netCells += abs(signedArea(poly.outer))
            for (hole in poly.holes) {
                if (hole.size >= 3) netCells -= abs(signedArea(hole))
            }
        }
        val polygonAreaKm2 = max(0.0, netCells) * cellLonM * cellLatM / 1_000_000.0

        val sb = StringBuilder(8192)
        sb.append("{\"type\":\"FeatureCollection\",\"features\":[")
        var firstFeature = true
        for (poly in smoothedOuters) {
            if (poly.outer.size < 3) continue
            if (!firstFeature) sb.append(',')
            firstFeature = false
            sb.append("{\"type\":\"Feature\",\"properties\":{},\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[")
            appendRing(sb, poly.outer, cols, rows, latN, latS, lonW, lonE, wantCcw = true)
            for (hole in poly.holes) {
                if (hole.size < 3) continue
                sb.append(',')
                appendRing(sb, hole, cols, rows, latN, latS, lonW, lonE, wantCcw = false)
            }
            sb.append("]}}")
        }
        sb.append("]}")
        return Pair(if (firstFeature) null else sb.toString(), if (firstFeature) 0.0 else polygonAreaKm2)
    }

    private fun appendRing(
        sb: StringBuilder,
        ring: List<DPoint>,
        cols: Int,
        rows: Int,
        latN: Double,
        latS: Double,
        lonW: Double,
        lonE: Double,
        wantCcw: Boolean,
    ) {
        fun lonOf(x: Double) = lonW + (x / cols) * (lonE - lonW)
        fun latOf(y: Double) = latN - (y / rows) * (latN - latS)
        fun areaLL(points: List<Pair<Double, Double>>): Double {
            var s = 0.0
            for (i in points.indices) {
                val a = points[i]
                val b = points[(i + 1) % points.size]
                s += a.first * b.second - b.first * a.second
            }
            return s / 2.0
        }
        val pts = ring.map { Pair(lonOf(it.x), latOf(it.y)) }.toMutableList()
        val area = areaLL(pts)
        if ((wantCcw && area < 0) || (!wantCcw && area > 0)) pts.reverse()
        sb.append('[')
        var first = true
        fun appendPoint(p: Pair<Double, Double>) {
            if (!first) sb.append(',')
            first = false
            sb.append('[')
            appendNum(sb, p.first)
            sb.append(',')
            appendNum(sb, p.second)
            sb.append(']')
        }
        for (p in pts) appendPoint(p)
        appendPoint(pts[0])
        sb.append(']')
    }

    private fun appendNum(sb: StringBuilder, v: Double) {
        val rounded = Math.round(v * 100000.0) / 100000.0
        sb.append(rounded)
    }

    private fun simplifyClosed(ring: List<DPoint>, eps: Double): List<DPoint> {
        if (ring.size <= 5) return ring
        var far = 1
        var farD = -1.0
        val p0 = ring[0]
        for (i in 1 until ring.size) {
            val dx = ring[i].x - p0.x
            val dy = ring[i].y - p0.y
            val d = dx * dx + dy * dy
            if (d > farD) {
                farD = d
                far = i
            }
        }
        if (far <= 1 || far >= ring.size - 1) return ring
        val path1 = ArrayList<DPoint>(far + 1)
        for (i in 0..far) path1.add(ring[i])
        val path2 = ArrayList<DPoint>(ring.size - far + 1)
        for (i in far until ring.size) path2.add(ring[i])
        path2.add(ring[0])
        val s1 = rdp(path1, eps)
        val s2 = rdp(path2, eps)
        val res = ArrayList<DPoint>(s1.size + s2.size)
        for (i in 0 until s1.size - 1) res.add(s1[i])
        for (i in 0 until s2.size - 1) res.add(s2[i])
        return if (res.size >= 3) res else ring
    }

    private fun rdp(points: List<DPoint>, eps: Double): List<DPoint> {
        if (points.size <= 2) return points
        val stack = ArrayDeque<Pair<Int, Int>>()
        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.size - 1] = true
        stack.add(Pair(0, points.size - 1))
        val eps2 = eps * eps
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            var maxD = -1.0
            var idx = -1
            val pa = points[a]
            val pb = points[b]
            val dx = pb.x - pa.x
            val dy = pb.y - pa.y
            val len2 = dx * dx + dy * dy
            for (i in a + 1 until b) {
                val p = points[i]
                val d: Double = if (len2 < 1e-12) {
                    val ex = p.x - pa.x
                    val ey = p.y - pa.y
                    ex * ex + ey * ey
                } else {
                    val t = (((p.x - pa.x) * dx + (p.y - pa.y) * dy) / len2).coerceIn(0.0, 1.0)
                    val qx = pa.x + t * dx
                    val qy = pa.y + t * dy
                    val ex = p.x - qx
                    val ey = p.y - qy
                    ex * ex + ey * ey
                }
                if (d > maxD) {
                    maxD = d
                    idx = i
                }
            }
            if (idx != -1 && maxD > eps2) {
                keep[idx] = true
                stack.add(Pair(a, idx))
                stack.add(Pair(idx, b))
            }
        }
        val out = ArrayList<DPoint>()
        for (i in points.indices) if (keep[i]) out.add(points[i])
        return out
    }

    private class MinHeap(capacity: Int) {
        private var nodes = IntArray(capacity)
        private var costs = DoubleArray(capacity)
        private var size = 0
        var lastCost = 0.0
            private set

        val isEmpty: Boolean get() = size == 0

        fun push(node: Int, cost: Double) {
            if (size == nodes.size) {
                nodes = nodes.copyOf(nodes.size * 2)
                costs = costs.copyOf(costs.size * 2)
            }
            var i = size++
            nodes[i] = node
            costs[i] = cost
            while (i > 0) {
                val p = (i - 1) / 2
                if (costs[p] <= costs[i]) break
                swap(p, i)
                i = p
            }
        }

        fun pop(): Int {
            val result = nodes[0]
            lastCost = costs[0]
            size--
            if (size > 0) {
                nodes[0] = nodes[size]
                costs[0] = costs[size]
                var i = 0
                while (true) {
                    var smallest = i
                    val l = 2 * i + 1
                    val r = 2 * i + 2
                    if (l < size && costs[l] < costs[smallest]) smallest = l
                    if (r < size && costs[r] < costs[smallest]) smallest = r
                    if (smallest == i) break
                    swap(i, smallest)
                    i = smallest
                }
            }
            return result
        }

        private fun swap(a: Int, b: Int) {
            val tn = nodes[a]
            nodes[a] = nodes[b]
            nodes[b] = tn
            val tc = costs[a]
            costs[a] = costs[b]
            costs[b] = tc
        }
    }
}
