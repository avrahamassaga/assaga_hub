package net.assaga.hub

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * SMS backup to NOC (HOME-BIG). NOC owns the data: messages are filed under the phone
 * number of the NOC account that linked this phone (see NOC /sms/link and /sms/ingest).
 *
 * The phone keeps a cursor (the last SMS `_id` uploaded) and sends everything newer in
 * batches. Upload is triggered by JobScheduler, so it works without the hub being open:
 *  - a content-trigger job on content://sms (every received or sent SMS),
 *  - a periodic job every 30 minutes (safety net, survives reboots),
 *  - an immediate job after linking / granting permission.
 * The server de-duplicates, so sending a message twice is harmless.
 */
object SmsSync {
    private const val PREFS = "sms_sync"
    private const val JOB_CONTENT = 7301
    private const val JOB_PERIODIC = 7302
    private const val JOB_NOW = 7303
    private const val BATCH = 300
    private const val PENDING_GIVE_UP_MS = 24 * 3600_000L
    val INGEST_URL = "${AppStore.HOST}/sms/ingest"
    private val SMS_URI: Uri = Uri.parse("content://sms")
    private val lock = Any()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun linked(ctx: Context) = prefs(ctx).getString("key", null) != null

    fun hasPermission(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED

    /** Debug builds only (tests in Waydroid): upload somewhere else than HOME-BIG. */
    private fun ingestUrl(ctx: Context): String {
        val debuggable = ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        return (if (debuggable) prefs(ctx).getString("debug_url", null) else null) ?: INGEST_URL
    }

    internal fun setDebugUrl(ctx: Context, url: String?) = prefs(ctx).edit().putString("debug_url", url).apply()

    private fun hasContacts(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** New link from the NOC page. A new key (new account or number) starts over from the first SMS. */
    fun link(ctx: Context, key: String, phone: String, deviceId: String) {
        prefs(ctx).edit()
            .putString("key", key).putString("phone", phone).putString("device_id", deviceId)
            .putLong("last_id", 0).putLong("uploaded", 0).remove("error").remove("last_sync")
            .apply()
        schedule(ctx)
        kick(ctx)
    }

    fun unlink(ctx: Context) {
        prefs(ctx).edit().clear().apply()
        val js = ctx.getSystemService(JobScheduler::class.java)
        listOf(JOB_CONTENT, JOB_PERIODIC, JOB_NOW).forEach { js.cancel(it) }
    }

    fun status(ctx: Context): JSONObject {
        val p = prefs(ctx)
        val o = JSONObject().put("linked", linked(ctx)).put("permission", hasPermission(ctx))
        if (linked(ctx)) {
            o.put("deviceId", p.getString("device_id", "")).put("phone", p.getString("phone", ""))
                .put("uploaded", p.getLong("uploaded", 0)).put("lastId", p.getLong("last_id", 0))
            if (p.contains("last_sync")) o.put("lastSync", p.getLong("last_sync", 0))
            p.getString("error", null)?.let { o.put("error", it) }
        }
        return o
    }

    // ------------------------------------------------------------------ scheduling

    private fun component(ctx: Context) = ComponentName(ctx, SmsSyncJob::class.java)

    /** Arms the content trigger and the periodic job (idempotent). */
    fun schedule(ctx: Context) {
        if (!linked(ctx)) return
        val js = ctx.getSystemService(JobScheduler::class.java)
        runCatching { js.schedule(contentJob(ctx)) }
        if (js.getPendingJob(JOB_PERIODIC) == null) {
            runCatching {
                js.schedule(
                    JobInfo.Builder(JOB_PERIODIC, component(ctx))
                        .setPeriodic(30 * 60_000L)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setPersisted(true)
                        .build(),
                )
            }
        }
    }

    /** Content-trigger jobs fire once: re-armed after every run, at boot and when the hub opens. */
    private fun contentJob(ctx: Context): JobInfo =
        JobInfo.Builder(JOB_CONTENT, component(ctx))
            .addTriggerContentUri(JobInfo.TriggerContentUri(SMS_URI, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
            .setTriggerContentUpdateDelay(2_000)
            .setTriggerContentMaxDelay(20_000)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .build()

    internal fun rearmContent(ctx: Context) {
        if (linked(ctx)) runCatching { ctx.getSystemService(JobScheduler::class.java).schedule(contentJob(ctx)) }
    }

    /** Upload as soon as there is a network. */
    fun kick(ctx: Context) {
        if (!linked(ctx)) return
        runCatching {
            ctx.getSystemService(JobScheduler::class.java).schedule(
                JobInfo.Builder(JOB_NOW, component(ctx))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                    .build(),
            )
        }
    }

    internal fun isNowJob(id: Int) = id == JOB_NOW
    internal fun isContentJob(id: Int) = id == JOB_CONTENT

    // ------------------------------------------------------------------ upload

    private class Pending(val id: Long, val json: JSONObject)

    /** Blocking. Uploads everything after the cursor. True when nothing is left to send. */
    fun sync(ctx: Context): Boolean = synchronized(lock) {
        val p = prefs(ctx)
        val key = p.getString("key", null) ?: return true
        if (!hasPermission(ctx)) {
            p.edit().putString("error", "no_permission").apply()
            return false
        }
        val names = HashMap<String, String?>()
        val now = System.currentTimeMillis()
        var cursorId = p.getLong("last_id", 0)
        val batch = ArrayList<Pending>(BATCH)
        // Lowest id still waiting to be sent (outbox/queued): the cursor never passes it,
        // so the message is picked up once it turns into a sent message.
        var blockedAt = Long.MAX_VALUE

        fun flush(): Boolean {
            if (batch.isEmpty()) return true
            val arr = JSONArray()
            batch.forEach { arr.put(it.json) }
            val res = post(ingestUrl(ctx), key, JSONObject()
                .put("device", JSONObject().put("id", HubServer.deviceId(ctx)).put("name", HubServer.deviceName()))
                .put("messages", arr))
            if (res == null) return false
            val maxId = batch.last().id
            if (maxId > cursorId) cursorId = minOf(maxId, blockedAt - 1)
            p.edit()
                .putLong("last_id", cursorId)
                .putLong("uploaded", p.getLong("uploaded", 0) + res.optInt("inserted"))
                .putLong("last_sync", System.currentTimeMillis())
                .remove("error")
                .apply()
            batch.clear()
            return true
        }

        val projection = arrayOf(
            Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE,
            Telephony.Sms.DATE_SENT, Telephony.Sms.TYPE, Telephony.Sms.READ,
        )
        val c = runCatching {
            ctx.contentResolver.query(SMS_URI, projection, "${Telephony.Sms._ID} > ?", arrayOf(cursorId.toString()), "${Telephony.Sms._ID} ASC")
        }.getOrNull()
        if (c == null) {
            p.edit().putString("error", "query_failed").apply()
            return false
        }
        c.use {
            while (it.moveToNext()) {
                val id = it.getLong(0)
                val type = it.getInt(5)
                val date = it.getLong(3)
                val direction = when (type) {
                    Telephony.Sms.MESSAGE_TYPE_INBOX -> "in"
                    Telephony.Sms.MESSAGE_TYPE_SENT -> "out"
                    Telephony.Sms.MESSAGE_TYPE_OUTBOX, Telephony.Sms.MESSAGE_TYPE_QUEUED -> {
                        if (now - date < PENDING_GIVE_UP_MS) blockedAt = minOf(blockedAt, id)
                        null
                    }
                    else -> null // drafts, failed
                }
                if (direction == null) continue
                val address = it.getString(1).orEmpty()
                val o = JSONObject()
                    .put("androidId", id)
                    .put("address", address)
                    .put("body", it.getString(2).orEmpty())
                    .put("date", date)
                    .put("dateSent", it.getLong(4))
                    .put("type", direction)
                    .put("read", it.getInt(6) != 0)
                contactName(ctx, address, names)?.let { n -> o.put("name", n) }
                batch += Pending(id, o)
                if (batch.size >= BATCH && !flush()) return false
            }
        }
        if (!flush()) return false
        // Nothing new to send, but the cursor may still move over skipped rows (drafts…).
        return true
    }

    private fun contactName(ctx: Context, address: String, cache: HashMap<String, String?>): String? {
        if (address.isBlank() || !hasContacts(ctx)) return null
        if (!address.any { it.isDigit() }) return null
        return cache.getOrPut(address) {
            runCatching {
                val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
                ctx.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
        }
    }

    /** Parsed reply, or null on failure (the reason is kept in prefs for the NOC page). */
    private fun post(url: String, key: String, body: JSONObject): JSONObject? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 60_000
        c.requestMethod = "POST"
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        c.setRequestProperty("X-Sms-Key", key)
        c.setRequestProperty("User-Agent", "AssagaHub/${BuildConfigLite.VERSION} sms")
        return try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            if (code == 200) {
                JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            } else {
                lastError = when (code) {
                    401 -> "revoked"
                    409 -> "phone_changed"
                    else -> "http_$code"
                }
                null
            }
        } catch (e: Exception) {
            lastError = "offline"
            null
        } finally {
            c.disconnect()
        }
    }

    @Volatile private var lastError: String? = null

    internal fun runJob(ctx: Context): Boolean {
        lastError = null
        val ok = runCatching { sync(ctx) }.getOrElse { lastError = it.javaClass.simpleName; false }
        lastError?.let { prefs(ctx).edit().putString("error", it).apply() }
        return ok
    }
}

/** Runs [SmsSync] for every job it schedules. */
class SmsSyncJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        thread(name = "sms-sync") {
            val ok = SmsSync.runJob(applicationContext)
            if (SmsSync.isContentJob(params.jobId)) SmsSync.rearmContent(applicationContext)
            // Only the one-off job retries with backoff; the others come back on their own.
            jobFinished(params, !ok && SmsSync.isNowJob(params.jobId))
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (SmsSync.isContentJob(params.jobId)) SmsSync.rearmContent(applicationContext)
        return SmsSync.isNowJob(params.jobId)
    }
}
