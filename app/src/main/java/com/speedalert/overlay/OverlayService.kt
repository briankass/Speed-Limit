package com.speedalert.overlay

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

/**
 * Runs while you drive: reads GPS, looks up the speed limit, updates the bubble
 * and plays alerts. Shows an ongoing notification with a Stop button.
 */
class OverlayService : Service(), LocationListener {

    companion object {
        const val ACTION_STOP = "com.speedalert.overlay.STOP"
        private const val CHANNEL_ID = "speed_alert"
        private const val NOTIFICATION_ID = 1
        private const val MS_TO_MPH = 2.236936

        /** Seconds to wait after a limit change before warning (time to slow down). */
        private const val GRACE_AFTER_CHANGE_MS = 6_000L
        private const val REPEAT_WARNING_MS = 30_000L
        private const val GPS_STALE_MS = 5_000L

        @Volatile
        var isRunning = false
            private set

        // What the overlay currently shows, for the "Fix the limit here" button
        @Volatile var liveRoad: String? = null
            private set
        @Volatile var liveLimit: Int? = null
            private set
        @Volatile var liveLabel: String? = null
            private set
        @Volatile var liveLocation: Location? = null
            private set
    }

    private lateinit var prefs: Prefs
    private lateinit var alerts: AlertManager
    private lateinit var provider: SpeedLimitProvider
    private var online: OnlineLimitSource? = null
    /** Show OpenStreetMap limits (road shapes are always used to work out your road). */
    private var useOsmLimits = true
    private lateinit var overlay: OverlayView
    private lateinit var locationManager: LocationManager
    private val handler = Handler(Looper.getMainLooper())
    private var started = false

