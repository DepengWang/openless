package com.openless.app

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.openless.app.OpenLessImeService.Companion.SWIPE_UP_THRESHOLD_DP

/*
 * [LOCAL-ONLY] Key factory, split out of OpenLessImeService.kt unchanged:
 * keyboardKey() (every key's touch handling: tap, repeat, long press,
 * swipe-up symbol and its preview bubble), the key preview overlay host,
 * candidate items and the "more candidates" popup, and key haptics.
 * Extension functions on the service (like KeyAppearance.kt), so the panels'
 * calls stay as they were.
 */

/**
 * Wraps a panel root in a plain FrameLayout with a KeyPreviewOverlay as
 * its second (top-drawn) child, so every key preview bubble in that
 * panel renders above the whole keyboard — unclipped by the panel's own
 * clipChildren/candidate-row/mode-toggle bounds — without taking part in
 * its layout at all. The wrapper takes on the panel's own layoutParams
 * (every panel already sets its own fixed MATCH_PARENT x keyboardPanelHeightPx()) so
 * this changes nothing about the panel's measured size; the panel then
 * fills the wrapper exactly as it used to fill the IME window directly.
 */
internal fun OpenLessImeService.wrapWithKeyPreviewOverlay(content: View): View {
    val host = FrameLayout(this).apply {
        layoutParams = content.layoutParams ?: ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, keyboardPanelHeightPx())
        clipChildren = false
        clipToPadding = false
    }
    host.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    val overlay = KeyPreviewOverlay(this, darkPanel, palette)
    keyPreviewOverlay = overlay
    host.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    return host
}

/**
 * The selected/first candidate is marked by color+weight only (the same
 * red as the right-hand action rail's ←/↵/清除/123 keys, bold) — no
 * size, background, border or shadow change, so it can't shift
 * candidate width/spacing or row height. A real else branch (not just
 * skipping the isFirst==false case) matters once populateCandidateRow()
 * can reuse a view that used to be first-candidate for one that isn't.
 */
internal fun OpenLessImeService.styleCandidateFirstState(view: TextView, isFirst: Boolean) {
    if (isFirst) {
        // Same red as the action rail's own background
        // (Color.rgb(153, 26, 40)), brightened a touch for dark
        // theme only — same hue, just a bit lighter so it reads
        // more clearly against a dark panel; light theme keeps the
        // exact action-rail red.
        view.setTextColor(palette.accentText)
        view.setTypeface(view.typeface, android.graphics.Typeface.BOLD)
    } else {
        view.setTextColor(panelTextColor)
        view.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.NORMAL)
    }
}

/**
 * Plain-text candidate item — no independent keycap background, just the
 * label, matching a stroke candidate bar rather than a row of separate
 * buttons. Height always comes from the parent row (MATCH_PARENT) so it
 * can never itself grow the fixed 36dp candidate row.
 */
internal fun OpenLessImeService.candidateItemView(
    label: String,
    isFirst: Boolean,
    onLongPress: (() -> Unit)? = null,
    action: () -> Unit,
): TextView {
    return keyboardKey(label, 1f, action = action, longPressAction = onLongPress).apply {
        // Was 20f/dp(9); briefly tried 17f/dp(12) to fix a clipped-glyph
        // report on a Xiaomi MIUI device (that OEM's default system
        // font renders visibly wider per character than stock Android
        // at the same sp), but 20sp reads noticeably better across
        // devices — settled on keeping the original text size and
        // widening padding a bit instead (dp(9) -> dp(11)), which still
        // gives MIUI's wider glyphs a bit more breathing room without
        // shrinking the text everyone else sees.
        textSize = 20f
        setSingleLine(true)
        maxLines = 1
        background = null
        elevation = 0f
        translationZ = 0f
        // [LOCAL-ONLY] dp(7) (was dp(11)): ~14dp between candidates instead of ~22dp,
        // which spread English words and single characters too far apart.
        setPadding(dp(7), 0, dp(7), 0)
        styleCandidateFirstState(this, isFirst)
    }
}

/**
 * "Show more candidates" overlay — a PopupWindow anchored below the
 * candidate row, wrapping the current full candidate/association list
 * (whichever is showing) into a flow of rows. A PopupWindow floats over
 * the existing panel without resizing or displacing it, matching the
 * "must not push the keys below or change the keyboard height" rule.
 */
