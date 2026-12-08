package com.speedalert.overlay

import android.location.Location
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors

/**
 * Asks HERE or TomTom for the speed limit while you drive.
 *
 * Quota: asks again only after ~200 m, a turn, or 30 seconds.
 *
 * Cross-check: the app works out which road you're on from the path you've driven
 * (OpenStreetMap road shapes). If HERE/TomTom names a *different* road that is also
 * right here, it picked up a cross street, so the answer is thrown away.
 *
 * If the road can't be cross-checked (no map data), a different road name is only
 * accepted after you turn, or after a second lookup at least 50 m further on agrees.
 */
class OnlineLimitSource(
    private val source: Prefs.Source,
    private val key: String,
    private val checker: RoadChecker,
) {

    enum class Verdict { SAME_ROAD, CROSS_STREET, UNKNOWN }

    fun interface RoadChecker {
        /** Compare the road name the service gave for a spot with the road you're on. */
        fun check(road: String?, lat: Double, lon: Double): Verdict
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private var busy = false
    private var forceNext = false
    private var lastQueryAt = 0L
    private var lastQueryLocation: Location? = null
    private var lastQueryBearing: Float? = null
    private var lastSuccessAt = 0L
    private var failures = 0

    // The road we've accepted, and a different road we've seen once but not confirmed
    private var acceptedLimit: Int? = null
    private var acceptedRoad: String? = null
    private var acceptedBearing: Float? = null
    private var pendingRoad: String? = null
    private var pendingLocation: Location? = null

    /** Fixes from the last few seconds, used as the starting point for HERE routes. */
    private val history = ArrayDeque<Location>()

    /** Latest accepted limit in mph, or null when unknown / too old. */
    val limit: Int?
        get() = if (fresh()) acceptedLimit else null

    /** Name of the road we think you're on (null if unknown / too old). */
    val road: String?
        get() = if (fresh()) acceptedRoad else null

    var lastError: String? = null
        private set

    val label: String = if (source == Prefs.Source.HERE) "HERE" else "TOMTOM"

    private fun fresh() = SystemClock.elapsedRealtime() - lastSuccessAt < MAX_AGE_MS

    /** [snapped] = your position moved onto the road you're on, if known. */
    fun onLocation(loc: Location, bearing: Float?, mph: Double?, snapped: Pair<Double, Double>?) {
        history.addLast(loc)
        while (history.size > 15) history.removeFirst()
        if (busy) return

        val now = SystemClock.elapsedRealtime()
        val sinceLast = now - lastQueryAt
        val minWait = if (failures == 0) MIN_INTERVAL_MS else minOf(60_000L, 5_000L * failures)
        if (sinceLast < minWait) return

        val prev = lastQueryLocation
        val moving = (mph ?: 0.0) >= 3.0
        // Parked: only ask once (so the road name is known), then wait until we move.
        if (!moving && prev != null) return

        val moved = prev?.distanceTo(loc) ?: Float.MAX_VALUE
        val turned = bearing != null && lastQueryBearing != null &&
            SpeedLimitProvider.angleDiff(bearing.toDouble(), lastQueryBearing!!.toDouble()) > 35.0
        val due = moved >= REQUERY_DISTANCE_M || turned || sinceLast >= MAX_INTERVAL_MS ||
            (forceNext && moved >= RETRY_DISTANCE_M)
        if (!due) return

        val from = if (source == Prefs.Source.HERE) {
            // A point at least ~25 m behind us so HERE knows which way we're going
            history.firstOrNull { it.distanceTo(loc) in 25f..250f } ?: return
        } else null

        busy = true
        forceNext = false
        lastQueryAt = now
        lastQueryLocation = loc
        lastQueryBearing = bearing
        executor.execute {
            val r = runCatching {
                if (source == Prefs.Source.HERE) {
                    OnlineLimits.here(key, from!!.latitude, from.longitude, loc.latitude, loc.longitude)
                } else {
                    // Ask about a point on the centre of your road, not the raw GPS point
                    OnlineLimits.tomtom(key, snapped?.first ?: loc.latitude, snapped?.second ?: loc.longitude, bearing)
                }
            }
            main.post {
                busy = false
                r.onSuccess {
                    failures = 0
                    lastError = null
                    consider(it, bearing, loc)
                }.onFailure {
                    failures++
                    lastError = it.message
                }
            }
        }
    }

    private fun consider(result: OnlineLimits.Result, bearing: Float?, at: Location) {
        val now = SystemClock.elapsedRealtime()
        when (checker.check(result.road, at.latitude, at.longitude)) {
            Verdict.SAME_ROAD -> accept(result, bearing, now)
            Verdict.CROSS_STREET -> {
                // Wrong road: keep the current limit and ask again a bit further on
                forceNext = true
                if (acceptedRoad != null) lastSuccessAt = now
            }
            Verdict.UNKNOWN -> {
                val haveRoad = acceptedRoad != null && fresh()
                val sameRoad = RoadNames.same(result.road, acceptedRoad)
                val reallyTurned = bearing != null && acceptedBearing != null &&
                    SpeedLimitProvider.angleDiff(bearing.toDouble(), acceptedBearing!!.toDouble()) > 60.0
                val p = pendingLocation
                val confirmed = result.road != null && RoadNames.same(result.road, pendingRoad) &&
                    p != null && p.distanceTo(at) >= 50f
                if (!haveRoad || sameRoad || reallyTurned || confirmed) {
                    accept(result, bearing, now)
                } else {
                    if (!RoadNames.same(result.road, pendingRoad)) {
                        pendingRoad = result.road ?: UNNAMED
                        pendingLocation = at
                    }
                    forceNext = true
                    lastSuccessAt = now // current road is still valid
                }
            }
        }
    }

    private fun accept(result: OnlineLimits.Result, bearing: Float?, now: Long) {
        acceptedLimit = result.limit
        acceptedRoad = result.road
        if (bearing != null) acceptedBearing = bearing
        pendingRoad = null
        pendingLocation = null
        lastSuccessAt = now
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    companion object {
        private const val MIN_INTERVAL_MS = 4_000L
        private const val MAX_INTERVAL_MS = 30_000L
        private const val REQUERY_DISTANCE_M = 200f
        private const val RETRY_DISTANCE_M = 40f
        private const val MAX_AGE_MS = 45_000L
        private const val UNNAMED = "\u0000unnamed"
    }
}
