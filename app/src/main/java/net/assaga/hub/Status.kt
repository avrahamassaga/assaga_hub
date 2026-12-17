package net.assaga.hub

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

sealed interface Health {
    data object Unknown : Health
    data class Up(val ms: Long) : Health
    data class Down(val reason: String) : Health
}

object StatusChecker {
    suspend fun check(url: String): Health = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 4000
            c.instanceFollowRedirects = false
            c.requestMethod = "GET"
            c.setRequestProperty("User-Agent", "AssagaHub/1.0 status")
            val code = c.responseCode
            c.disconnect()
            val ms = (System.nanoTime() - t0) / 1_000_000
            // A login page (401/403) or a redirect still means the app is running.
            if (code < 500) Health.Up(ms) else Health.Down("שגיאה $code")
        } catch (e: java.net.UnknownHostException) {
            Health.Down("אין Tailscale")
        } catch (e: java.net.SocketTimeoutException) {
            Health.Down("לא עונה")
        } catch (e: Exception) {
            Health.Down("לא זמין")
        }
    }

    suspend fun checkAll(apps: List<HubApp>): Map<String, Health> = coroutineScope {
        apps.map { a -> async { a.id to check(a.url) } }.awaitAll().toMap()
    }
}

/** DRIVE storage for the home card. Uses the DRIVE login the WebView already holds. */
data class DriveStorage(val used: Long, val total: Long, val files: Int)

sealed interface DriveInfo {
    data object Loading : DriveInfo
    data object SignedOut : DriveInfo
    data class Ready(val s: DriveStorage) : DriveInfo
    data object Unavailable : DriveInfo
}

object DriveStats {
    suspend fun fetch(driveUrl: String): DriveInfo = withContext(Dispatchers.IO) {
        try {
            val base = driveUrl.trimEnd('/')
            val cookie = android.webkit.CookieManager.getInstance().getCookie(base) ?: return@withContext DriveInfo.SignedOut
            val c = URL("$base/api/v1/stats").openConnection() as HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 6000
            c.setRequestProperty("Cookie", cookie)
            val code = c.responseCode
            if (code == 401 || code == 403) return@withContext DriveInfo.SignedOut
            if (code != 200) return@withContext DriveInfo.Unavailable
            val o = org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            c.disconnect()
            val used = o.optLong("used_bytes")
            val quota = o.optLong("quota_bytes")
            // No quota: the limit is what the server disk still has room for.
            val total = if (quota > 0) quota else used + o.optLong("disk_free_bytes")
            DriveInfo.Ready(DriveStorage(used, total, o.optInt("files")))
        } catch (e: Exception) {
            DriveInfo.Unavailable
        }
    }
}
