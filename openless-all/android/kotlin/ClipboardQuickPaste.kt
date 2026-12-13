package com.openless.app

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference

/**
 * What a fresh copy offers for one-tap paste: the text itself, or just the
 * verification code when the copied text carries one. Pure, so it is unit
 * tested on the JVM.
 */
internal data class QuickPasteOffer(val payload: String, val preview: String, val isCode: Boolean) {
    companion object {
        const val MAX_LENGTH = 200
        private const val PREVIEW_LENGTH = 18
        private val WHOLE_CODE = Regex("\\d{4,8}")
        private val CODE_IN_TEXT = Regex("(?<!\\d)(\\d{4,8})(?!\\d)")
        private val CODE_CUES = listOf("验证码", "校验码", "动态码", "code", "otp")

        fun of(raw: String): QuickPasteOffer? {
            val text = raw.trim()
            if (text.isEmpty() || text.length > MAX_LENGTH) return null
            verificationCode(text)?.let { return QuickPasteOffer(it, it, isCode = true) }
            val preview = text.replace('\n', ' ')
            return QuickPasteOffer(text, if (preview.length > PREVIEW_LENGTH) preview.take(PREVIEW_LENGTH) + "…" else preview, isCode = false)
        }

        fun verificationCode(text: String): String? {
            if (WHOLE_CODE.matches(text)) return text
            if (CODE_CUES.none { text.contains(it, ignoreCase = true) }) return null
            return CODE_IN_TEXT.find(text)?.groupValues?.getOrNull(1)
        }
    }
}

/**
 * [LOCAL-ONLY, idea from mainline] After a copy, a "粘贴: …" pill sits on the
 * empty candidate row of the stroke and pinyin/English panels for
 * [OFFER_LIFETIME_MS]; one tap pastes it, ✕ drops it. Kept in memory only and
 * never shown in password fields.
 */
internal class ClipboardQuickPaste(private val service: OpenLessImeService) {
    private var offer: QuickPasteOffer? = null
    private var expiresAtMs = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val expire = Runnable { dismiss() }
    private val chips = ArrayList<Chip>()

    private class Chip(val view: WeakReference<View>, val label: TextView, val rowIsEmpty: () -> Boolean)

    /** A new primary clip. */
    fun offer(text: String) {
        val next = QuickPasteOffer.of(text) ?: return
        offer = next
        expiresAtMs = SystemClock.elapsedRealtime() + OFFER_LIFETIME_MS
        handler.removeCallbacks(expire)
        handler.postDelayed(expire, OFFER_LIFETIME_MS)
        refresh()
    }

    fun dismiss() {
        offer = null
        handler.removeCallbacks(expire)
        refresh()
    }

    private fun paste() = with(service) {
        val payload = offer?.payload ?: return@with
        if (currentInputConnection?.commitText(payload, 1) == true) {
            performKeyHaptic()
            dismiss()
        }
    }

    private fun showing(): QuickPasteOffer? {
        val current = offer ?: return null
        if (SystemClock.elapsedRealtime() > expiresAtMs) return null
        if (ImeLearningPolicy.isPassword(service.currentInputEditorInfo?.inputType ?: 0)) return null
        return current
    }

    /** Shows or hides every pill on screen; also call when a field starts. */
    fun refresh() {
        chips.removeAll { it.view.get() == null }
        chips.forEach(::update)
    }

    private fun update(chip: Chip) {
        val view = chip.view.get() ?: return
        val current = showing()
        val visible = current != null && chip.rowIsEmpty()
        if (current != null) {
            val text = if (current.isCode) service.ui("验证码: ${current.preview}", "Code: ${current.preview}")
            else service.ui("粘贴: ${current.preview}", "Paste: ${current.preview}")
            if (chip.label.text.toString() != text) {
                chip.label.text = text
                chip.label.contentDescription = text
            }
        }
        val wanted = if (visible) View.VISIBLE else View.GONE
        if (view.visibility != wanted) view.visibility = wanted
    }

    /**
     * Puts [scroll] (a candidate row's scroller) in a frame with the pill on
     * top at its start; the pill only shows while [rowIsEmpty]. Returns the
     * frame to add in the scroller's place.
     */
    fun wrapCandidateRow(scroll: View, rowIsEmpty: () -> Boolean): View = with(service) {
        val frame = FrameLayout(this)
        frame.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(4), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(15).toFloat()
                setColor(functionKeyColor)
            }
            visibility = View.GONE
        }
        val label = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(240)
            setTextColor(strokeEncodeAccentColor)
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
            setOnClickListener { paste() }
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 12f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(hintColor)
            setPadding(dp(10), 0, dp(8), 0)
            contentDescription = ui("关闭快捷粘贴", "Dismiss paste suggestion")
            setOnClickListener { dismiss() }
        }
        pill.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pill.addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(pill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30), Gravity.START or Gravity.CENTER_VERTICAL).apply {
            marginStart = dp(8)
        })
        val chip = Chip(WeakReference(pill), label, rowIsEmpty)
        chips.removeAll { it.view.get() == null }
        chips.add(chip)
        // Candidates come and go on every keystroke; re-check whenever the row
        // is laid out again instead of hooking every place that fills it. A
        // listener on the frame itself goes away with the frame.
        frame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> frame.post { update(chip) } }
        update(chip)
        frame
    }

    fun shutdown() {
        handler.removeCallbacks(expire)
        chips.clear()
    }

    companion object {
        const val OFFER_LIFETIME_MS = 120_000L
    }
}
