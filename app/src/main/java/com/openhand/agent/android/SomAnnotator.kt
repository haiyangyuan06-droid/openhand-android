package com.openhand.agent.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Base64
import com.openhand.agent.core.UiElement
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Draws Set-of-Mark (SoM) numbered bounding boxes onto a downscaled screenshot
 * and detects FLAG_SECURE black screens via pixel luminance sampling.
 */
object SomAnnotator {

    /**
     * Returns true when >= 96% of sampled pixels are near-black, indicating a
     * FLAG_SECURE protected window (e.g., bank/payment/password screen).
     */
    fun isMostlyBlack(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return true

        val cols = 10
        val rows = 14
        var total = 0
        var dark = 0

        for (r in 1 until rows) {
            val y = (h * r) / rows
            for (c in 1 until cols) {
                val x = (w * c) / cols
                val px = bitmap.getPixel(x, y)
                val lum = (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000
                if (lum < 8) dark++
                total++
            }
        }
        return total > 0 && (dark.toFloat() / total.toFloat()) >= 0.96f
    }

    /**
     * Downscale screenshot to maxWidth (default 720px), overlay crisp numbered badges for
     * interactive elements, and JPEG-compress into Base64 to cut token cost & latency.
     */
    fun annotateAndCompress(
        source: Bitmap,
        elements: List<UiElement>,
        maxWidth: Int = 720,
        jpegQuality: Int = 65
    ): String {
        val scale = if (source.width > maxWidth) {
            maxWidth.toFloat() / source.width.toFloat()
        } else {
            1f
        }

        val targetW = (source.width * scale).roundToInt().coerceAtLeast(1)
        val targetH = (source.height * scale).roundToInt().coerceAtLeast(1)

        val scaled = Bitmap.createScaledBitmap(source, targetW, targetH, true)
        val canvasBitmap = if (scaled.isMutable && scaled.config == Bitmap.Config.ARGB_8888) {
            scaled
        } else {
            scaled.copy(Bitmap.Config.ARGB_8888, true).also {
                if (scaled !== source) scaled.recycle()
            }
        }

        val canvas = Canvas(canvasBitmap)

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
            color = Color.argb(215, 220, 62, 34)
        }
        val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(230, 220, 62, 34)
        }
        val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 20f
            isFakeBoldText = true
        }

        elements.filter { it.clickable || it.editable }.take(45).forEach { el ->
            val left = el.bounds.left * scale
            val top = el.bounds.top * scale
            val right = el.bounds.right * scale
            val bottom = el.bounds.bottom * scale

            canvas.drawRect(left, top, right, bottom, boxPaint)

            val label = el.id.toString()
            val textW = tagTextPaint.measureText(label)
            val pad = 5f
            val badgeW = textW + pad * 2
            val badgeH = 24f
            val bx = left.coerceIn(0f, (targetW - badgeW).coerceAtLeast(0f))
            val by = top.coerceIn(0f, (targetH - badgeH).coerceAtLeast(0f))

            canvas.drawRoundRect(RectF(bx, by, bx + badgeW, by + badgeH), 4f, 4f, tagBgPaint)
            canvas.drawText(label, bx + pad, by + badgeH - 6f, tagTextPaint)
        }

        val out = ByteArrayOutputStream()
        canvasBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
        canvasBitmap.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
