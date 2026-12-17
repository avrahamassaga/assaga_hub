package net.assaga.hub

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/** One APK the hub server offers (GET /api/v1/updates), and what this phone has installed. */
data class AppUpdate(
    val pkg: String,
    val name: String,
    val versionCode: Long,
    val versionName: String,
    val sha256: String,
    val size: Long,
    val url: String,
    val installedCode: Long?,
    val installedName: String?,
) {
    val installed get() = installedCode != null
    val available get() = installedCode == null || versionCode > installedCode
    val isSelf get() = pkg == SELF

    companion object {
        const val SELF = "net.assaga.hub"
    }
}

/**
 * Updates the home apps (ASSAGA HUB itself, NOC, …) from the hub server, so new versions
 * no longer travel as APK files. Publish with ../publish-apk.sh; the phone checks every few
 * hours and when the hub is open.
 *
 * Installs go through PackageInstaller with USER_ACTION_NOT_REQUIRED: Android installs
 * silently when this app is the installer of record of the package (it installed it before,
 * or adb installed it with `-i net.assaga.hub`). Otherwise Android asks once.
 */
object Updater {
    private const val JOB_CHECK = 7401
    private const val CHANNEL = "updates"
    private const val ACTION_DONE = "net.assaga.hub.INSTALL_DONE"

    /** Package → short Hebrew state shown on the updates card ("מוריד 40%", "מתקין…", errors). */
    private val _progress = MutableStateFlow<Map<String, String>>(emptyMap())
    val progress: StateFlow<Map<String, String>> = _progress
    private fun setProgress(pkg: String, text: String?) =
        _progress.update { if (text == null) it - pkg else it + (pkg to text) }

    private val busy = Any()

    // ------------------------------------------------------------------ listing