    // Road / limit state
    private var osmRoadKey: String? = null
    private var osmWay: SpeedLimitProvider.Way? = null
    private var osmMatch: SpeedLimitProvider.Match? = null
    /** Your last few positions (oldest first), used to work out which road you're on. */
    private val trace = ArrayDeque<Location>()
    private var candidateKey: String? = null
    private var candidateCount = 0
    private var osmLimit: Int? = null
    private lateinit var corrections: Corrections
    private var correctionList: List<Correction> = emptyList()
    private val correctionsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        correctionList = corrections.load()
    }
    private var currentLimit: Int? = null
    private var lastAnnouncedLimit: Int? = null
    private var lastLimitChangeAt = 0L

    // Speed state
    private var speeding = false
    private var overCount = 0
    private var lastSpeedingAlertAt = 0L
    private var lastFixAt = 0L
    private var lastLocation: Location? = null

    private val staleCheck = object : Runnable {
        override fun run() {
            if (started && SystemClock.elapsedRealtime() - lastFixAt > GPS_STALE_MS) {
                overlay.setSpeed(null)
                overlay.setLevel(OverlayView.Level.UNKNOWN)
            }
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val hasLocation = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasLocation || !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground()
        if (!started) begin()
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Speed Alert", NotificationManager.IMPORTANCE_LOW)
        )
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), type)
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_speed)
            .setContentTitle("Speed Alert is running")
            .setContentText("Warning at +${Prefs(this).tolerance} mph over the limit")
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun begin() {
        started = true
        isRunning = true
        prefs = Prefs(this)
        alerts = AlertManager(this)
        provider = SpeedLimitProvider()
        corrections = Corrections(this)
        correctionList = corrections.load()
        corrections.listen(correctionsListener)
        val key = prefs.activeKey()
        if (key != null) {
            online = OnlineLimitSource(prefs.source, key) { road, lat, lon -> checkRoad(road, lat, lon) }
        }
        useOsmLimits = online == null || prefs.osmFallback
        overlay = OverlayView(this, prefs)
        overlay.show()

        locationManager = getSystemService(LocationManager::class.java)
        try {
            locationManager.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, 1_000L, 0f, this, Looper.getMainLooper()
            )
        } catch (e: SecurityException) {
            stopSelf()
            return
        } catch (e: IllegalArgumentException) {
            // No GPS hardware
            stopSelf()
            return
        }
        handler.postDelayed(staleCheck, 1_000)
    }

    override fun onDestroy() {
        isRunning = false
        if (started) {
            started = false
            handler.removeCallbacksAndMessages(null)
            locationManager.removeUpdates(this)
            overlay.hide()
            alerts.shutdown()
            provider.shutdown()
            online?.shutdown()
            corrections.unlisten(correctionsListener)
        }
        liveRoad = null
        liveLimit = null
        liveLabel = null
        liveLocation = null
        super.onDestroy()
    }

    // ---------------- GPS ----------------

    override fun onLocationChanged(location: Location) {
        val now = SystemClock.elapsedRealtime()
        lastFixAt = now

        val mph: Double? = when {
            location.hasSpeed() -> location.speed * MS_TO_MPH
            lastLocation != null -> {
                val prev = lastLocation!!
                val seconds = (location.elapsedRealtimeNanos - prev.elapsedRealtimeNanos) / 1e9
                if (seconds > 0) prev.distanceTo(location) / seconds * MS_TO_MPH else null
            }
            else -> null
        }
        lastLocation = location

        addToTrace(location)

        // GPS heading is only reliable when moving; otherwise use the direction of your path
        val bearing = if (location.hasBearing() && (mph ?: 0.0) > 5.0) location.bearing else traceBearing()

        // Road shapes from OpenStreetMap tell us which road you're on
        provider.onLocation(location.latitude, location.longitude)
        if (location.accuracy <= 40f) {
            updateRoad(provider.matchTrace(trace.toList(), bearing, osmRoadKey))
        }
        val snapped = osmMatch?.takeIf { it.distanceM <= 25.0 }?.let { it.snapLat to it.snapLon }
        online?.onLocation(location, bearing, mph, snapped)

        // Prefer HERE/TomTom; fall back to OpenStreetMap when it has nothing
        val onlineLimit = online?.limit
        var (limit, label) = when {
            onlineLimit != null -> onlineLimit to online!!.label
            useOsmLimits && osmLimit != null -> osmLimit to "OSM"
            else -> null to (online?.label ?: "OSM")
        }

        // Your own corrections win over everything
        val road = osmWay?.label ?: online?.road
        corrections.find(correctionList, road, location.latitude, location.longitude)?.let {
            limit = it.mph
            label = "MINE"
        }
        liveRoad = road
        liveLimit = limit
        liveLabel = label
        liveLocation = location

        setLimit(limit, now)
        val offline = if (online != null) online!!.lastError != null else provider.isOffline
        overlay.setLimit(currentLimit, offline && currentLimit == null)
        overlay.setSource(label)
        overlay.setRoad(if (prefs.showRoadName) road else null)
        overlay.setSpeed(mph)
        updateSpeeding(mph, now)
    }

    private fun addToTrace(loc: Location) {
        if (loc.accuracy > 40f) return
        val last = trace.lastOrNull()
        if (last != null && last.distanceTo(loc) < 4f) {
            trace[trace.size - 1] = loc // stopped or crawling: just refresh the newest point
            return
        }
        trace.addLast(loc)
        // Keep ~the last 8 points, all within 150 m of where you are now
        while (trace.size > 8 || (trace.size > 1 && trace.first().distanceTo(loc) > 150f)) {
            trace.removeFirst()
        }
    }

    /** Direction from the oldest to the newest trace point, if they're far enough apart. */
    private fun traceBearing(): Float? {
        if (trace.size < 2) return null
        val a = trace.first()
        val b = trace.last()
        return if (a.distanceTo(b) >= 15f) a.bearingTo(b).let { (it + 360f) % 360f } else null
    }

    /**
     * Switching to a different road needs 2 matches in a row to agree. Pieces of the
     * same named road count as one road, so a limit change along it shows right away.
     */
    private fun updateRoad(match: SpeedLimitProvider.Match?) {
        val key = match?.key
        if (key == osmRoadKey) {
            candidateKey = null
            candidateCount = 0
            osmWay = match?.way
            osmMatch = match
            osmLimit = match?.limitMph
            return
        }
        if (key == candidateKey) candidateCount++ else {
            candidateKey = key
            candidateCount = 1
        }
        val needed = if (key == null) 4 else 2
        if (candidateCount >= needed || (osmRoadKey == null && key != null)) {
            osmRoadKey = key
            osmWay = match?.way
            osmMatch = match
            candidateKey = null
            candidateCount = 0
            osmLimit = match?.limitMph
        }
    }

    /** Used by HERE/TomTom to check their answer is for the road you're on. */
    private fun checkRoad(road: String?, lat: Double, lon: Double): OnlineLimitSource.Verdict {
        val way = osmWay ?: return OnlineLimitSource.Verdict.UNKNOWN
        return when {
            way.nameMatches(road) -> OnlineLimitSource.Verdict.SAME_ROAD
            provider.otherRoadNamedNearby(road, lat, lon, 60.0, osmRoadKey) ->
                OnlineLimitSource.Verdict.CROSS_STREET
            else -> OnlineLimitSource.Verdict.UNKNOWN
        }
    }

    private fun setLimit(limit: Int?, now: Long) {
        if (limit == currentLimit) return
        currentLimit = limit
        if (limit != null && limit != lastAnnouncedLimit) {
            val previous = lastAnnouncedLimit
            lastAnnouncedLimit = limit
            lastLimitChangeAt = now
            overlay.flashNewLimit(previous, limit)
            alerts.limitChanged(limit, previous, prefs.changeBeep, prefs.changeVoice, prefs.changeVibrate)
        }
    }

    private fun updateSpeeding(mph: Double?, now: Long) {
        val limit = currentLimit
        if (limit == null || mph == null) {
            overCount = 0
            speeding = false
            overlay.showSpeedingMessage(null)
            overlay.setLevel(if (mph == null) OverlayView.Level.UNKNOWN else OverlayView.Level.OK)
            return
        }

        val threshold = limit + prefs.tolerance
        if (mph > threshold + 0.5) overCount++ else overCount = 0

        if (!speeding) {
            // Must be over for 2 seconds, and not right after a limit change
            if (overCount >= 2 && now - lastLimitChangeAt > GRACE_AFTER_CHANGE_MS) {
                speeding = true
                fireSpeedingAlert(limit, mph, now)
            }
        } else {
            if (mph < threshold - 2.0) {
                speeding = false // 2 mph of slack so it doesn't beep on and off
            } else if (prefs.repeatWarning && now - lastSpeedingAlertAt > REPEAT_WARNING_MS) {
                fireSpeedingAlert(limit, mph, now)
            }
        }

        val overBy = (mph - limit).roundToInt()
        overlay.showSpeedingMessage(if (speeding) overBy else null)
        overlay.setLevel(
            when {
                speeding || mph > threshold + 0.5 -> OverlayView.Level.SPEEDING
                mph > limit + 0.5 -> OverlayView.Level.OVER
                else -> OverlayView.Level.OK
            }
        )
    }

    private fun fireSpeedingAlert(limit: Int, mph: Double, now: Long) {
        lastSpeedingAlertAt = now
        alerts.speeding(
            limit, (mph - limit).roundToInt(),
            prefs.speedBeep, prefs.speedVoice, prefs.speedVibrate
        )
    }

    // Required on Android 9 and older, where these aren't optional.
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
}
