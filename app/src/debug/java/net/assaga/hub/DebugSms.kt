package net.assaga.hub

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder

/**
 * Debug builds only (Waydroid tests). From adb:
 *   link:   am broadcast -n net.assaga.hub/.DebugSms --es key sms_… --es phone +972… --es device <id> --es url http://…/sms/ingest
 *   insert: am broadcast -n net.assaga.hub/.DebugSms --es address +972… --es body text --ei type 1   (needs the SMS role)
 *   status: am broadcast -n net.assaga.hub/.DebugSms
 * Writing SMS needs the default-SMS role: cmd role add-role-holder android.app.role.SMS net.assaga.hub
 */
class DebugSms : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        intent.getStringExtra("key")?.let { key ->
            SmsSync.link(ctx, key, intent.getStringExtra("phone").orEmpty(), intent.getStringExtra("device").orEmpty())
            SmsSync.setDebugUrl(ctx, intent.getStringExtra("url"))
        }
        intent.getStringExtra("body")?.let { body ->
            val v = ContentValues().apply {
                put("address", intent.getStringExtra("address"))
                put("body", body)
                put("type", intent.getIntExtra("type", 1))
                put("date", System.currentTimeMillis())
                put("read", 1)
            }
            val uri = ctx.contentResolver.insert(Uri.parse("content://sms"), v)
            resultData = "inserted $uri"
            return
        }
        if (intent.getBooleanExtra("sync", false)) SmsSync.kick(ctx)
        resultData = SmsSync.status(ctx).toString()
    }
}

// Stubs Android requires before it lets an app hold the SMS role (debug only).
class DebugSmsDeliver : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) {} }
class DebugMmsDeliver : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) {} }
class DebugSmsCompose : Activity()
class DebugRespondService : Service() { override fun onBind(i: Intent?): IBinder? = null }
