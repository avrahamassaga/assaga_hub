package net.assaga.hub

import android.Manifest
import android.annotation.SuppressLint
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.HandlerThread
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Location for KASPER TRACKS (replaces OwnTracks). Speaks the OwnTracks HTTP protocol, so
 * TRACKS needs no change: `POST /pub/<device>` with Basic auth and an array of
 * `_type: location` objects.
 *
 * Runs inside [PushService] (one foreground service, type location). Every fix that is kept
 * goes into a local SQLite queue first and leaves it only after TRACKS answered 200, so
 * nothing is lost without network. Two modes: moving (high accuracy, every 10 s) and still
 * (balanced power, every minute, a point at least every 5 minutes).
 */
object Tracker {
    const val TRACKS = "${AppStore.HOST}:12443"
    private const val PREFS = "tracker"
    private const val JOB_FLUSH = 7501
    private const val MOVE_INTERVAL = 10_000L
    private const val STILL_INTERVAL = 60_000L
    private const val HEARTBEAT_MS = 5 * 60_000L
    private const val STILL_AFTER_MS = 4 * 60_000L
    private const val BATCH = 500
    private const val MAX_QUEUE = 200_000

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun configured(ctx: Context) = prefs(ctx).getString("url", null) != null
    fun enabled(ctx: Context) = configured(ctx) && prefs(ctx).getBoolean("enabled", false)

