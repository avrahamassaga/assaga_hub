package net.assaga.hub

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One web app on the home server. */
data class HubApp(
    val id: String,
    val name: String,
    val subtitle: String,
    val url: String,
    val mark: String,      // 1–3 letters drawn on the tile and on the home-screen icon
    val color: Long,       // ARGB
    val hidden: Boolean = false,
    val icon: String = "", // key in [AppIcons]; blank = draw [mark] letters instead
) {
    /** Drawable for the pictogram, or null when this app shows letters. */
    val iconRes: Int? get() = AppIcons.res(icon)

    val port: String
        get() = Regex(":(\\d+)").find(url.substringAfter("://").substringBefore('/'))?.groupValues?.get(1) ?: "443"

    val isDrive: Boolean get() = id == "drive"

    fun toJson() = JSONObject()
        .put("id", id).put("name", name).put("subtitle", subtitle).put("url", url)
        .put("mark", mark).put("color", color).put("hidden", hidden).put("icon", icon)

    companion object {
        fun fromJson(o: JSONObject) = HubApp(
            id = o.getString("id"),
            name = o.getString("name"),
            subtitle = o.optString("subtitle"),
            url = o.getString("url"),
            mark = o.optString("mark").ifBlank { o.getString("name").take(2) },
            color = o.optLong("color", 0xFF8A8F98),
            hidden = o.optBoolean("hidden"),
            // Lists saved before 1.3 have no icon: built-in apps get their pictogram.
            icon = if (o.has("icon")) o.optString("icon") else AppStore.defaultIcon(o.getString("id"), o.getString("url")),
        )
    }
}

/** Colors a user can pick for an app. Each one is light enough for dark text on the tile. */
val AppPalette = listOf(
    0xFFF2C94CL, 0xFFFF6B4AL, 0xFFFF8FB1L, 0xFFB7A6FFL, 0xFF6FB6FFL,
    0xFF4FD1C5L, 0xFF7ED957L, 0xFFC9F06BL, 0xFFE8E2D4L, 0xFFFFA94DL, 0xFFA3B1C6L,
)

/** Pictograms an app can show instead of letters. Keys are stored, so never rename one. */
object AppIcons {
    val all: List<Pair<String, Int>> = listOf(
        "tasks" to R.drawable.ap_tasks, "tv" to R.drawable.ap_tv, "music" to R.drawable.ap_music,
        "folder" to R.drawable.ap_folder, "cloud" to R.drawable.ap_cloud, "dashboard" to R.drawable.ap_dashboard,
        "shield" to R.drawable.ap_shield, "place" to R.drawable.ap_place, "news" to R.drawable.ap_news,
        "send" to R.drawable.ap_send, "star" to R.drawable.ap_star, "key" to R.drawable.ap_key,
        "camera" to R.drawable.ap_camera, "printer" to R.drawable.ap_printer, "home" to R.drawable.ap_home,
        "chart" to R.drawable.ap_chart, "chat" to R.drawable.ap_chat, "code" to R.drawable.ap_code,
    )
    private val byKey = all.toMap()
    fun res(key: String): Int? = byKey[key]
}

object AppStore {
    const val HOST = "https://homebox-1.taile5498c.ts.net"
    const val PRINTER_URL = "$HOST:21443/"
    /** The bare camera proxy that 1.3 pointed at; apps on it move to [PRINTER_URL] once. */
    private const val OLD_CAMERA_PORT = "19443"
    private const val PREFS = "hub"
    private const val KEY = "apps_v1"

