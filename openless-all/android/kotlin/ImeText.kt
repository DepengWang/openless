package com.openless.app

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path

/*
 * [LOCAL-ONLY] Text helpers of the keyboard, split out of OpenLessImeService.kt
 * unchanged: the UI-language pick, simplified/traditional output and the
 * stroke code shown in the encode preview. Extension functions on the
 * service, so call sites are unchanged.
 */

internal fun OpenLessImeService.ui(zh: String, en: String) = if (englishUi) en else zh

internal fun OpenLessImeService.outputScript(text: String): String {
    if (!traditionalOutput) return text
    return runCatching { simplifiedToTraditional.transliterate(text) }.getOrDefault(text)
}

// The 5th stroke has no plain-text glyph in the encode preview — it's
// drawn as the same shape as the "5" key's own icon (an ImageSpan), so
// the preview and the key read as the same stroke instead of the bare
// "乙" character.
internal fun OpenLessImeService.displayStrokeCode(code: String): CharSequence {
    val builder = android.text.SpannableStringBuilder()
    code.forEach { stroke ->
        when (stroke) {
            'h' -> builder.append('一')
            's' -> builder.append('丨')
            'p' -> builder.append('丿')
            'n' -> builder.append('丶')
            'z' -> {
                val start = builder.length
                builder.append(' ')
                builder.setSpan(
                    android.text.style.ImageSpan(strokeFifthGlyphDrawable(), android.text.style.ImageSpan.ALIGN_BASELINE),
                    start,
                    builder.length,
                    android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            '*' -> builder.append('＊')
            else -> builder.append(stroke)
        }
    }
    return builder
}

/** Same diagonal-then-horizontal shape as the "5" key's own icon, sized and colored to sit inline in strokePreview's text. */
private fun OpenLessImeService.strokeFifthGlyphDrawable(): android.graphics.drawable.Drawable {
    val sizePx = (16.5f * resources.displayMetrics.scaledDensity).toInt().coerceAtLeast(dp(14))
    val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = strokeEncodeAccentColor
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = sizePx * 0.09f
    }
    return object : android.graphics.drawable.Drawable() {
        override fun draw(canvas: Canvas) {
            // The path's ink only ever spanned y=[34.67, 68] of its
            // original 100-unit design space (a bare third of the box).
            // Rescaled + repositioned here so the ink fills the box with
            // a small, even margin top and bottom — matching how a
            // plain character glyph (e.g. the "丨" stroke's own) sits
            // within its line — instead of either that ~33%-tall island
            // or (an earlier attempt) flush against the bottom edge with
            // all the blank space pushed to the top.
            val inkTop = 34.67f
            val inkBottom = 68f
            val marginFraction = 0.12f
            val boxHeight = bounds.height().toFloat()
            val unit = (boxHeight * (1f - 2f * marginFraction)) / (inkBottom - inkTop)
            val topPixels = bounds.top + boxHeight * marginFraction
            val cx = bounds.left + bounds.width() / 2f
            val path = Path().apply {
                moveTo(cx + 1f * unit, topPixels)
                lineTo(cx - 14f * unit, topPixels + (inkBottom - inkTop) * unit)
                lineTo(cx + 16f * unit, topPixels + (inkBottom - inkTop) * unit)
            }
            canvas.drawPath(path, glyphPaint)
        }
        override fun setAlpha(alpha: Int) { glyphPaint.alpha = alpha }
        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { glyphPaint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java", ReplaceWith("PixelFormat.TRANSLUCENT", "android.graphics.PixelFormat"))
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }.apply { setBounds(0, 0, sizePx, sizePx) }
}