internal fun OpenLessImeService.showCandidateOverlay(anchor: View) {
    if (candidateOverlayEntries.isEmpty()) return
    var activePopup: android.widget.PopupWindow? = null
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(8), dp(8), dp(8), dp(8))
    }
    var currentRow: LinearLayout? = null
    var usedWidth = 0
    val maxRowWidth = resources.displayMetrics.widthPixels - dp(32)
    candidateOverlayEntries.forEach { (label, action) ->
        val itemWidth = dp((label.codePointCount(0, label.length) * 24 + 20).coerceAtLeast(52))
        if (currentRow == null || usedWidth + itemWidth > maxRowWidth) {
            currentRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            content.addView(currentRow)
            usedWidth = 0
        }
        currentRow?.addView(
            TextView(this).apply {
                text = label
                textSize = 21f
                setSingleLine(true)
                gravity = android.view.Gravity.CENTER
                setTextColor(panelTextColor)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                setOnClickListener {
                    action()
                    activePopup?.dismiss()
                }
            },
            LinearLayout.LayoutParams(itemWidth, dp(46)),
        )
        usedWidth += itemWidth
    }
    val scroll = android.widget.ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
    val card = LinearLayout(this).apply {
        addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        background = roundedButton(surfaceColor(Color.rgb(45, 45, 45), Color.rgb(238, 238, 241)), dp(8))
    }
    val popup = android.widget.PopupWindow(
        card,
        resources.displayMetrics.widthPixels,
        dp(150),
        true,
    )
    activePopup = popup
    popup.isOutsideTouchable = true
    popup.elevation = dp(8).toFloat()
    popup.showAsDropDown(anchor, -anchor.left, dp(2))
}