    fun installedVersion(ctx: Context, pkg: String): Pair<Long, String>? = runCatching {
        val pi = ctx.packageManager.getPackageInfo(pkg, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        code to (pi.versionName ?: "")
    }.getOrNull()

    fun fetchBlocking(ctx: Context): List<AppUpdate> {
        val c = URL("${HubServer.BASE}/api/v1/updates").openConnection() as HttpURLConnection
        c.connectTimeout = 5000
        c.readTimeout = 10000
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            val arr = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONArray("apps")
                ?: return emptyList()
            return List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val pkg = o.getString("package")
                val inst = installedVersion(ctx, pkg)
                AppUpdate(
                    pkg = pkg, name = o.optString("name", pkg), versionCode = o.getLong("versionCode"),
                    versionName = o.optString("versionName"), sha256 = o.optString("sha256"),
                    size = o.optLong("size"), url = o.getString("url"),
                    installedCode = inst?.first, installedName = inst?.second,
                )
            }.sortedWith(compareBy({ it.isSelf }, { it.name }))
        } finally {
            c.disconnect()
        }
    }

    suspend fun fetch(ctx: Context): List<AppUpdate> = withContext(Dispatchers.IO) { fetchBlocking(ctx) }

    fun canInstall(ctx: Context) = ctx.packageManager.canRequestPackageInstalls()

    /** Android's "install unknown apps" switch for this app (needed once). */
    fun installSettingsIntent(ctx: Context) =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ------------------------------------------------------------------ install

    /** Blocking. Downloads, checks the hash and hands the APK to Android. */
    fun install(ctx: Context, u: AppUpdate): Boolean = synchronized(busy) {
        try {
            setProgress(u.pkg, "מוריד…")
            val file = download(ctx, u)
            setProgress(u.pkg, "מתקין…")
            commit(ctx, u, file)
            true
        } catch (e: Exception) {
            setProgress(u.pkg, "נכשל: ${e.message ?: e.javaClass.simpleName}")
            false
        }
    }

    /** Everything newer, other apps first: updating the hub itself restarts it. */
    fun installAll(ctx: Context, updates: List<AppUpdate>, onlyInstalled: Boolean = true) {
        updates.filter { it.available && (!onlyInstalled || it.installed) }
            .sortedBy { it.isSelf }
            .forEach { install(ctx, it) }
    }

    private fun download(ctx: Context, u: AppUpdate): File {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val file = File(dir, "${u.pkg}.apk")
        val c = URL(HubServer.BASE + u.url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 60_000
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            val total = c.contentLengthLong.takeIf { it > 0 } ?: u.size
            val md = MessageDigest.getInstance("SHA-256")
            var done = 0L
            var lastPct = -1
            c.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else -1
                        if (pct != lastPct && pct % 5 == 0) { lastPct = pct; setProgress(u.pkg, "מוריד $pct%") }
                    }
                }
            }
            val sha = md.digest().joinToString("") { "%02x".format(it) }
            if (u.sha256.isNotBlank() && !sha.equals(u.sha256, ignoreCase = true)) {
                file.delete()
                error("הקובץ פגום")
            }
            return file
        } finally {
            c.disconnect()
        }
    }

    private fun commit(ctx: Context, u: AppUpdate, file: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(u.pkg)
            setSize(file.length())
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("base.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out) }
                s.fsync(out)
            }
            val done = Intent(ctx, InstallReceiver::class.java).setAction(ACTION_DONE)
                .putExtra("pkg", u.pkg).putExtra("name", u.name).putExtra("ver", u.versionName)
            // Mutable: Android adds the result extras to it.
            val sender = PendingIntent.getBroadcast(
                ctx, id, done, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            ).intentSender
            s.commit(sender)
        }
    }

    // ------------------------------------------------------------------ results / notifications

    internal fun onResult(ctx: Context, intent: Intent) {
        val pkg = intent.getStringExtra("pkg") ?: return
        val name = intent.getStringExtra("name") ?: pkg
        val ver = intent.getStringExtra("ver").orEmpty()
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                setProgress(pkg, "ממתין לאישור")
                // Works while the hub is on screen; otherwise the notification takes over.
                runCatching { ctx.startActivity(confirm) }
                notify(ctx, pkg, "עדכון ל-$name מוכן", "לחיצה לאישור ההתקנה ($ver)",
                    PendingIntent.getActivity(ctx, pkg.hashCode(), confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            }
            PackageInstaller.STATUS_SUCCESS -> {
                setProgress(pkg, null)
                File(ctx.cacheDir, "updates/$pkg.apk").delete()
                notify(ctx, pkg, "$name עודכן", "גרסה $ver", null)
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "ההתקנה נכשלה"
                setProgress(pkg, "נכשל: $msg")
                notify(ctx, pkg, "העדכון ל-$name נכשל", msg, null)
            }
        }
    }

    /** The hub just replaced itself: say so (the process was restarted). */
    fun onSelfReplaced(ctx: Context) {
        notify(ctx, AppUpdate.SELF, "ASSAGA HUB עודכן", "גרסה ${BuildConfigLite.VERSION}", null)
    }

    private fun notify(ctx: Context, pkg: String, title: String, body: String, tap: PendingIntent?) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "עדכוני אפליקציות", NotificationManager.IMPORTANCE_DEFAULT))
        val open = tap ?: PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { nm.notify(("upd:$pkg").hashCode(), n) }
    }

    // ------------------------------------------------------------------ background checks

    fun schedule(ctx: Context) {
        val js = ctx.getSystemService(JobScheduler::class.java)
        if (js.getPendingJob(JOB_CHECK) != null) return
        runCatching {
            js.schedule(
                JobInfo.Builder(JOB_CHECK, ComponentName(ctx, UpdateJob::class.java))
                    .setPeriodic(4 * 3600_000L)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build(),
            )
        }
    }

    /** Background run: install what is newer for apps this phone already has. */
    internal fun backgroundCheck(ctx: Context) {
        val list = runCatching { fetchBlocking(ctx) }.getOrNull() ?: return
        val todo = list.filter { it.available && it.installed }
        if (todo.isEmpty()) return
        if (!canInstall(ctx)) {
            notify(ctx, "all", "יש עדכונים לאפליקציות", todo.joinToString(" · ") { it.name }, null)
            return
        }
        installAll(ctx, todo)
    }
}

/** Result of every PackageInstaller session the hub commits. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) = Updater.onResult(ctx, intent)
}

class UpdateJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "updates") {
            runCatching { Updater.backgroundCheck(applicationContext) }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters) = false
}
