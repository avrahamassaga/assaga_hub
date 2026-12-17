package net.assaga.hub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Brings the push connection back after a reboot or an app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                PushService.start(ctx)
                SmsSync.schedule(ctx)
                Updater.schedule(ctx)
                Tracker.schedule(ctx)
                if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) Updater.onSelfReplaced(ctx)
            }
        }
    }
}