internal fun OpenLessImeService.keyboardKey(
    label: String,
    weight: Float,
    action: () -> Unit = {},
    repeatOnLongPress: Boolean = false,
    repeatAction: (() -> Unit)? = null,
    swipeUpAction: (() -> Unit)? = null,
    swipePreview: String? = null,
    // A single-shot delayed action, separate from
    // repeatOnLongPress/repeatAction — used by the voice/mic key, whose
    // long-press (switch to Voice mode) needs a longer fuse than the
    // system's fixed ~500ms long-click timeout so a swipe-up gesture
    // that pauses briefly before moving isn't preempted by it (see
    // ACTION_MOVE below, which cancels this the moment the swipe-up
    // threshold is crossed). setOnLongClickListener's timeout isn't
    // adjustable per-view, so this schedules/cancels its own Handler
    // callback instead of relying on it.
    longPressAction: (() -> Unit)? = null,
    longPressDelayMs: Long = 500L,
    microphoneIcon: Boolean = false,
    strokeIconCode: String? = null,
    graphicCode: String? = null,
    graphicActionCode: String? = null,
    // Rotates only the icon drawn inside StrokeActionView's canvas, not
    // the whole button (which would also rotate — and for a non-square
    // cell, distort — its background).
    graphicRotation: Float = 0f,
    // Only meaningful with graphicActionCode: StrokeActionView's icon
    // color. Left null for the always-dark-red action keys (white in
    // both themes, StrokeActionView's own default); the clipboard
    // panel's direction/undo icons — which sit on a normal or rose key,
    // not red — pass the theme-appropriate color explicitly.
    graphicIconColor: Int? = null,
    // [LOCAL-ONLY] Clipboard panel icon (ClipIconKeyView); a non-empty
    // label is drawn as small text under the icon.
    clipIconCode: String? = null,
    // Draws a thin horizontal divider between the two lines of a
    // two-line label (e.g. the clipboard panel's "History"/"Dict"
    // key, which does two unrelated things depending on tap vs.
    // long-press) — a plain '\n' alone read as one cramped label.
    midDivider: Boolean = false,
): TextView {
    val keyView = when {
        microphoneIcon -> MicrophoneKeyView(this, darkKeys, palette.iconMuted)
        strokeIconCode != null -> StrokeKeyView(this, strokeIconCode, darkKeys, palette.hint, regularNumber = palette.polish != null, onKeyColor = palette.iconOnKey)
        // [LOCAL-ONLY] Polish: 6–9 in the hint color, 通配/分词/繁/符号 at the 清除 size (17sp).
        graphicCode != null -> if (palette.polish != null) {
            StrokeGlyphView(this, graphicCode, darkKeys, palette.hint, 17f * resources.displayMetrics.scaledDensity)
        } else StrokeGlyphView(this, graphicCode, darkKeys, palette.iconOnKey?.let { palette.hint }, onKeyColor = palette.iconOnKey)
        clipIconCode != null -> ClipIconKeyView(this, clipIconCode, label.takeIf { it.isNotEmpty() }, graphicIconColor ?: palette.keyText, graphicRotation)
        graphicActionCode != null -> if (graphicIconColor != null) {
            StrokeActionView(this, graphicActionCode, graphicRotation, graphicIconColor)
        } else {
            StrokeActionView(this, graphicActionCode, graphicRotation, actionTextColor)
        }
        label == "←" || label == "↵" || label == "⌫" -> ActionSymbolView(this, label, darkKeys)
        label == "⇧" -> ShiftKeyView(this, latinPanel.shiftState, darkKeys, palette.iconOnKey, palette.iconMuted, actionTextColor).also { latinPanel.englishShiftKey = it }
        midDivider -> MidDividerTextView(this, keyTone(Color.rgb(100, 100, 100), Color.rgb(205, 205, 209)))
        else -> TextView(this)
    }
    return keyView.apply {
        text = if (strokeIconCode != null || graphicCode != null || graphicActionCode != null || clipIconCode != null || label == "⇧") {
            ""
        } else if ('\n' in label) {
            android.text.SpannableString(label).apply {
                setSpan(android.text.style.RelativeSizeSpan(0.55f), 0, 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                // [LOCAL-ONLY] Polish: a leading digit (stroke 7–9) in the hint color like 1–6.
                if (palette.polish != null && label[0].isDigit()) {
                    setSpan(android.text.style.ForegroundColorSpan(hintColor), 0, 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        } else label
        textSize = if (microphoneIcon) 10f else if (strokeIconCode != null) 1f else if (label == "Return") 17f else 22f
        gravity = if (microphoneIcon) android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL else android.view.Gravity.CENTER
        if (microphoneIcon) setPadding(0, dp(2), 0, 0)
        setTextColor(palette.keyText)
        background = roundedButton(palette.key, dp(5))
        // Keep the existing palette and geometry, but give each key a subtle raised surface.
        elevation = dp(skin.keyElevationDp).toFloat()
        translationZ = dp(skin.keyRestZDp).toFloat()
        if (polishPress) attachPolishPress(this)
        contentDescription = label.ifBlank { ui("空格", "Space") }
        // The key's swipe-up action and preview, read back by swipeSpecOf().
        tag = if (swipeUpAction != null && swipePreview != null) Pair(swipeUpAction, swipePreview) else null
        var suppressNextClick = false
        var downY = 0f
        var swipePreviewShown = false
        var swipeCancelled = false
        var trackedView: View = this
        @Suppress("UNCHECKED_CAST")
        fun swipeSpecOf(view: View): Pair<() -> Unit, String>? = view.tag as? Pair<() -> Unit, String>
        setOnClickListener {
            if (suppressNextClick) {
                suppressNextClick = false
            } else {
                action()
            }
        }
        // [LOCAL-ONLY] The editor session this press started in: a repeat or
        // long press that fires after the field changed, or after the panel
        // was rebuilt under the finger (no ACTION_CANCEL reaches a detached
        // view), stops instead of acting on the new field.
        var pressEpoch = sessionEpoch
        fun pressStillValid() = keyView.isAttachedToWindow && pressEpoch == sessionEpoch
        val repeatHandler = if (repeatOnLongPress && repeatAction != null) {
            Handler(Looper.getMainLooper())
        } else null
        val repeatRunnable = if (repeatHandler != null && repeatAction != null) {
            object : Runnable {
                override fun run() {
                    if (!pressStillValid()) return
                    repeatAction.invoke()
                    repeatHandler.postDelayed(this, keyRepeatIntervalMs())
                }
            }
        } else null
        if (repeatHandler != null && repeatRunnable != null && repeatAction != null) {
            setOnLongClickListener {
                repeatAction.invoke()
                repeatHandler.postDelayed(repeatRunnable, keyRepeatIntervalMs())
                true
            }
        }
        val longPressHandler = if (longPressAction != null) Handler(Looper.getMainLooper()) else null
        var longPressRunnable: Runnable? = null

        setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // An out-of-bounds swipe may not dispatch a click to clear this flag.
                    suppressNextClick = false
                    swipeCancelled = false
                    pressEpoch = sessionEpoch
                    downY = event.y
                    trackedView = view
                    // [LOCAL-ONLY] Polish keys sink at once (pressed state) instead of scaling.
                    if (polishPress) view.isPressed = true else view.animate()
                        .scaleX(0.97f)
                        .scaleY(0.97f)
                        .translationZ(dp(skin.keyPressZDp).toFloat())
                        .alpha(0.90f)
                        .setDuration(65L)
                        .start()
                    performKeyHaptic()
                    if (longPressHandler != null && longPressAction != null) {
                        val runnable = Runnable {
                            if (!pressStillValid()) return@Runnable
                            longPressAction.invoke()
                            suppressNextClick = true
                        }
                        longPressRunnable = runnable
                        longPressHandler.postDelayed(runnable, longPressDelayMs)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (swipeUpAction != null && swipePreview != null) {
                        if (!swipePreviewShown && downY - event.y >= dp(SWIPE_UP_THRESHOLD_DP)) {
                            // Armed only once the initial swipe-up
                            // actually clears the threshold, not on
                            // every key's plain DOWN (that would also
                            // swallow the panel-switch swipe that
                            // legitimately starts on top of a
                            // non-swiping key) — so dragging across the
                            // grid to retarget isn't stolen by
                            // SwipeModeContainer's own swipe intercept
                            // mid-gesture.
                            view.parent?.requestDisallowInterceptTouchEvent(true)
                            // Cancels the voice/mic key's own delayed
                            // longPressAction (switch to Voice mode) the
                            // moment a swipe-up is recognized — a no-op
                            // for every other key (longPressRunnable is
                            // only ever set when longPressAction != null).
                            longPressRunnable?.let { longPressHandler?.removeCallbacks(it) }
                            swipePreviewShown = true
                            swipeCancelled = false
                        } else if (swipePreviewShown && downY - event.y < dp(SWIPE_UP_THRESHOLD_DP) / 2) {
                            // [LOCAL-ONLY] Sliding back down cancels the swipe:
                            // the bubble goes, and lifting the finger types
                            // the key's own character instead.
                            swipePreviewShown = false
                            swipeCancelled = true
                            keyPreviewOverlay?.hide()
                        }
                        if (swipePreviewShown) {
                            // [LOCAL-ONLY] No sideways retarget: a swipe-up
                            // always commits the pressed key's own symbol.
                            val spec = swipeSpecOf(trackedView)
                            if (spec != null) {
                                // Pinned to the tracked key's own actual
                                // on-screen position, a fixed gap above
                                // it (see KeyPreviewOverlay.showSwipePreview()) —
                                // not to the finger's current height.
                                keyPreviewOverlay?.showSwipePreview(spec.second, trackedView)
                            }
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (event.actionMasked == MotionEvent.ACTION_UP && swipePreviewShown) {
                        swipeSpecOf(trackedView)?.first?.invoke()
                        suppressNextClick = true
                    } else if (event.actionMasked == MotionEvent.ACTION_UP && swipeCancelled && !view.isPressed) {
                        // The swipe took the finger off the key, so the
                        // view itself won't click on this UP; still pressed,
                        // it will, and must not click twice.
                        view.performClick()
                    }
                    longPressRunnable?.let { longPressHandler?.removeCallbacks(it) }
                    repeatHandler?.let { handler ->
                        repeatRunnable?.let { handler.removeCallbacks(it) }
                    }
                    if (swipePreviewShown) {
                        keyPreviewOverlay?.hide()
                        swipePreviewShown = false
                    }
                    if (!polishPress) view.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .translationZ(0f)
                        .alpha(1f)
                        .setDuration(90L)
                        .start()
                }
            }
            false
        }
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
            setMargins(dp(3), dp(3), dp(3), dp(3))
        }
    }
}

private fun OpenLessImeService.keyRepeatIntervalMs(): Long {
    return getSharedPreferences("openless_ime_ui", Context.MODE_PRIVATE)
        .getLong("key_haptic_repeat_interval_ms", 60L)
        .coerceIn(30L, 200L)
}

internal fun OpenLessImeService.performKeyHaptic() {
    val preferences = getSharedPreferences("openless_ime_ui", Context.MODE_PRIVATE)
    if (!preferences.getBoolean("key_haptic_enabled", true)) return
    val durationMs = preferences.getLong("key_haptic_duration_ms", 12L).coerceIn(1L, 500L)
    val amplitude = preferences.getInt("key_haptic_amplitude", 55).coerceIn(1, 255)
    runCatching {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amplitude))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(durationMs)
        }
    }.onFailure { error ->
        android.util.Log.w("OpenLessImeService", "key haptic failed durationMs=$durationMs amplitude=$amplitude", error)
    }
}

// Two short ticks instead of one — used for the mic button's swipe
// gestures (cancel-recording, arm raw mode) so they read as distinctly
// different from a plain key press's single tick. The gap between them
// reuses the same user-configurable repeat interval as key-repeat
// haptics, since that's already tuned to feel like separate pulses
// rather than one long buzz.
internal fun OpenLessImeService.performDoubleKeyHaptic() {
    performKeyHaptic()
    android.os.Handler(Looper.getMainLooper()).postDelayed({ performKeyHaptic() }, keyRepeatIntervalMs())
}
