package net.assaga.hub

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.content.ContextCompat

/** Draws each app's own icon, so every pinned shortcut and every notification looks different. */
object IconFactory {
    private const val INK = 0xFF121212.toInt()

    /** Full-bleed square for an adaptive icon: the launcher crops it to its own shape (safe zone ≈ 61%). */
    fun adaptive(ctx: Context, app: HubApp, size: Int = 432): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(app.color.toInt())
        drawGlyph(ctx, c, app, size / 2f, size / 2f, size * 0.36f)
        return bmp
    }

    /** Rounded square, for notifications. */
    fun rounded(ctx: Context, app: HubApp, size: Int = 192): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = app.color.toInt() }
        c.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), size * 0.26f, size * 0.26f, p)
        drawGlyph(ctx, c, app, size / 2f, size / 2f, size * 0.56f)
        return bmp
    }

    /** The pictogram, or the letters for apps without one. [box] is the glyph's size. */
    private fun drawGlyph(ctx: Context, c: Canvas, app: HubApp, cx: Float, cy: Float, box: Float) {
        val res = app.iconRes
        val d = res?.let { ContextCompat.getDrawable(ctx, it)?.mutate() }
        if (d != null) {
            d.setTint(INK)
            val h = box / 2
            d.setBounds((cx - h).toInt(), (cy - h).toInt(), (cx + h).toInt(), (cy + h).toInt())
            d.draw(c)
            return
        }
        val mark = app.mark.ifBlank { app.name.take(1) }
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK
            typeface = Typeface.create(Typeface.DEFAULT, 900, false)
            textAlign = Paint.Align.CENTER
            letterSpacing = -0.04f
        }
        // One letter is drawn large, three letters smaller, so all marks feel the same weight.
        p.textSize = box * when (mark.length) { 1 -> 1.0f; 2 -> 0.74f; else -> 0.55f }
        val fm = p.fontMetrics
        c.drawText(mark, cx, cy - (fm.ascent + fm.descent) / 2f, p)
    }
}
