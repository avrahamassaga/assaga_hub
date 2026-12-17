package net.assaga.hub

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** One notification an app sent through the hub server (see HUB-API.md). */
data class HubEvent(
    val id: Long,
    val ts: Double,
    val app: String,
    val appName: String,
    val kind: String,
    val level: String,
    val title: String,
    val body: String,
    val url: String,
    val tag: String,
    val silent: Boolean,
) {
    companion object {
        fun fromJson(o: JSONObject) = HubEvent(
            id = o.optLong("id"), ts = o.optDouble("ts", 0.0), app = o.optString("app"),
            appName = o.optString("app_name").ifBlank { o.optString("app") }, kind = o.optString("kind"),
            level = o.optString("level", "info"), title = o.optString("title"), body = o.optString("body"),
            url = o.optString("url"), tag = o.optString("tag"), silent = o.optBoolean("silent"),
        )
    }
}

/** What an app reports about itself on the hub (GET /api/v1/apps). */
data class AppStatus(val summary: String, val level: String)

/** Client of the hub server on HOME-BIG: events, app status, actions and phone reports. */
object HubServer {
    const val BASE = "${AppStore.HOST}:20443"
    private const val PREFS = "hub_push"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun deviceId(ctx: Context): String {
        val p = prefs(ctx)
        return p.getString("device_id", null) ?: UUID.randomUUID().toString().also { p.edit().putString("device_id", it).apply() }
    }

    fun deviceName(): String =
        "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim()

    // ---- push settings / cursors
    fun pushEnabled(ctx: Context) = prefs(ctx).getBoolean("enabled", true)
    fun setPushEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("enabled", on).apply()
    fun lastId(ctx: Context): Long = prefs(ctx).getLong("last_id", -1)
    fun setLastId(ctx: Context, id: Long) = prefs(ctx).edit().putLong("last_id", id).apply()
    fun seenId(ctx: Context): Long = prefs(ctx).getLong("seen_id", 0)
    fun setSeenId(ctx: Context, id: Long) = prefs(ctx).edit().putLong("seen_id", id).apply()

    private fun get(path: String, timeout: Int = 6000): JSONObject {
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = timeout
        c.setRequestProperty("User-Agent", "AssagaHub/${BuildConfigLite.VERSION}")
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally { c.disconnect() }
    }

    private fun post(path: String, body: JSONObject): JSONObject {
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 15000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        c.setRequestProperty("User-Agent", "AssagaHub/${BuildConfigLite.VERSION}")
        try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val stream = if (c.responseCode < 400) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: "{}"
            return runCatching { JSONObject(text) }.getOrDefault(JSONObject().put("ok", c.responseCode < 400))
        } finally { c.disconnect() }
    }

    /** Newest first. */
    suspend fun events(since: Long = 0, limit: Int = 50): Pair<List<HubEvent>, Long> = withContext(Dispatchers.IO) {
        val o = get("/api/v1/events?since=$since&limit=$limit")
        val arr = o.optJSONArray("events") ?: JSONArray()
        List(arr.length()) { HubEvent.fromJson(arr.getJSONObject(it)) } to o.optLong("last_id")
    }

    suspend fun apps(): Map<String, AppStatus> = withContext(Dispatchers.IO) {
        val arr = get("/api/v1/apps").optJSONArray("apps") ?: JSONArray()
        buildMap {
            for (i in 0 until arr.length()) {
                val a = arr.getJSONObject(i)
                val st = a.optJSONObject("status") ?: continue
                val summary = st.optString("summary")
                if (summary.isNotBlank()) put(a.optString("id"), AppStatus(summary, st.optString("level", "ok")))
            }
        }
    }

    suspend fun action(appId: String, action: String, params: JSONObject = JSONObject()): JSONObject = withContext(Dispatchers.IO) {
        post("/api/v1/apps/$appId/action", JSONObject().put("action", action).put("params", params))
    }

    /** Blocking; called from the push service thread. */
    fun report(ctx: Context, report: JSONObject): Boolean = runCatching {
        post("/api/v1/report", JSONObject()
            .put("device", JSONObject().put("id", deviceId(ctx)).put("name", deviceName()))
            .put("report", report))
        true
    }.getOrDefault(false)

    /** Hebrew "x ago" for the inbox. */
    fun ago(ts: Double, now: Double = System.currentTimeMillis() / 1000.0): String {
        val s = (now - ts).toLong().coerceAtLeast(0)
        return when {
            s < 60 -> "עכשיו"
            s < 3600 -> "לפני ${s / 60} דק'"
            s < 86400 -> "לפני ${s / 3600} שע'"
            s < 7 * 86400 -> "לפני ${s / 86400} ימים"
            else -> java.text.SimpleDateFormat("dd/MM", java.util.Locale.US).format(java.util.Date((ts * 1000).toLong()))
        }
    }
}
