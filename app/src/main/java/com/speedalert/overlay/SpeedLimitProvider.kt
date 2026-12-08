package com.speedalert.overlay

import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Downloads nearby roads (with their speed limits) from OpenStreetMap's Overpass API,
 * keeps them in memory, and matches each GPS position to the most likely road.
 * One download covers ~800 m around you, so it only re-downloads every ~400 m.
 */
class SpeedLimitProvider {

    class Pt(val lat: Double, val lon: Double)

    class Way(
        val id: Long,
        val name: String?,
        val ref: String?,
        val limit: Int?,
        val forwardLimit: Int?,
        val backwardLimit: Int?,
        /** 1 = one-way along the drawing direction, -1 = against it, 0 = two-way */
        val oneway: Int,
        val pts: List<Pt>,
    ) {
        val normName: String? = RoadNames.normalize(name)
        val normRef: String? = RoadNames.normalize(ref)

        /** Pieces of the same named road share a key. */
        val key: String = normName ?: normRef ?: "way:$id"

        /** Display name, e.g. "Main Street" or "US 1". */
        val label: String? = name ?: ref

        val minLat = pts.minOf { it.lat }
        val maxLat = pts.maxOf { it.lat }
        val minLon = pts.minOf { it.lon }
        val maxLon = pts.maxOf { it.lon }

        fun nameMatches(other: String?): Boolean {
            val n = RoadNames.normalize(other) ?: return false
            return n == normName || n == normRef
        }
    }

