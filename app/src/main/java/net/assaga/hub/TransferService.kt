package net.assaga.hub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** A file to send to DRIVE. [relDir] keeps the folder structure when a whole folder is uploaded. */
data class UploadItem(val uri: Uri, val relDir: String = "")

sealed interface Transfer {
    data class Upload(val items: List<UploadItem>, val parentId: String?, val fallbackDir: String?) : Transfer
    data class Download(val url: String, val fileName: String?, val mime: String?, val userAgent: String?) : Transfer
}

/**
 * Runs uploads and downloads outside the WebView, as a foreground service: they keep going
 * when the screen is off or the app is closed, and show progress in the notification shade.
 */
class TransferService : Service() {

    companion object {
        private const val CHANNEL = "transfers"
        private const val CHANNEL_DONE = "transfers_done"
        private const val ONGOING_ID = 7001
        private val queue = LinkedBlockingQueue<Transfer>()

        /** Called on the main thread after an upload batch, so an open DRIVE page can refresh. */
        @Volatile var onUploadFinished: (() -> Unit)? = null

        fun enqueue(ctx: Context, t: Transfer) {
            queue.add(t)
            val i = Intent(ctx, TransferService::class.java)
            // Read access to shared/picked files belongs to the screen that got them, and ends
            // when it closes. Handing them to the service with the grant keeps them readable.
            if (t is Transfer.Upload && t.items.isNotEmpty()) {
                val clip = android.content.ClipData.newRawUri("files", t.items.first().uri)
                t.items.drop(1).forEach { clip.addItem(android.content.ClipData.Item(it.uri)) }
                i.clipData = clip
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startForegroundService(i)
        }

        fun ensureChannels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "העברות פעילות", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "העברות שהסתיימו", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var worker: Thread? = null
    private var doneId = 8000
    private lateinit var nm: NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
        nm = getSystemService(NotificationManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this, ONGOING_ID, progress("מתחיל…", "", 0, 0),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        if (worker?.isAlive != true) {
            worker = thread(name = "hub-transfers") {
                while (true) {
                    val t = queue.poll() ?: break
                    runCatching {
                        when (t) {
                            is Transfer.Upload -> upload(t)
                            is Transfer.Download -> download(t)
                        }
                    }.onFailure { done("ההעברה נכשלה", it.message ?: "שגיאה לא ידועה", null) }
                }
                main.post {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- notifications

    private fun openHubIntent() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun progress(title: String, text: String, done: Long, total: Long): Notification {
        val pct = if (total > 0) ((done * 100) / total).toInt() else 0
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(if (total > 0) "$pct%" else null)
            .setProgress(100, pct, total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openHubIntent())
            .setColor(0xFFFF7A1A.toInt())
            .build()
    }

    private var lastUpdate = 0L
    private fun update(title: String, text: String, done: Long, total: Long, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastUpdate < 400) return
        lastUpdate = now
        nm.notify(ONGOING_ID, progress(title, text, done, total))
    }

    private fun done(title: String, text: String, open: PendingIntent?) {
        val n = NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(open ?: openHubIntent())
            .setColor(0xFFFF7A1A.toInt())
            .build()
        nm.notify(doneId++, n)
    }

    // ---------------------------------------------------------------- upload

    private fun meta(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = it }
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        return name to size
    }

    private fun upload(job: Transfer.Upload) {
        val drive = AppStore.drive(this) ?: error("ASSAGA DRIVE לא מוגדר")
        val base = drive.url.trimEnd('/')
        val cookie = CookieManager.getInstance().getCookie(base)
        val metas = job.items.map { meta(it.uri) }
        val total = metas.sumOf { it.second.coerceAtLeast(0) }
        var sent = 0L
        var ok = 0
        val failed = mutableListOf<String>()

        job.items.forEachIndexed { i, item ->
            val (name, size) = metas[i]
            val label = "${i + 1} מתוך ${job.items.size} · $name"
            update("מעלה ל-DRIVE", label, sent, total, force = true)
            val rel = listOfNotNull(job.fallbackDir?.takeIf { job.parentId == null }, item.relDir.ifBlank { null })
                .joinToString("/")
            val q = buildString {
                append("$base/api/v1/upload?conflict=rename&name=").append(enc(name))
                job.parentId?.let { append("&parent_id=").append(enc(it)) }
                if (rel.isNotEmpty()) append("&relative_path=").append(enc(rel))
            }
            val c = (URL(q).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15000
                readTimeout = 120000
                setRequestProperty("x-requested-with", "assaga-drive")
                setRequestProperty("Content-Type", "application/octet-stream")
                if (cookie != null) setRequestProperty("Cookie", cookie)
                if (size >= 0) setFixedLengthStreamingMode(size) else setChunkedStreamingMode(256 * 1024)
            }
            try {
                val input = contentResolver.openInputStream(item.uri) ?: error("לא ניתן לקרוא את $name")
                input.use { inp -> c.outputStream.use { out -> pipe(inp, out) { n -> sent += n; update("מעלה ל-DRIVE", label, sent, total) } } }
                val code = c.responseCode
                when {
                    code in 200..299 -> ok++
                    code == 401 -> { failed += "$name (צריך להתחבר ל-DRIVE)"; }
                    else -> failed += "$name (שגיאה $code)"
                }
            } catch (e: Exception) {
                failed += "$name (${e.message ?: "שגיאת רשת"})"
            } finally {
                c.disconnect()
            }
        }

        val openDrive = PendingIntent.getActivity(
            this, 1, Shortcuts.intentFor(this, drive), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        if (failed.isEmpty()) {
            done("הועלו $ok קבצים ל-DRIVE", "${fmtSize(total)} · לחיצה פותחת את DRIVE", openDrive)
        } else {
            done("הועלו $ok, נכשלו ${failed.size}", failed.joinToString("\n"), openDrive)
        }
        main.post { onUploadFinished?.invoke() }
    }

    // ---------------------------------------------------------------- download

    private fun download(job: Transfer.Download) {
        var url = job.url
        var c: HttpURLConnection
        var hops = 0
        val cookies = CookieManager.getInstance()
        while (true) {
            c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 120000
                instanceFollowRedirects = false
                cookies.getCookie(url)?.let { setRequestProperty("Cookie", it) }
                job.userAgent?.let { setRequestProperty("User-Agent", it) }
            }
            val code = c.responseCode
            if (code in 300..399 && hops++ < 5) {
                url = URL(URL(url), c.getHeaderField("Location")).toString()
                c.disconnect()
                continue
            }
            if (code !in 200..299) {
                c.disconnect()
                error("השרת החזיר $code")
            }
            break
        }

        val disposition = c.getHeaderField("Content-Disposition")
        val mime = (c.contentType ?: job.mime)?.substringBefore(';')?.trim()
        val name = fileNameFrom(disposition) ?: job.fileName ?: URLUtil.guessFileName(url, disposition, mime)
        val total = c.contentLengthLong

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime ?: guessMime(name))
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/ASSAGA")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val target = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("לא ניתן לשמור קובץ")
        var got = 0L
        try {
            c.inputStream.use { inp ->
                contentResolver.openOutputStream(target)!!.use { out ->
                    pipe(inp, out) { n -> got += n; update("מוריד", name, got, total) }
                }
            }
            contentResolver.update(target, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            contentResolver.delete(target, null, null)
            throw e
        } finally {
            c.disconnect()
        }
        done("ההורדה הסתיימה", "$name · ${fmtSize(got)} · בתיקייה Download/ASSAGA", openFile(target, mime ?: guessMime(name)))
    }

    private fun openFile(uri: Uri, mime: String): PendingIntent {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(this, doneId, Intent.createChooser(view, "פתיחה עם"), PendingIntent.FLAG_IMMUTABLE)
    }

    // ---------------------------------------------------------------- helpers

    private fun pipe(inp: InputStream, out: OutputStream, onBytes: (Int) -> Unit) {
        val buf = ByteArray(256 * 1024)
        while (true) {
            val n = inp.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            onBytes(n)
        }
    }
}

private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

fun guessMime(name: String): String =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"

/** Reads filename*=UTF-8''… first (Hebrew names), then filename="…". */
fun fileNameFrom(disposition: String?): String? {
    if (disposition == null) return null
    Regex("filename\\*\\s*=\\s*(?:UTF-8|utf-8)''([^;]+)").find(disposition)?.let {
        return runCatching { URLDecoder.decode(it.groupValues[1].trim().trim('"'), "UTF-8") }.getOrNull()
    }
    Regex("filename\\s*=\\s*\"?([^\";]+)\"?").find(disposition)?.let { return it.groupValues[1].trim() }
    return null
}

fun fmtSize(b: Long): String = when {
    b < 0 -> "?"
    b < 1024 -> "$b B"
    b < 1024 * 1024 -> "%.0f KB".format(b / 1024.0)
    b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / 1048576.0)
    else -> "%.2f GB".format(b / 1073741824.0)
}