    val defaults = listOf(
        HubApp("noc", "NOC", "פתקים, משימות ויומן", "$HOST/", "N", 0xFFF2C94C, icon = "tasks"),
        HubApp("tv", "ASSAGA TV", "ערוצים בשידור חי", "$HOST:8443/", "TV", 0xFFFF6B4A, icon = "tv"),
        HubApp("music", "ASSAGA MUSIC", "הספרייה המוזיקלית", "$HOST:10443/", "♪", 0xFF7ED957, icon = "music"),
        HubApp("drive", "ASSAGA DRIVE", "קבצים, העלאה והורדה", "$HOST:15443/", "D", 0xFF6FB6FF, icon = "folder"),
        HubApp("control", "KASPER CONTROL", "שליטה בבית ובשרתים", "$HOST:9443/", "KC", 0xFFB7A6FF, icon = "dashboard"),
        HubApp("guard", "HOME GUARD", "אבטחת הבית לפי WiFi", "$HOST:18443/", "HG", 0xFFA3B1C6, icon = "shield"),
        HubApp("tracks", "KASPER TRACKS", "מפת המכשירים", "$HOST:12443/", "KT", 0xFF4FD1C5, icon = "place"),
        HubApp("i8", "I8 NEWS", "חדר החדשות", "$HOST:14443/", "I8", 0xFFFF8FB1, icon = "news"),
        HubApp("forwarder", "FORWARDER", "ניהול העברות", "$HOST:13443/", "FW", 0xFFFFA94D, icon = "send"),
        HubApp("wheel", "גלגל המזל", "הגרלות וסיבובים", "$HOST:16443/", "★", 0xFFC9F06B, icon = "star"),
        HubApp("rentpass", "RentPass", "סביבת פיתוח", "$HOST:17443/", "RP", 0xFFE8E2D4, icon = "key"),
        // PRINTER VIEW on HOME-BIG (/opt/homebox/apps/printer-view): camera relay + Klipper status.
        HubApp("printer", "המדפסת", "שידור חי, זמן שנותר וטמפ׳", PRINTER_URL, "3D", 0xFF4FD1C5, icon = "printer"),
    )

    /** Pictogram of a built-in app, or of the built-in app at the same address; blank = letters. */
    fun defaultIcon(id: String, url: String): String {
        defaults.firstOrNull { it.id == id }?.let { return it.icon }
        val port = HubApp(id, "", "", url, "", 0).port
        return defaults.firstOrNull { it.port == port }?.icon ?: ""
    }

    /** Default apps that existed in 1.0 — used to tell "new default" from "deleted by the user". */
    private val firstDefaults = setOf("noc", "tv", "music", "drive", "control", "tracks", "i8", "forwarder")

    fun load(ctx: Context): List<HubApp> {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY, null) ?: return defaults
        val saved = runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { HubApp.fromJson(arr.getJSONObject(it)) }
        }.getOrDefault(defaults)
        // Apps added to the defaults in a later version appear on phones that already have a
        // saved list; apps the user deleted stay deleted.
        // 1.4: the bare camera address (:19443) became the printer dashboard (:21443).
        if (!prefs.getBoolean("migr_printer_view", false)) {
            val moved = saved.map {
                if (it.port == OLD_CAMERA_PORT) it.copy(url = PRINTER_URL, icon = it.icon.ifBlank { "printer" }) else it
            }
            prefs.edit().putBoolean("migr_printer_view", true).apply()
            if (moved != saved) { save(ctx, moved); return load(ctx) }
        }
        // 1.4.1: the hub server names the printer "printer" (notifications, tile status). A printer
        // app the user added by hand gets that id, so taps on its notifications open it.
        if (saved.none { it.id == "printer" }) {
            val mine = saved.firstOrNull { it.url == PRINTER_URL }
            if (mine != null) {
                save(ctx, saved.map { if (it === mine) it.copy(id = "printer") else it })
                return load(ctx)
            }
        }
        val known = prefs.getStringSet(KEY_KNOWN, null) ?: firstDefaults
        // A default whose address the user already added by hand (e.g. the printer camera) isn't doubled.
        val fresh = defaults.filter { it.id !in known && saved.none { s -> s.id == it.id || s.port == it.port } }
        if (fresh.isEmpty() && known.containsAll(defaults.map { it.id })) return saved
        val merged = saved + fresh
        save(ctx, merged)
        return merged
    }

    private const val KEY_KNOWN = "known_defaults"

    fun save(ctx: Context, apps: List<HubApp>) {
        val arr = JSONArray().apply { apps.forEach { put(it.toJson()) } }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY, arr.toString())
            .putStringSet(KEY_KNOWN, defaults.map { it.id }.toSet())
            .apply()
    }

    fun find(ctx: Context, id: String?): HubApp? = id?.let { i -> load(ctx).firstOrNull { it.id == i } }

    fun drive(ctx: Context): HubApp? = find(ctx, "drive")

    /** Counts launches so the launcher long-press menu shows the apps used most. */
    fun noteLaunch(ctx: Context, id: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.edit().putInt("launch_$id", p.getInt("launch_$id", 0) + 1).apply()
    }

    fun launches(ctx: Context, id: String): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("launch_$id", 0)
}