    class Match(
        val way: Way,
        val limitMph: Int?,
        /** Your position moved onto the road's centre line. */
        val snapLat: Double,
        val snapLon: Double,
        val distanceM: Double,
    ) {
        val key: String get() = way.key
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var ways: List<Way> = emptyList()
    private var fetchCenter: Pt? = null
    private var fetching = false
    private var lastAttemptAt = 0L
    private var failures = 0

    /** True when the last download failed (e.g. no signal). */
    val isOffline: Boolean get() = failures > 0

    /** Call on every GPS fix; downloads more roads when needed. */
    fun onLocation(lat: Double, lon: Double) {
        val now = SystemClock.elapsedRealtime()
        val c = fetchCenter
        val needed = c == null || distanceM(c.lat, c.lon, lat, lon) > REFETCH_DISTANCE_M
        val wait = if (failures == 0) MIN_INTERVAL_MS else min(60_000L, 5_000L * failures)
        if (needed && !fetching && now - lastAttemptAt > wait) {
            fetch(lat, lon)
        }
    }

    private fun fetch(lat: Double, lon: Double) {
        fetching = true
        lastAttemptAt = SystemClock.elapsedRealtime()
        executor.execute {
            val result = runCatching { download(lat, lon) }
            main.post {
                fetching = false
                result.onSuccess {
                    ways = it
                    fetchCenter = Pt(lat, lon)
                    failures = 0
                }.onFailure {
                    failures++
                }
            }
        }
    }

    private class GroupScore(n: Int) {
        val dist = DoubleArray(n) { TRACE_CAP_M }
        var way: Way? = null
        var curDist = Double.MAX_VALUE
        var segBearing = 0.0
        var snapX = 0.0
        var snapY = 0.0
    }

    /**
     * Find the road you are on using the path you've just driven ([trace], oldest first,
     * newest last), not just your latest GPS point.
     *
     * A side street crosses your path, so it's only near one or two of your recent points.
     * The road you're driving on lines up with all of them. Each road is scored by how far
     * your recent points are from it (newer points count more), plus a penalty when its
     * direction doesn't match your heading. [currentKey] gets a small head start.
     */
    fun matchTrace(trace: List<Location>, bearing: Float?, currentKey: String?): Match? {
        if (trace.isEmpty() || ways.isEmpty()) return null
        val cur = trace.last()
        val lat0 = cur.latitude
        val lon0 = cur.longitude
        val cosLat = cos(Math.toRadians(lat0))
        val n = trace.size
        val tx = DoubleArray(n) { (trace[it].longitude - lon0) * cosLat * M_PER_DEG }
        val ty = DoubleArray(n) { (trace[it].latitude - lat0) * M_PER_DEG }
        val margin = SEARCH_BOX_M / M_PER_DEG

        val groups = HashMap<String, GroupScore>()
        for (w in ways) {
            // Skip roads that are nowhere near us
            if (w.maxLat < lat0 - margin || w.minLat > lat0 + margin) continue
            val lonMargin = margin / cosLat
            if (w.maxLon < lon0 - lonMargin || w.minLon > lon0 + lonMargin) continue

            val g = groups.getOrPut(w.key) { GroupScore(n) }
            val pts = w.pts
            for (s in 0 until pts.size - 1) {
                val ax = (pts[s].lon - lon0) * cosLat * M_PER_DEG
                val ay = (pts[s].lat - lat0) * M_PER_DEG
                val bx = (pts[s + 1].lon - lon0) * cosLat * M_PER_DEG
                val by = (pts[s + 1].lat - lat0) * M_PER_DEG
                val dx = bx - ax
                val dy = by - ay
                val len2 = dx * dx + dy * dy
                for (i in 0 until n) {
                    val t = if (len2 == 0.0) 0.0
                    else (((tx[i] - ax) * dx + (ty[i] - ay) * dy) / len2).coerceIn(0.0, 1.0)
                    val px = ax + t * dx
                    val py = ay + t * dy
                    val ex = tx[i] - px
                    val ey = ty[i] - py
                    val d = sqrt(ex * ex + ey * ey)
                    if (d < g.dist[i]) g.dist[i] = d
                    if (i == n - 1 && d < g.curDist && len2 > 0.0) {
                        g.curDist = d
                        g.way = w
                        g.segBearing = (Math.toDegrees(atan2(dx, dy)) + 360.0) % 360.0
                        g.snapX = px
                        g.snapY = py
                    }
                }
            }
        }

        var best: GroupScore? = null
        var bestScore = Double.MAX_VALUE
        for ((key, g) in groups) {
            val w = g.way ?: continue
            if (g.curDist > MAX_MATCH_DISTANCE_M) continue

            // Weighted average distance of your recent path from this road
            var sum = 0.0
            var wsum = 0.0
            for (i in 0 until n) {
                val weight = 0.5 + 0.5 * (i + 1).toDouble() / n // oldest ~0.5, newest 1.0
                sum += weight * minOf(g.dist[i], TRACE_CAP_M)
                wsum += weight
            }
            var score = sum / wsum

            if (bearing != null) {
                val diffForward = angleDiff(bearing.toDouble(), g.segBearing)
                val diff = when (w.oneway) {
                    1 -> diffForward
                    -1 -> 180.0 - diffForward
                    else -> min(diffForward, 180.0 - diffForward)
                }
                score += diff / 90.0 * HEADING_WEIGHT_M
            }
            if (key == currentKey) score -= STICKY_BONUS_M
            if (score < bestScore) {
                bestScore = score
                best = g
            }
        }

        val g = best ?: return null
        val w = g.way!!
        val forward = bearing == null || angleDiff(bearing.toDouble(), g.segBearing) <= 90.0
        val limit = if (forward) w.forwardLimit ?: w.limit else w.backwardLimit ?: w.limit
        return Match(
            way = w,
            limitMph = limit,
            snapLat = lat0 + g.snapY / M_PER_DEG,
            snapLon = lon0 + g.snapX / (cosLat * M_PER_DEG),
            distanceM = g.curDist,
        )
    }

    /** Is there a road called [name] (other than [exceptKey]) within [radiusM] of this spot? */
    fun otherRoadNamedNearby(name: String?, lat: Double, lon: Double, radiusM: Double, exceptKey: String?): Boolean {
        if (RoadNames.normalize(name) == null) return false
        val cosLat = cos(Math.toRadians(lat))
        for (w in ways) {
            if (w.key == exceptKey || !w.nameMatches(name)) continue
            for (s in 0 until w.pts.size - 1) {
                val ax = (w.pts[s].lon - lon) * cosLat * M_PER_DEG
                val ay = (w.pts[s].lat - lat) * M_PER_DEG
                val bx = (w.pts[s + 1].lon - lon) * cosLat * M_PER_DEG
                val by = (w.pts[s + 1].lat - lat) * M_PER_DEG
                val dx = bx - ax
                val dy = by - ay
                val len2 = dx * dx + dy * dy
                val t = if (len2 == 0.0) 0.0 else ((-ax * dx - ay * dy) / len2).coerceIn(0.0, 1.0)
                val px = ax + t * dx
                val py = ay + t * dy
                if (sqrt(px * px + py * py) <= radiusM) return true
            }
        }
        return false
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    // ---------- networking ----------

    private fun download(lat: Double, lon: Double): List<Way> {
        val query = String.format(Locale.US, QUERY, RADIUS_M, lat, lon)
        var last: Exception? = null
        for (endpoint in ENDPOINTS) {
            try {
                return parse(post(endpoint, query))
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IOException("No server available")
    }

    private fun post(endpoint: String, query: String): String {
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 10_000
            conn.readTimeout = 25_000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.setRequestProperty("User-Agent", "SpeedAlertOverlay/1.0 (Android)")
            conn.outputStream.use {
                it.write(("data=" + URLEncoder.encode(query, "UTF-8")).toByteArray())
            }
            val code = conn.responseCode
            if (code != 200) throw IOException("HTTP $code")
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(json: String): List<Way> {
        val elements = JSONObject(json).optJSONArray("elements") ?: return emptyList()
        val out = ArrayList<Way>(elements.length())
        for (i in 0 until elements.length()) {
            val e = elements.getJSONObject(i)
            if (e.optString("type") != "way") continue
            val geom = e.optJSONArray("geometry") ?: continue
            val pts = ArrayList<Pt>(geom.length())
            for (j in 0 until geom.length()) {
                val g = geom.optJSONObject(j) ?: continue
                pts.add(Pt(g.getDouble("lat"), g.getDouble("lon")))
            }
            if (pts.size < 2) continue
            val tags = e.optJSONObject("tags") ?: JSONObject()
            fun tag(k: String): String? = if (tags.has(k)) tags.optString(k) else null

            val highway = tag("highway") ?: ""
            val onewayTag = tag("oneway")
            val oneway = when {
                onewayTag == "-1" -> -1
                onewayTag == "yes" || onewayTag == "1" || onewayTag == "true" -> 1
                onewayTag == "no" -> 0
                highway == "motorway" || tag("junction") == "roundabout" -> 1
                else -> 0
            }
            out.add(
                Way(
                    id = e.getLong("id"),
                    name = tag("name"),
                    ref = tag("ref"),
                    limit = MaxSpeed.toMph(tag("maxspeed")),
                    forwardLimit = MaxSpeed.toMph(tag("maxspeed:forward")),
                    backwardLimit = MaxSpeed.toMph(tag("maxspeed:backward")),
                    oneway = oneway,
                    pts = pts,
                )
            )
        }
        return out
    }

    companion object {
        private const val RADIUS_M = 800
        private const val REFETCH_DISTANCE_M = 400.0
        private const val MIN_INTERVAL_MS = 5_000L
        private const val MAX_MATCH_DISTANCE_M = 35.0
        private const val HEADING_WEIGHT_M = 20.0
        private const val STICKY_BONUS_M = 4.0
        private const val TRACE_CAP_M = 60.0
        private const val SEARCH_BOX_M = 300.0
        private const val M_PER_DEG = 111_195.0

        private val ENDPOINTS = listOf(
            "https://overpass-api.de/api/interpreter",
            "https://overpass.kumi.systems/api/interpreter",
        )

        private const val ROAD_TYPES =
            "motorway|trunk|primary|secondary|tertiary|unclassified|residential|living_street|" +
                "motorway_link|trunk_link|primary_link|secondary_link|tertiary_link"

        private const val QUERY =
            "[out:json][timeout:25];way(around:%d,%.6f,%.6f)[highway~\"^($ROAD_TYPES)\$\"];out tags geom;"

        fun angleDiff(a: Double, b: Double): Double {
            val d = abs(a - b) % 360.0
            return if (d > 180.0) 360.0 - d else d
        }

        fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val x = (lon2 - lon1) * cos(Math.toRadians((lat1 + lat2) / 2)) * M_PER_DEG
            val y = (lat2 - lat1) * M_PER_DEG
            return sqrt(x * x + y * y)
        }
    }
}