    fun hasPermission(ctx: Context) =
        granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION) || granted(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)

    fun hasBackground(ctx: Context) =
        Build.VERSION.SDK_INT < 29 || granted(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    fun batteryFree(ctx: Context) =
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

    private fun granted(ctx: Context, p: String) =
        ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("BatteryLife")
    fun batteryIntent(ctx: Context) =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))

    fun appSettingsIntent(ctx: Context) =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))

    data class Status(
        val configured: Boolean, val enabled: Boolean, val permission: Boolean, val background: Boolean,
        val battery: Boolean, val device: String?, val lastFix: Long, val lastSent: Long, val queued: Int,
        val sent: Long, val error: String?, val moving: Boolean,
    )

    fun status(ctx: Context): Status {
        val p = prefs(ctx)
        return Status(
            configured(ctx), enabled(ctx), hasPermission(ctx), hasBackground(ctx), batteryFree(ctx),
            p.getString("device_name", null), p.getLong("last_fix", 0), p.getLong("last_sent", 0),
            queued(ctx), p.getLong("sent", 0), p.getString("error", null), moving,
        )
    }

    /** For the hub server's report (the server warns when points stop arriving). */
    fun report(ctx: Context): JSONObject? {
        if (!configured(ctx)) return null
        val s = status(ctx)
        return JSONObject()
            .put("enabled", s.enabled).put("permission", s.permission).put("background", s.background)
            .put("battery_free", s.battery).put("last_fix", s.lastFix / 1000).put("last_sent", s.lastSent / 1000)
            .put("queued", s.queued).put("error", s.error ?: JSONObject.NULL).put("moving", s.moving)
    }

    // ------------------------------------------------------------------ link to TRACKS

    /**
     * Finds this phone in TRACKS by its Tailscale address and issues new credentials for it.
     * TRACKS trusts the user's Tailscale identity, so no password is needed. The old
     * OwnTracks password stops working. Blocking; returns an error text or null.
     */
    fun connect(ctx: Context): String? {
        val ip = tailscaleIp() ?: return "Tailscale לא פעיל בטלפון"
        val devices = runCatching { JSONArray(http("GET", "$TRACKS/api/devices", null)) }
            .getOrElse { return "אין חיבור ל-KASPER TRACKS (${it.message})" }
        var dev: JSONObject? = null
        for (i in 0 until devices.length()) {
            val d = devices.getJSONObject(i)
            if (d.optString("ip") == ip) dev = d
        }
        dev ?: return "הטלפון ($ip) לא נמצא ב-KASPER TRACKS"
        val id = dev.getString("id")
        val cred = runCatching {
            JSONObject(http("POST", "$TRACKS/api/devices/${URLEncoder.encode(id, "UTF-8")}/credentials", "{}"))
        }.getOrElse { return "יצירת פרטי חיבור נכשלה (${it.message})" }
        prefs(ctx).edit()
            .putString("url", TRACKS + cred.getString("path"))
            .putString("user", cred.getString("username"))
            .putString("pass", cred.getString("password"))
            .putString("device_id", id)
            .putString("device_name", dev.optString("name", id))
            .putBoolean("enabled", true)
            .remove("error")
            .apply()
        return null
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("enabled", on).apply()
        if (on) {
            schedule(ctx)
            PushService.start(ctx)
        } else {
            stop()
            ctx.getSystemService(JobScheduler::class.java).cancel(JOB_FLUSH)
            if (!HubServer.pushEnabled(ctx)) PushService.stop(ctx)
        }
        PushService.refresh(ctx)
    }

    private fun http(method: String, url: String, body: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 20_000
        c.requestMethod = method
        c.setRequestProperty("User-Agent", "AssagaHub/${BuildConfigLite.VERSION} tracker")
        try {
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            if (code !in 200..299) error("HTTP $code")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** The phone's 100.64.0.0/10 address (Tailscale). */
    fun tailscaleIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
            .firstOrNull { a ->
                val b = a.address
                a is Inet4Address && (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
            }?.hostAddress
    }.getOrNull()

    // ------------------------------------------------------------------ location

    private val exec = Executors.newSingleThreadScheduledExecutor()
    private var looperThread: HandlerThread? = null
    private var app: Context? = null
    private var listener: LocationListener? = null
    @Volatile var moving = true
        private set
    private var lastKept: Location? = null
    private var anchor: Location? = null
    private var lastMoveAt = 0L

    /** Called by [PushService] once it runs in the foreground with the location type. */
    @Synchronized
    fun start(ctx: Context) {
        val c = ctx.applicationContext
        app = c
        if (!enabled(c) || !hasPermission(c)) return
        if (listener != null) return
        lastMoveAt = System.currentTimeMillis()
        moving = true
        request(c)
        schedule(c)
        flushSoon(2)
    }

    @Synchronized
    fun stop() {
        val c = app ?: return
        listener?.let { l -> runCatching { c.getSystemService(LocationManager::class.java).removeUpdates(l) } }
        listener = null
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    private fun request(c: Context) {
        val lm = c.getSystemService(LocationManager::class.java)
        listener?.let { runCatching { lm.removeUpdates(it) } }
        val l = object : LocationListener {
            override fun onLocationChanged(location: Location) = onFix(location)
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
            @Deprecated("old API") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        listener = l
        val interval = if (moving) MOVE_INTERVAL else STILL_INTERVAL
        runCatching {
            if (Build.VERSION.SDK_INT >= 31 && lm.allProviders.contains(LocationManager.FUSED_PROVIDER)) {
                val req = LocationRequest.Builder(interval)
                    .setQuality(if (moving) LocationRequest.QUALITY_HIGH_ACCURACY else LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
                    .setMinUpdateIntervalMillis(interval / 2)
                    .build()
                lm.requestLocationUpdates(LocationManager.FUSED_PROVIDER, req, exec, l)
            } else {
                val looper = (looperThread ?: HandlerThread("tracker").also { it.start(); looperThread = it }).looper
                if (lm.allProviders.contains(LocationManager.NETWORK_PROVIDER))
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, interval, 0f, l, looper)
                if (moving && lm.allProviders.contains(LocationManager.GPS_PROVIDER))
                    lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, interval, 0f, l, looper)
            }
        }.onFailure { prefs(c).edit().putString("error", "location: ${it.javaClass.simpleName}").apply() }
    }

    private fun onFix(loc: Location) {
        val c = app ?: return
        val now = System.currentTimeMillis()
        prefs(c).edit().putLong("last_fix", now).apply()
        val acc = if (loc.hasAccuracy()) loc.accuracy else 100f
        val last = lastKept
        // A very rough fix is kept only when nothing better came for a while.
        if (acc > 250f && last != null && now - last.time < HEARTBEAT_MS) return

        // Moving: real speed, or 50 m+ away from where we last stood.
        val a = anchor
        val fromAnchor = a?.distanceTo(loc) ?: Float.MAX_VALUE
        val fast = loc.hasSpeed() && loc.speed > 1.5f && acc < 60f
        if (a == null || fast || fromAnchor > maxOf(50f, acc + (if (a.hasAccuracy()) a.accuracy else 0f))) {
            if (a != null) lastMoveAt = now
            anchor = loc
        }

        val dist = last?.distanceTo(loc) ?: Float.MAX_VALUE
        if (last == null || dist > maxOf(15f, acc) || loc.time - last.time >= HEARTBEAT_MS) {
            enqueue(c, loc)
            lastKept = loc
        }

        val wantMoving = now - lastMoveAt < STILL_AFTER_MS
        if (wantMoving != moving) {
            moving = wantMoving
            request(c)
        }
    }

    private fun enqueue(c: Context, loc: Location) {
        val bm = c.getSystemService(BatteryManager::class.java)
        val o = JSONObject()
            .put("_type", "location")
            .put("tst", loc.time / 1000)
            .put("lat", loc.latitude)
            .put("lon", loc.longitude)
            .put("tid", "KH")
            .put("t", if (moving) "u" else "p")
            .put("conn", connType(c))
        if (loc.hasAccuracy()) o.put("acc", Math.round(loc.accuracy))
        if (loc.hasAltitude()) o.put("alt", Math.round(loc.altitude))
        if (loc.hasSpeed()) o.put("vel", Math.round(loc.speed * 3.6f).coerceIn(0, 2000))
        if (loc.hasBearing()) o.put("cog", Math.round(loc.bearing))
        bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }?.let { o.put("batt", it) }
        db(c).writableDatabase.insert("q", null, ContentValues().apply {
            put("tst", loc.time / 1000)
            put("body", o.toString())
        })
        flushSoon(if (moving) 15 else 3)
    }

    private fun connType(c: Context): String {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        for (n in runCatching { cm.allNetworks }.getOrDefault(emptyArray())) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "w"
        }
        return "m"
    }

    // ------------------------------------------------------------------ queue + upload

    private class QueueDb(ctx: Context) : SQLiteOpenHelper(ctx, "tracker.db", null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE q (id INTEGER PRIMARY KEY AUTOINCREMENT, tst INTEGER NOT NULL, body TEXT NOT NULL)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}
    }

    @Volatile private var helper: QueueDb? = null
    private fun db(c: Context) = helper ?: synchronized(this) { helper ?: QueueDb(c.applicationContext).also { helper = it } }

    fun queued(ctx: Context): Int = runCatching {
        db(ctx).readableDatabase.rawQuery("SELECT COUNT(*) FROM q", null).use { it.moveToFirst(); it.getInt(0) }
    }.getOrDefault(0)

    private var pending: ScheduledFuture<*>? = null
    private var backoff = 30L

    @Synchronized
    fun flushSoon(seconds: Long) {
        val c = app ?: return
        val p = pending
        if (p != null && !p.isDone && p.getDelay(TimeUnit.SECONDS) <= seconds) return
        p?.cancel(false)
        pending = exec.schedule({ if (!flush(c)) retryLater() else backoff = 30L }, seconds, TimeUnit.SECONDS)
    }

    private fun retryLater() {
        val wait = backoff
        backoff = (backoff * 2).coerceAtMost(600L)
        flushSoon(wait)
    }

    /** Network came back: send what is waiting now. */
    fun kick(ctx: Context) {
        if (app == null) app = ctx.applicationContext
        if (enabled(ctx) && queued(ctx) > 0) { backoff = 30L; flushSoon(2) }
    }

    private val flushLock = Any()

    /** Blocking. Sends the queue oldest first; true when it is empty. */
    fun flush(c: Context): Boolean = synchronized(flushLock) {
        val p = prefs(c)
        val url = p.getString("url", null) ?: return true
        val auth = "Basic " + Base64.encodeToString("${p.getString("user", "")}:${p.getString("pass", "")}".toByteArray(), Base64.NO_WRAP)
        val d = db(c).writableDatabase
        // Never grow without limit (months offline): drop the oldest.
        d.execSQL("DELETE FROM q WHERE id NOT IN (SELECT id FROM q ORDER BY id DESC LIMIT $MAX_QUEUE)")
        while (true) {
            val rows = ArrayList<Pair<Long, String>>()
            d.rawQuery("SELECT id, body FROM q ORDER BY id LIMIT $BATCH", null).use {
                while (it.moveToNext()) rows += it.getLong(0) to it.getString(1)
            }
            if (rows.isEmpty()) return true
            when (val code = post(url, auth, rows.map { it.second })) {
                200 -> done(c, d, rows.map { it.first })
                400 -> {
                    // TRACKS refuses the whole array for one bad point: send one by one, drop the bad.
                    for (r in rows) {
                        val one = post(url, auth, listOf(r.second))
                        if (one == 200 || one == 400) done(c, d, listOf(r.first)) else return fail(p, one)
                    }
                }
                else -> return fail(p, code)
            }
        }
        true
    }

    private fun done(c: Context, d: SQLiteDatabase, ids: List<Long>) {
        d.execSQL("DELETE FROM q WHERE id IN (${ids.joinToString(",")})")
        val p = prefs(c)
        p.edit().putLong("last_sent", System.currentTimeMillis())
            .putLong("sent", p.getLong("sent", 0) + ids.size).remove("error").apply()
    }

    private fun fail(p: android.content.SharedPreferences, code: Int): Boolean {
        p.edit().putString("error", when (code) { 401 -> "revoked"; -1 -> "offline"; else -> "http_$code" }).apply()
        return false
    }

    private fun post(url: String, auth: String, bodies: List<String>): Int {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("Authorization", auth)
        c.setRequestProperty("User-Agent", "AssagaHub/${BuildConfigLite.VERSION} tracker")
        return try {
            c.outputStream.use { it.write(bodies.joinToString(",", "[", "]").toByteArray()) }
            c.responseCode.also { runCatching { (if (it < 400) c.inputStream else c.errorStream)?.use { s -> s.readBytes() } } }
        } catch (e: Exception) {
            -1
        } finally {
            c.disconnect()
        }
    }

    // ------------------------------------------------------------------ safety net

    /** Every 15 minutes: send the queue and bring the service back if Android stopped it. */
    fun schedule(ctx: Context) {
        if (!enabled(ctx)) return
        val js = ctx.getSystemService(JobScheduler::class.java)
        if (js.getPendingJob(JOB_FLUSH) != null) return
        runCatching {
            js.schedule(
                JobInfo.Builder(JOB_FLUSH, ComponentName(ctx, TrackerJob::class.java))
                    .setPeriodic(15 * 60_000L)
                    .setPersisted(true)
                    .build(),
            )
        }
    }
}

class TrackerJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "tracker-job") {
            val ctx = applicationContext
            if (Tracker.enabled(ctx)) {
                PushService.start(ctx)
                Tracker.flush(ctx)
            }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = false
}
