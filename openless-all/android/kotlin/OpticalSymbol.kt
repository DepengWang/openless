package com.openless.app

import android.graphics.Rect
import android.util.TypedValue
import android.view.View
import android.widget.TextView

/**
 * [LOCAL-ONLY] Optical placement for symbol keys (Classic Cherry 2.0 dark,
 * DEV_SYNC 2026-12-11 P1a). A centred TextView centres a glyph's advance box,
 * not its ink, so full-width marks (。，、) sit off to one side and brackets
 * ride high or low. This measures the real ink with the view's own paint
 * (font fallback included) once per size and nudges the label:
 *
 * - every symbol: ink centred across the key, within a capped shift;
 * - brackets, slashes, bars ([VERTICAL_CENTRE]): ink also centred on the
 *   letters' cap line; other marks keep their vertical place (a full stop
 *   stays low, quotes stay high);
 * - ink wider than the key's safe width: the label shrinks to fit.
 *
 * When the TextView is the key itself (it draws the keycap and takes the
 * touch), only its content moves: horizontal by scroll, vertical by padding,
 * so the keycap and touch area stay put. A label inside a key moves by
 * translation.
 *
 * Only display changes: the key's text and what it commits stay the same.
 * Empty ink (a space, an unknown glyph) leaves the view as it was.
 */
internal object OpticalSymbol {
    private const val VERTICAL_CENTRE = "（）【】《》〈〉［］｛｝()[]{}<>「」/／\\＼|｜‖¦«»"

    fun isVerticallyCentred(label: String) = label.isNotEmpty() && label.all { it in VERTICAL_CENTRE }

    /**
     * @param baseTranslationY the label's own vertical placement before any
     *   correction, given the current text size (letter keys align on the cap
     *   line; plain keys pass null to keep the TextView's centring).
     * @param capCentreFromBaseline where the letters' cap centre sits relative
     *   to the baseline (negative = above); null = the view's vertical centre.
     */
    fun attach(
        view: TextView,
        label: String,
        sidePaddingPx: Int,
        maxShiftPx: Int,
        baseTranslationY: ((TextView) -> Float)? = null,
        isKeyItself: Boolean = baseTranslationY == null,
    ) {
        if (label.isBlank()) return
        val ink = Rect()
        var measuredFor = 0L
        fun place(v: View) {
            val tv = v as TextView
            val w = tv.width
            val h = tv.height
            if (w <= 0 || h <= 0) return
            val key = (w.toLong() shl 32) or h.toLong()
            if (key == measuredFor) return
            measuredFor = key
            val paint = tv.paint
            paint.getTextBounds(label, 0, label.length, ink)
            if (ink.isEmpty) return
            val safe = (w - 2 * sidePaddingPx).coerceAtLeast(1)
            if (ink.width() > safe) {
                tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, paint.textSize * safe / ink.width())
                paint.getTextBounds(label, 0, label.length, ink)
                if (ink.isEmpty) return
            }
            val advance = paint.measureText(label)
            val shiftX = (advance / 2f - ink.exactCenterX()).coerceIn(-maxShiftPx.toFloat(), maxShiftPx.toFloat())
            val baseY = baseTranslationY?.invoke(tv) ?: 0f
            val y = if (isVerticallyCentred(label)) {
                val fm = paint.fontMetrics
                val capTarget = if (baseTranslationY != null) {
                    val cap = Rect().also { paint.getTextBounds("H", 0, 1, it) }
                    -cap.height() / 2f
                } else {
                    // Plain key: aim the ink at the centre of the line box.
                    (fm.ascent + fm.descent) / 2f
                }
                val shiftY = (capTarget - ink.exactCenterY()).coerceIn(-maxShiftPx.toFloat(), maxShiftPx.toFloat())
                baseY + shiftY
            } else baseY
            if (isKeyItself) {
                tv.scrollX = -shiftX.toInt()
                val dy = y.toInt()
                // Centred gravity: padding on one side moves the text half as far.
                tv.setPadding(tv.paddingLeft, (2 * dy).coerceAtLeast(0), tv.paddingRight, (-2 * dy).coerceAtLeast(0))
            } else {
                tv.translationX = shiftX
                tv.translationY = y
            }
        }
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> place(v) }
    }
}
