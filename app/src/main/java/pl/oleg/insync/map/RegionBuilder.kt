package pl.oleg.insync.map

import android.graphics.BitmapFactory
import android.util.JsonReader
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** Stores the downloaded offline region: meta, road graph and local map style JSON. */
class MapStore(context: android.content.Context) {
    private val appContext = context.applicationContext
    private val dir: File get() = File(appContext.filesDir, "map_region").apply { mkdirs() }
    private val metaFile get() = File(dir, "meta.json")
    private val graphFile get() = File(dir, "graph.bin")
    private val styleFile get() = File(dir, "style.json")
    private val prefs = appContext.getSharedPreferences("map_region", android.content.Context.MODE_PRIVATE)

    var tilesReady: Boolean
        get() = prefs.getBoolean("tiles_ready", false)
        set(value) { prefs.edit().putBoolean("tiles_ready", value).apply() }

    /** Older builds could mark the tile pack complete prematurely; make them re-check once. */
    fun migrateIfNeeded() {
        val version = prefs.getInt("schema_version", 0)
        if (version < 2) {
            prefs.edit().putBoolean("tiles_ready", false).putInt("schema_version", 2).apply()
            styleFile.delete()
        }
    }

    fun loadMeta(): RegionMeta? {
        val f = metaFile
        if (!f.isFile) return null
        return try {
            val o = org.json.JSONObject(f.readText(Charsets.UTF_8))
            RegionMeta(
                centerLat = o.getDouble("centerLat"),
                centerLon = o.getDouble("centerLon"),
                radiusM = o.getDouble("radiusM"),
                createdAt = o.optLong("createdAt", 0L),
                nodeCount = o.optInt("nodeCount", 0),
                edgeCount = o.optInt("edgeCount", 0),
            )
        } catch (_: Throwable) {
            null
        }
    }

    fun saveMeta(meta: RegionMeta) {
        val o = org.json.JSONObject()
            .put("centerLat", meta.centerLat)
            .put("centerLon", meta.centerLon)
            .put("radiusM", meta.radiusM)
            .put("createdAt", meta.createdAt)
            .put("nodeCount", meta.nodeCount)
            .put("edgeCount", meta.edgeCount)
        writeAtomic(metaFile, o.toString().toByteArray(Charsets.UTF_8))
    }

    fun saveGraph(graph: RoadGraph) {
        val tmp = File(dir, "graph.bin.tmp")
        graph.save(tmp)
        if (graphFile.exists()) graphFile.delete()
        if (!tmp.renameTo(graphFile)) {
            tmp.copyTo(graphFile, overwrite = true)
            tmp.delete()
        }
    }

    fun loadGraph(): RoadGraph? = RoadGraph.load(graphFile)

    fun saveStyleJson(json: String) {
        writeAtomic(styleFile, json.toByteArray(Charsets.UTF_8))
    }

