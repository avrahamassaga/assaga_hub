package net.assaga.hub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Keeps one live connection (SSE) to the hub server on HOME-BIG and turns every event an app
 * publishes into a real Android notification, even when the hub is closed. Also tells the
 * server about this phone (battery, WiFi, local IP) so apps like HOME GUARD can use it.
 */
class PushService : Service() {

    companion object {
        const val CHANNEL_SERVICE = "push_service"
        private const val ONGOING_ID = 7100
        private const val ACTION_STOP = "net.assaga.hub.PUSH_STOP"
        private const val CATCH_UP_SECONDS = 600

        private const val ACTION_REFRESH = "net.assaga.hub.PUSH_REFRESH"

        /** Runs for push notifications, for location (KASPER TRACKS), or both. */
        fun start(ctx: Context) {
            if (!HubServer.pushEnabled(ctx) && !Tracker.enabled(ctx)) return
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, PushService::class.java)) }
        }

        /** Settings changed (push or location on/off): re-evaluate a running service. */
        fun refresh(ctx: Context) {
            if (!HubServer.pushEnabled(ctx) && !Tracker.enabled(ctx)) return
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, PushService::class.java).setAction(ACTION_REFRESH)) }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.startService(Intent(ctx, PushService::class.java).setAction(ACTION_STOP)) }
        }

        fun channelFor(ctx: Context, appId: String, appName: String): String {
            val id = "app_$appId"
            val nm = ctx.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(id) == null) {
                nm.createNotificationChannel(NotificationChannel(id, appName.ifBlank { appId }, NotificationManager.IMPORTANCE_HIGH))
            }
            return id
        }

        /** Intent that opens [app] at the event's path (only paths on the app's own host). */
        fun openIntent(ctx: Context, appId: String, url: String): Intent {
            val app = AppStore.find(ctx, appId)
                ?: return Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val i = Shortcuts.intentFor(ctx, app)
            if (url.isNotBlank()) i.putExtra(WebAppActivity.EXTRA_URL, url)
            return i
        }
    }

    @Volatile private var running = false
    /** The SSE loop (push notifications) – off when only location is wanted. */
    @Volatile private var pushOn = false
    private var started = false
    @Volatile private var conn: HttpURLConnection? = null
    private var worker: Thread? = null
    private val reports = Executors.newSingleThreadScheduledExecutor()
    private lateinit var nm: NotificationManager
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var connected = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_SERVICE, "חיבור להתראות מהשרת", NotificationManager.IMPORTANCE_MIN).apply {
            setShowBadge(false)
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val wantPush = HubServer.pushEnabled(this) && intent?.action != ACTION_STOP
        val wantLocation = Tracker.enabled(this) && Tracker.hasPermission(this)
        if (!wantPush && !Tracker.enabled(this)) {
            shutdown()
            return START_NOT_STICKY
        }
        val n = ongoing(if (wantPush) "מתחבר ל-HOME-BIG…" else "שולח מיקום ל-KASPER TRACKS")
        var location = false
        if (Build.VERSION.SDK_INT >= 34) {
            val special = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            location = wantLocation && runCatching {
                ServiceCompat.startForeground(this, ONGOING_ID, n, special or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            }.isSuccess
            if (!location) ServiceCompat.startForeground(this, ONGOING_ID, n, special)
        } else if (Build.VERSION.SDK_INT >= 29 && wantLocation) {
            location = runCatching { startForeground(ONGOING_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION) }.isSuccess
            if (!location) startForeground(ONGOING_ID, n)
        } else {
            startForeground(ONGOING_ID, n)
            location = wantLocation
        }
        running = true
        if (!started) {
            started = true
            reports.scheduleWithFixedDelay({ sendReport() }, 10, 10, TimeUnit.MINUTES)
            watchNetwork()
        }
        if (wantPush && worker?.isAlive != true) {
            pushOn = true
            worker = thread(name = "hub-push") { loop() }
        } else if (!wantPush && pushOn) {
            pushOn = false
            runCatching { conn?.disconnect() }
        }
        if (location) Tracker.start(this) else Tracker.stop()
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        pushOn = false
        Tracker.stop()
        runCatching { conn?.disconnect() }
        netCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        reports.shutdownNow()
        super.onDestroy()
    }

    private fun shutdown() {
        running = false
        pushOn = false
        Tracker.stop()
        runCatching { conn?.disconnect() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ------------------------------------------------------------------ SSE loop

    private fun loop() {
        var backoff = 2_000L
        while (running && pushOn) {
            try {
                if (HubServer.lastId(this) < 0) {
                    // First run: start from now, so a fresh install is not flooded with old events.
                    val o = JSONObject(URL("${HubServer.BASE}/api/v1/events?limit=1").readText())
                    HubServer.setLastId(this, o.optLong("last_id"))
                }
                stream()
                backoff = 2_000L
            } catch (e: Exception) {
                if (!running || !pushOn) break
            }
            setConnected(false)
            if (!running || !pushOn) break
            Thread.sleep(backoff)
            backoff = (backoff * 2).coerceAtMost(60_000L)
        }
    }

    private fun stream() {
        val since = HubServer.lastId(this)
        val dev = java.net.URLEncoder.encode(HubServer.deviceId(this), "UTF-8")
        val c = URL("${HubServer.BASE}/api/v1/stream?since=$since&device=$dev").openConnection() as HttpURLConnection
        conn = c
        c.connectTimeout = 10_000
        c.readTimeout = 70_000 // the server pings every 20 s
        c.setRequestProperty("Accept", "text/event-stream")
        c.setRequestProperty("Last-Event-ID", since.toString())
        c.setRequestProperty("User-Agent", "AssagaHub/${BuildConfigLite.VERSION} push")
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            setConnected(true)
            reports.execute { sendReport() }
            c.inputStream.bufferedReader().use { r ->
                var id: Long? = null
                var event = "message"
                val data = StringBuilder()
                while (running && pushOn) {
                    val line = r.readLine() ?: break
                    when {
                        line.isEmpty() -> {
                            if (data.isNotEmpty()) dispatch(id, event, data.toString())
                            id = null; event = "message"; data.setLength(0)
                        }
                        line.startsWith(":") -> Unit // ping
                        line.startsWith("id:") -> id = line.substring(3).trim().toLongOrNull()
                        line.startsWith("event:") -> event = line.substring(6).trim()
                        line.startsWith("data:") -> {
                            if (data.isNotEmpty()) data.append('\n')
                            data.append(line.substring(5).removePrefix(" "))
                        }
                    }
                }
            }
        } finally {
            c.disconnect()
            conn = null
        }
    }

    private fun dispatch(id: Long?, event: String, data: String) {
        if (event != "notify" && event != "message") return
        val ev = runCatching { HubEvent.fromJson(JSONObject(data)) }.getOrNull() ?: return
        val eid = id ?: ev.id
        val now = System.currentTimeMillis() / 1000.0
        if (!ev.silent && now - ev.ts < CATCH_UP_SECONDS) notifyEvent(ev)
        if (eid > HubServer.lastId(this)) HubServer.setLastId(this, eid)
    }

    private fun notifyEvent(ev: HubEvent) {
        val app = AppStore.find(this, ev.app)
        val channel = channelFor(this, ev.app, app?.name ?: ev.appName)
        val nid = if (ev.tag.isNotBlank()) (ev.app + ev.tag).hashCode() else ev.id.toInt()
        val pi = PendingIntent.getActivity(
            this, nid, openIntent(this, ev.app, ev.url),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val b = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(ev.title.ifBlank { ev.appName })
            .setContentText(ev.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(ev.body))
            .setSubText(app?.name ?: ev.appName)
            .setWhen((ev.ts * 1000).toLong())
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setPriority(if (ev.level == "alert") NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_HIGH)
        if (app != null) b.setLargeIcon(IconFactory.rounded(this, app)).setColor(app.color.toInt())
        if (ev.level == "alert") b.setCategory(NotificationCompat.CATEGORY_ALARM)
        else b.setCategory(NotificationCompat.CATEGORY_STATUS)
        runCatching { nm.notify(nid, b.build()) }
    }

    // ------------------------------------------------------------------ ongoing notification

    private fun ongoing(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle("ASSAGA HUB")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(pi)
            .build()
    }

    private fun setConnected(on: Boolean) {
        if (on == connected) return
        connected = on
        val text = when {
            !pushOn -> "שולח מיקום ל-KASPER TRACKS"
            on -> "מחובר ל-HOME-BIG · ממתין להתראות"
            else -> "אין חיבור לשרת · מנסה שוב…"
        }
        runCatching { nm.notify(ONGOING_ID, ongoing(text)) }
    }

    // ------------------------------------------------------------------ phone reports

    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                Tracker.kick(this@PushService)
                later()
            }
            override fun onLost(network: Network) {
                // The stream may have been riding on the lost network: reconnect now instead of
                // waiting for the read timeout.
                runCatching { conn?.disconnect() }
                later()
            }
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = later()
            private fun later() {
                runCatching { reports.schedule({ sendReport() }, 3, TimeUnit.SECONDS) }
            }
        }
        // All networks, not just the default one: with Tailscale on, the default is the VPN.
        runCatching {
            cm.registerNetworkCallback(android.net.NetworkRequest.Builder().build(), cb)
            netCallback = cb
        }
    }

    /** 100.64.0.0/10 – Tailscale (CGNAT) addresses, never the home LAN. */
    private fun isCgnat(a: java.net.InetAddress): Boolean {
        val b = a.address
        return b.size == 4 && (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
    }

    private fun sendReport() {
        if (!running) return
        val cm = getSystemService(ConnectivityManager::class.java)
        var wifiIp: String? = null
        var network = "none"
        @Suppress("DEPRECATION")
        for (n in runCatching { cm.allNetworks }.getOrDefault(emptyArray())) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            // Tailscale's VPN network also carries TRANSPORT_WIFI (its underlying link): skip it,
            // otherwise the 100.x tailnet address is reported instead of the home WiFi address.
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                    network = "wifi"
                    cm.getLinkProperties(n)?.linkAddresses?.map { it.address }
                        ?.firstOrNull { it is Inet4Address && !isCgnat(it) }?.hostAddress
                        ?.let { wifiIp = it }
                }
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && network == "none" -> network = "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) && network == "none" -> network = "ethernet"
            }
        }
        val bm = getSystemService(BatteryManager::class.java)
        val battery = registerReceiver(null as BroadcastReceiver?, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val report = JSONObject()
            .put("battery", bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1)
            .put("charging", charging)
            .put("network", network)
            .put("local_ip", wifiIp ?: JSONObject.NULL)
            .put("app_version", BuildConfigLite.VERSION)
            .put("android", Build.VERSION.RELEASE)
        Tracker.report(this)?.let { report.put("tracking", it) }
        HubServer.report(this, report)
    }
}
