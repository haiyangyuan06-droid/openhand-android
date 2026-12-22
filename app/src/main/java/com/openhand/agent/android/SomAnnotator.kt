package com.openhand.agent.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Base64
import com.openhand.agent.core.Bounds
import com.openhand.agent.core.SafetyGuard
import com.openhand.agent.core.UiElement
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

data class BlackoutCheck(
    val isFullBlack: Boolean,
    val isPartialBlack: Boolean
)

/**
 * Draws Set-of-Mark (SoM) numbered bounding boxes onto a downscaled screenshot,
 * masks the top 15% notification banner zone (covering tall Android 12–15 Heads-up SMS OTP popups),
 * redacts image pixels over any UI element containing sensitive PII (phone/ID/bank card/landline),
 * and detects both full and regional FLAG_SECURE black screens.
 */
object SomAnnotator {

    /**
     * Checks both whole screen and critical partial regions (bottom 42% secure keypad/payment drawer
     * and center 50% modal dialog) using luminance AND pixel variance so dark-mode UI is not
     * confused with uniform pure-black FLAG_SECURE masks.
     */
    fun detectSecureBlackout(bitmap: Bitmap): BlackoutCheck {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return BlackoutCheck(isFullBlack = true, isPartialBlack = false)

        val fullBlack = isRegionUniformBlack(bitmap, 0f, 0f, 1f, 1f, darkRatioThreshold = 0.95f)
        if (fullBlack) return BlackoutCheck(isFullBlack = true, isPartialBlack = false)

        // Bottom 42%: where banking/payment secure keyboards and half-screen cashiers appear
        val bottomBlack = isRegionUniformBlack(bitmap, 0.05f, 0.58f, 0.95f, 0.98f, darkRatioThreshold = 0.97f)
        // Center 50%: where secure password / verification dialogs appear
        val centerBlack = isRegionUniformBlack(bitmap, 0.15f, 0.25f, 0.85f, 0.75f, darkRatioThreshold = 0.97f)

        return BlackoutCheck(isFullBlack = false, isPartialBlack = bottomBlack || centerBlack)
    }

    private fun isRegionUniformBlack(
        bitmap: Bitmap,
        leftFrac: Float,
        topFrac: Float,
        rightFrac: Float,
        bottomFrac: Float,
        darkRatioThreshold: Float
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val x0 = (w * leftFrac).roundToInt().coerceIn(0, w - 1)
        val x1 = (w * rightFrac).roundToInt().coerceIn(x0 + 1, w)
        val y0 = (h * topFrac).roundToInt().coerceIn(0, h - 1)
        val y1 = (h * bottomFrac).roundToInt().coerceIn(y0 + 1, h)

        val cols = 10
        val rows = 10
        var total = 0
        var nearBlack = 0
        var sumLum = 0.0
        var sumSqLum = 0.0

        for (r in 1 until rows) {
            val y = y0 + ((y1 - y0) * r) / rows
            for (c in 1 until cols) {
                val x = x0 + ((x1 - x0) * c) / cols
                val px = bitmap.getPixel(x, y)
                val lum = (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000.0
                if (lum < 6.0) nearBlack++
                sumLum += lum
                sumSqLum += lum * lum
                total++
            }
        }
        if (total == 0) return true
        val darkRatio = nearBlack.toFloat() / total.toFloat()
        val mean = sumLum / total
        val variance = (sumSqLum / total) - (mean * mean)
        return darkRatio >= darkRatioThreshold && variance < 12.0
    }

    /**
     * Downscale screenshot to maxWidth (720px), mask the top 15% notification banner area,
     * paint opaque redaction rectangles over sensitive PII nodes (including full-tree PII bounds),
     * draw SoM numeric tags, and JPEG-compress.
     */
    fun annotateAndCompress(
        source: Bitmap,
        elements: List<UiElement>,
        extraPiiBounds: List<Bounds> = emptyList(),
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

        val maskPaint = Paint().apply {
            style = Paint.Style.FILL
            color = Color.rgb(22, 22, 24)
        }
        val maskTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 225, 225, 225)
            textSize = 16f
        }

        // 1. Mask top 15% (min 132px at 720p scale) to cover Android 12–15 tall Heads-up SMS OTP banners
        val maskHeight = (targetH * 0.15f).coerceAtLeast(132f).coerceAtMost(targetH * 0.25f)
        canvas.drawRect(0f, 0f, targetW.toFloat(), maskHeight, maskPaint)
        canvas.drawText("[顶部通知栏隐私遮罩 15% · 防短信验证码横幅泄露]", 16f, maskHeight * 0.55f, maskTextPaint)

        // 2. Image-level PII pixel redaction over every element / full-tree node containing phone/ID/bank card
        val piiBoxes = mutableListOf<Bounds>()
        elements.forEach { el ->
            if (el.isPassword ||
                SafetyGuard.containsSensitivePii(el.text) ||
                SafetyGuard.containsSensitivePii(el.contentDesc)
            ) {
                piiBoxes.add(el.bounds)
            }
        }
        piiBoxes.addAll(extraPiiBounds)

        val piiPaint = Paint().apply {
            style = Paint.Style.FILL
            color = Color.rgb(28, 28, 32)
        }
        piiBoxes.forEach { b ->
            if (!b.isValid) return@forEach
            val l = (b.left * scale - 4f).coerceAtLeast(0f)
            val t = (b.top * scale - 4f).coerceAtLeast(maskHeight)
            val r = (b.right * scale + 4f).coerceAtMost(targetW.toFloat())
            val bt = (b.bottom * scale + 4f).coerceAtMost(targetH.toFloat())
            if (r > l && bt > t) {
                canvas.drawRect(l, t, r, bt, piiPaint)
                if (bt - t >= 20f && r - l >= 60f) {
                    canvas.drawText("[隐私打码]", l + 6f, t + (bt - t) * 0.65f, maskTextPaint)
                }
            }
        }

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
            if (bottom <= maskHeight) return@forEach

            canvas.drawRect(left, top.coerceAtLeast(maskHeight), right, bottom, boxPaint)

            val label = el.id.toString()
            val textW = tagTextPaint.measureText(label)
            val pad = 5f
            val badgeW = textW + pad * 2
            val badgeH = 24f
            val bx = left.coerceIn(0f, (targetW - badgeW).coerceAtLeast(0f))
            val by = top.coerceIn(maskHeight, (targetH - badgeH).coerceAtLeast(maskHeight))

            canvas.drawRoundRect(RectF(bx, by, bx + badgeW, by + badgeH), 4f, 4f, tagBgPaint)
            canvas.drawText(label, bx + pad, by + badgeH - 6f, tagTextPaint)
        }

        val out = ByteArrayOutputStream()
        canvasBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
        canvasBitmap.recycle()
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }
}
