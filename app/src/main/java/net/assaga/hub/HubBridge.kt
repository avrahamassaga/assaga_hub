package net.assaga.hub

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.core.app.NotificationCompat

/**
 * window.AssagaHub inside every app. A page can check `if (window.AssagaHub)` and then use
 * native things a PWA cannot: notifications, vibration, saving files, opening another app.
 */
class HubBridge(private val act: WebAppActivity, private val app: HubApp) {

    @JavascriptInterface fun version(): String = "1"

    @JavascriptInterface fun toast(text: String) {
        act.runOnUiThread { Toast.makeText(act, text, Toast.LENGTH_SHORT).show() }
    }

    @JavascriptInterface fun vibrate(ms: Int) {
        val v = act.getSystemService(Vibrator::class.java) ?: return
        v.vibrate(VibrationEffect.createOneShot(ms.coerceIn(1, 2000).toLong(), VibrationEffect.DEFAULT_AMPLITUDE))
    }

    /** A real Android notification; tapping it returns to this app. */
    @JavascriptInterface fun notify(title: String, body: String) {
        val nm = act.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("apps", "התראות מהאפליקציות", NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(
            act, app.id.hashCode(), Shortcuts.intentFor(act, app),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(act, "apps")
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setLargeIcon(IconFactory.rounded(act, app))
            .setContentTitle(title)
            .setContentText(body)
            .setSubText(app.name)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setColor(app.color.toInt())
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify((app.id + title + body).hashCode(), n) }
    }

    @JavascriptInterface fun openApp(id: String) {
        val target = AppStore.find(act, id) ?: return
        act.runOnUiThread { Shortcuts.open(act, target) }
    }

    /** Saves a data: URL (from a blob download) into Download/ASSAGA. */
    @JavascriptInterface fun saveDataUrl(dataUrl: String, name: String, mime: String) {
        runCatching {
            val bytes = Base64.decode(dataUrl.substringAfter(","), Base64.DEFAULT)
            val type = mime.ifBlank { dataUrl.substringAfter("data:").substringBefore(';') }.ifBlank { "application/octet-stream" }
            val fileName = name.ifBlank { "assaga-${System.currentTimeMillis()}" }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, type)
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/ASSAGA")
            }
            val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
            act.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            toast("נשמר: Download/ASSAGA/$fileName")
        }.onFailure { toast("השמירה נכשלה") }
    }

    @JavascriptInterface fun downloadName(href: String, name: String) {
        if (name.isNotBlank()) act.downloadNames[href] = name.substringAfterLast('/')
    }

    @JavascriptInterface fun platform(): String = "android ${Build.VERSION.RELEASE}"

    // ---- SMS backup (NOC only). Every other app on the server shares this bridge, so these
    // answer only on NOC's own origin; the upload address is fixed in [SmsSync], never from JS.

    private fun onNoc(): Boolean {
        val page = act.pageUrl ?: return false
        val u = android.net.Uri.parse(page)
        val home = android.net.Uri.parse(AppStore.HOST)
        return u.scheme == "https" && u.host == home.host && (u.port == -1 || u.port == 443)
    }

    @JavascriptInterface fun smsLink(key: String, phone: String, deviceId: String) {
        if (!onNoc() || !key.startsWith("sms_")) return
        SmsSync.link(act, key, phone, deviceId)
        act.runOnUiThread { act.requestSmsPermissions() }
    }

    @JavascriptInterface fun smsUnlink() {
        if (onNoc()) SmsSync.unlink(act)
    }

    @JavascriptInterface fun smsStatus(): String = if (onNoc()) SmsSync.status(act).toString() else "{}"

    @JavascriptInterface fun smsDeviceName(): String = HubServer.deviceName()
}