    fun loadStyleJson(): String? {
        val f = styleFile
        if (!f.isFile) return null
        return try {
            f.readText(Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    fun clearRegionFiles() {
        metaFile.delete()
        graphFile.delete()
        styleFile.delete()
        tilesReady = false
    }

    private fun writeAtomic(file: File, bytes: ByteArray) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { it.write(bytes) }
        if (file.exists()) file.delete()
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }
}

object RegionBuilder {
    const val STYLE_URL = "https://tiles.openfreemap.org/styles/liberty"

    private val OVERPASS_ENDPOINTS = listOf(
        "https://overpass.openstreetmap.fr/api/interpreter",
        "https://overpass-api.de/api/interpreter",
    )
    private const val HIGHWAY_FILTER =
        "^(primary|secondary|tertiary|unclassified|residential|living_street|cycleway|road)$"

    fun build(
        centerLat: Double,
        centerLon: Double,
        radiusM: Double,
        onStage: (String) -> Unit,
    ): Pair<RoadGraph, RegionMeta> {
        onStage("Downloading roads (OpenStreetMap)…")
        val parsed = fetchWays(centerLat, centerLon, radiusM, onStage)
        if (parsed.nodeLat.size == 0 || parsed.rawFrom.size == 0) {
            throw IOException("No roads in the downloaded region")
        }
        onStage("Downloading elevations (DEM)…")
        val dem = fetchDem(centerLat, centerLon, radiusM, onStage)
        onStage("Building road graph…")
        val n = parsed.nodeLat.size
        val lat = DoubleArray(n) { parsed.nodeLat[it] }
        val lon = DoubleArray(n) { parsed.nodeLon[it] }
        val ele = FloatArray(n) { dem.sample(lat[it], lon[it]) }

        val rawCount = parsed.rawFrom.size
        val edgeLen = FloatArray(rawCount)
        val edgeDEle = FloatArray(rawCount)
        val valid = BooleanArray(rawCount)
        val outDeg = IntArray(n)
        for (e in 0 until rawCount) {
            val u = parsed.rawFrom[e]
            val v = parsed.rawTo[e]
            if (u == v) continue
            val len = distanceM(lat[u], lon[u], lat[v], lon[v]).toFloat()
            if (len < 0.5f) continue
            valid[e] = true
            edgeLen[e] = len
            edgeDEle[e] = ele[v] - ele[u]
            outDeg[u]++
        }
        val offsets = IntArray(n + 1)
        for (i in 0 until n) offsets[i + 1] = offsets[i] + outDeg[i]
        val total = offsets[n]
        if (total == 0) throw IOException("Road graph is empty")
        val cursor = offsets.copyOf()
        val to = IntArray(total)
        val len = FloatArray(total)
        val dEle = FloatArray(total)
        for (e in 0 until rawCount) {
            if (!valid[e]) continue
            val u = parsed.rawFrom[e]
            val pos = cursor[u]++
            to[pos] = parsed.rawTo[e]
            len[pos] = edgeLen[e]
            dEle[pos] = edgeDEle[e]
        }
        val graph = RoadGraph(
            lat = FloatArray(n) { lat[it].toFloat() },
            lon = FloatArray(n) { lon[it].toFloat() },
            ele = ele,
            offsets = offsets,
            to = to,
            lenM = len,
            dEle = dEle,
        )
        val meta = RegionMeta(
            centerLat = centerLat,
            centerLon = centerLon,
            radiusM = radiusM,
            createdAt = System.currentTimeMillis(),
            nodeCount = n,
            edgeCount = total,
        )
        return Pair(graph, meta)
    }

    fun fetchStyleJson(): String {
        val raw = httpGetText(STYLE_URL)
        return try {
            val root = org.json.JSONObject(raw)
            val sources = root.optJSONObject("sources")
                ?: throw IOException("No sources in the map style")
            val names = sources.keys().asSequence().toList()
            for (name in names) {
                val src = sources.optJSONObject(name) ?: continue
                val url = src.optString("url", "")
                if (url.isBlank()) continue
                try {
                    val tj = org.json.JSONObject(httpGetText(url))
                    val tiles = tj.optJSONArray("tiles")
                    if (tiles != null) {
                        src.remove("url")
                        src.put("tiles", tiles)
                        if (tj.has("minzoom")) src.put("minzoom", tj.get("minzoom"))
                        if (tj.has("maxzoom")) src.put("maxzoom", tj.get("maxzoom"))
                        if (tj.has("scheme")) src.put("scheme", tj.get("scheme"))
                        if (tj.has("bounds") && !src.has("bounds")) src.put("bounds", tj.get("bounds"))
                    }
                } catch (_: Throwable) {
                }
            }
            root.toString()
        } catch (e: IOException) {
            throw e
        } catch (_: Throwable) {
            throw IOException("Invalid map style")
        }
    }

    private fun httpGetText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20000
            readTimeout = 30000
            setRequestProperty("User-Agent", "InSyncRower/2.11 (offline map)")
        }
        try {
            val code = conn.responseCode
            if (code != 200) throw IOException("HTTP $code for $url")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    // ---------------------------------------------------------------------
    // Overpass JSON (streaming)
    // ---------------------------------------------------------------------

    private class ParsedWays {
        val nodeLat = DoubleVec()
        val nodeLon = DoubleVec()
        val rawFrom = IntVec()
        val rawTo = IntVec()
        val nodeIds = HashMap<Long, Int>(1 shl 16)
    }

    private fun fetchWays(
        centerLat: Double,
        centerLon: Double,
        radiusM: Double,
        onStage: (String) -> Unit,
    ): ParsedWays {
        val query =
            "[out:json][timeout:120];way[\"highway\"~\"$HIGHWAY_FILTER\"](around:${radiusM.toInt()},$centerLat,$centerLon);out body geom;"
        var lastError: Throwable? = null
        for (endpoint in OVERPASS_ENDPOINTS) {
            val conn = try {
                (URL(endpoint).openConnection() as HttpURLConnection)
            } catch (t: Throwable) {
                lastError = t
                continue
            }
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 20000
                conn.readTimeout = 150000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                conn.setRequestProperty("User-Agent", "InSyncRower/2.11 (offline map)")
                val body = "data=" + URLEncoder.encode(query, "UTF-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code != 200) {
                    val err = conn.errorStream?.bufferedReader()?.use { it.readText() }?.take(200) ?: ""
                    throw IOException("Overpass HTTP $code $err")
                }
                val parsed = ParsedWays()
                JsonReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                    reader.isLenient = true
                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "elements" -> {
                                reader.beginArray()
                                var count = 0
                                while (reader.hasNext()) {
                                    parseWay(reader, parsed)
                                    count++
                                    if (count % 500 == 0) onStage("Downloading roads (OSM)… $count")
                                }
                                reader.endArray()
                            }
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                }
                return parsed
            } catch (t: Throwable) {
                lastError = t
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("Failed to download roads: ${lastError?.message ?: "no connection"}")
    }

    private fun parseWay(reader: JsonReader, out: ParsedWays) {
        reader.beginObject()
        var nodes: LongVec? = null
        var geoLat: DoubleVec? = null
        var geoLon: DoubleVec? = null
        var tags: HashMap<String, String>? = null
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "nodes" -> {
                    val list = LongVec(8)
                    reader.beginArray()
                    while (reader.hasNext()) list.add(reader.nextLong())
                    reader.endArray()
                    nodes = list
                }
                "geometry" -> {
                    val las = DoubleVec(8)
                    val los = DoubleVec(8)
                    reader.beginArray()
                    while (reader.hasNext()) {
                        reader.beginObject()
                        var lat = 0.0
                        var lon = 0.0
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "lat" -> lat = reader.nextDouble()
                                "lon" -> lon = reader.nextDouble()
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        las.add(lat)
                        los.add(lon)
                    }
                    reader.endArray()
                    geoLat = las
                    geoLon = los
                }
                "tags" -> {
                    val map = HashMap<String, String>()
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val k = reader.nextName()
                        if (k == "oneway" || k == "oneway:bicycle" || k == "bicycle" || k == "access" || k == "junction") {
                            map[k] = reader.nextString()
                        } else {
                            reader.skipValue()
                        }
                    }
                    reader.endObject()
                    tags = map
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        val ns = nodes ?: return
        val las = geoLat ?: return
        val los = geoLon ?: return
        val count = minOf(ns.size, las.size, los.size)
        if (count < 2) return
        val tg = tags ?: emptyMap()
        val bicycle = tg["bicycle"]?.lowercase()
        if (bicycle == "no" || bicycle == "private") return
        val access = tg["access"]?.lowercase()
        if ((access == "no" || access == "private") && bicycle !in setOf("yes", "permissive", "designated")) return

        val oneway = tg["oneway"]?.lowercase() ?: ""
        val onewayBike = tg["oneway:bicycle"]?.lowercase() ?: ""
        var forward = true
        var backward = true
        when (onewayBike) {
            "no", "false", "0" -> { /* bidirectional for bicycles */ }
            "yes", "true", "1" -> backward = false
            else -> when (oneway) {
                "yes", "true", "1" -> backward = false
                "-1", "reverse" -> forward = false
                else -> if (tg["junction"]?.lowercase() == "roundabout") backward = false
            }
        }

        val idx = IntArray(count)
        for (i in 0 until count) {
            val id = ns[i]
            var index = out.nodeIds[id]
            if (index == null) {
                index = out.nodeLat.size
                out.nodeIds[id] = index
                out.nodeLat.add(las[i])
                out.nodeLon.add(los[i])
            }
            idx[i] = index
        }
        for (i in 0 until count - 1) {
            val a = idx[i]
            val b = idx[i + 1]
            if (a == b) continue
            if (forward) {
                out.rawFrom.add(a)
                out.rawTo.add(b)
            }
            if (backward) {
                out.rawFrom.add(b)
                out.rawTo.add(a)
            }
        }
    }

    // ---------------------------------------------------------------------
    // Elevation (AWS Terrain Tiles / Terrarium)
    // ---------------------------------------------------------------------

    private class DemTile(val w: Int, val h: Int, val data: FloatArray)

    private class DemSampler(private val z: Int, private val tiles: HashMap<Long, DemTile>) {
        fun sample(lat: Double, lon: Double): Float {
            val n = 1 shl z
            val xf = (lon + 180.0) / 360.0 * n
            val latR = Math.toRadians(lat)
            val yf = (1.0 - ln(tan(latR) + 1.0 / cos(latR)) / Math.PI) / 2.0 * n
            val tx = floor(xf).toInt()
            val ty = floor(yf).toInt()
            val tile = tiles[tileKey(tx, ty)] ?: return 0f
            val px = ((xf - tx) * tile.w - 0.5).toFloat()
            val py = ((yf - ty) * tile.h - 0.5).toFloat()
            val ix = floor(px.toDouble()).toInt()
            val iy = floor(py.toDouble()).toInt()
            val fx = px - ix
            val fy = py - iy
            fun at(i: Int, j: Int): Float {
                val ci = i.coerceIn(0, tile.w - 1)
                val cj = j.coerceIn(0, tile.h - 1)
                return tile.data[cj * tile.w + ci]
            }
            return at(ix, iy) * (1 - fx) * (1 - fy) +
                at(ix + 1, iy) * fx * (1 - fy) +
                at(ix, iy + 1) * (1 - fx) * fy +
                at(ix + 1, iy + 1) * fx * fy
        }
    }

    private fun tileKey(x: Int, y: Int): Long = (x.toLong() shl 32) or (y.toLong() and 0xffffffffL)

    private fun lonToTileX(lon: Double, z: Int): Double = (lon + 180.0) / 360.0 * (1 shl z)
    private fun latToTileY(lat: Double, z: Int): Double {
        val r = Math.toRadians(lat)
        return (1.0 - ln(tan(r) + 1.0 / cos(r)) / Math.PI) / 2.0 * (1 shl z)
    }

    private fun fetchDem(
        centerLat: Double,
        centerLon: Double,
        radiusM: Double,
        onStage: (String) -> Unit,
    ): DemSampler {
        val z = if (radiusM <= 18000.0) 12 else 11
        val cosLat = cos(Math.toRadians(centerLat))
        val dLat = radiusM / 111320.0 * 1.06
        val dLon = radiusM / (111320.0 * cosLat) * 1.06
        val x0 = floor(lonToTileX(centerLon - dLon, z)).toInt()
        val x1 = floor(lonToTileX(centerLon + dLon, z)).toInt()
        val y0 = floor(latToTileY(centerLat + dLat, z)).toInt()
        val y1 = floor(latToTileY(centerLat - dLat, z)).toInt()
        val coords = ArrayList<Pair<Int, Int>>()
        for (y in y0..y1) for (x in x0..x1) coords.add(Pair(x, y))
        val tiles = HashMap<Long, DemTile>(coords.size * 2)
        val pool = Executors.newFixedThreadPool(4)
        val done = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            val tasks = coords.map { (x, y) ->
                Callable<Pair<Long, DemTile>> {
                    val bytes = httpGetBytes(
                        "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/$z/$x/$y.png",
                        retries = 3,
                    )
                    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: throw IOException("Invalid elevation tile $z/$x/$y")
                    val w = bmp.width
                    val h = bmp.height
                    val pixels = IntArray(w * h)
                    bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                    bmp.recycle()
                    val data = FloatArray(w * h)
                    for (i in 0 until w * h) {
                        val p = pixels[i]
                        val r = (p shr 16) and 0xff
                        val g = (p shr 8) and 0xff
                        val b = p and 0xff
                        data[i] = (r * 256 + g + b / 256.0).toFloat() - 32768f
                    }
                    val n = done.incrementAndGet()
                    onStage("Downloading elevations… $n/${coords.size}")
                    Pair(tileKey(x, y), DemTile(w, h, data))
                }
            }
            val futures = pool.invokeAll(tasks)
            for (f in futures) {
                val (k, tile) = f.get()
                tiles[k] = tile
            }
        } catch (t: Throwable) {
            val cause = if (t is java.util.concurrent.ExecutionException) t.cause ?: t else t
            throw IOException("Failed to download elevations: ${cause.message ?: cause.javaClass.simpleName}")
        } finally {
            pool.shutdownNow()
        }
        return DemSampler(z, tiles)
    }

    private fun httpGetBytes(url: String, retries: Int): ByteArray {
        var last: Throwable? = null
        var attempt = 0
        while (attempt <= retries) {
            val conn = try {
                URL(url).openConnection() as HttpURLConnection
            } catch (t: Throwable) {
                last = t
                attempt++
                continue
            }
            try {
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.setRequestProperty("User-Agent", "InSyncRower/2.11 (offline map)")
                val code = conn.responseCode
                if (code != 200) throw IOException("HTTP $code")
                return conn.inputStream.use { it.readBytes() }
            } catch (t: Throwable) {
                last = t
                attempt++
                if (attempt <= retries) {
                    try { Thread.sleep(300L * attempt) } catch (_: InterruptedException) {}
                }
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("HTTP error (${last?.message ?: "no connection"})")
    }

    private fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dp = p2 - p1
        val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2) * sin(dp / 2) + cos(p1) * cos(p2) * sin(dl / 2) * sin(dl / 2)
        return 2 * r * Math.asin(minOf(1.0, sqrt(a)))
    }

    // ---- primitive buffers to avoid boxing huge arrays ----

    private class IntVec(cap: Int = 4096) {
        private var a = IntArray(cap)
        var size = 0
            private set
        fun add(v: Int) {
            if (size == a.size) a = a.copyOf(a.size * 2)
            a[size++] = v
        }
        operator fun get(i: Int): Int = a[i]
    }

    private class LongVec(cap: Int = 256) {
        private var a = LongArray(cap)
        var size = 0
            private set
        fun add(v: Long) {
            if (size == a.size) a = a.copyOf(a.size * 2)
            a[size++] = v
        }
        operator fun get(i: Int): Long = a[i]
    }

    private class DoubleVec(cap: Int = 4096) {
        private var a = DoubleArray(cap)
        var size = 0
            private set
        fun add(v: Double) {
            if (size == a.size) a = a.copyOf(a.size * 2)
            a[size++] = v
        }
        operator fun get(i: Int): Double = a[i]
    }
}
