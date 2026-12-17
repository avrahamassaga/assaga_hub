package net.assaga.hub

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

object Shortcuts {
    /**
     * Opens [app] in the hub's own task. CLEAR_TOP + SINGLE_TOP reuse the one app window that
     * may already be open, so tapping again, a notification or a home-screen icon never stacks
     * a second copy of an app (1.2 opened a new task each time).
     */
    fun intentFor(ctx: Context, app: HubApp): Intent =
        Intent(ctx, WebAppActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .setData(Uri.parse("hub://app/${app.id}"))
            .putExtra(WebAppActivity.EXTRA_APP, app.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

    fun open(ctx: Context, app: HubApp) {
        AppStore.noteLaunch(ctx, app.id)
        ctx.startActivity(intentFor(ctx, app))
        ShortcutManagerCompat.reportShortcutUsed(ctx, app.id)
    }

    private fun info(ctx: Context, app: HubApp, rank: Int = 0) =
        ShortcutInfoCompat.Builder(ctx, app.id)
            .setShortLabel(app.name.take(24))
            .setLongLabel(app.name)
            .setIcon(IconCompat.createWithAdaptiveBitmap(IconFactory.adaptive(ctx, app)))
            .setIntent(intentFor(ctx, app))
            .setRank(rank)
            .build()

    fun canPin(ctx: Context) = ShortcutManagerCompat.isRequestPinShortcutSupported(ctx)

    /** Asks the launcher to add a real home-screen icon for this one app. */
    fun pin(ctx: Context, app: HubApp): Boolean =
        ShortcutManagerCompat.requestPinShortcut(ctx, info(ctx, app), null)

    /**
     * Long-pressing the hub's own icon shows the apps used most. Also refreshes pinned
     * icons, so a renamed or recolored app changes on the home screen too.
     */
    fun sync(ctx: Context, apps: List<HubApp>) {
        val visible = apps.filterNot { it.hidden }
        val top = visible.sortedByDescending { AppStore.launches(ctx, it.id) }
            .take(ShortcutManagerCompat.getMaxShortcutCountPerActivity(ctx).coerceAtMost(4))
        runCatching {
            ShortcutManagerCompat.setDynamicShortcuts(ctx, top.mapIndexed { i, a -> info(ctx, a, i) })
            val pinned = ShortcutManagerCompat.getShortcuts(ctx, ShortcutManagerCompat.FLAG_MATCH_PINNED).map { it.id }.toSet()
            val toUpdate = apps.filter { it.id in pinned }.map { info(ctx, it) }
            if (toUpdate.isNotEmpty()) ShortcutManagerCompat.updateShortcuts(ctx, toUpdate)
            val gone = pinned - apps.map { it.id }.toSet()
            if (gone.isNotEmpty()) ShortcutManagerCompat.disableShortcuts(ctx, gone.toList(), "האפליקציה הוסרה מ-ASSAGA HUB")
        }
    }
}
