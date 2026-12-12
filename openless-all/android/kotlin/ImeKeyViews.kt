package com.openless.app

import com.openless.app.OpenLessImeService.Companion.excludeFromSystemGestures
import com.openless.app.OpenLessImeService.Companion.panelHeightPx
import com.openless.app.OpenLessImeService.InputMode
import com.openless.app.OpenLessImeService.ShiftState
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/*
 * [LOCAL-ONLY] Custom key and control views of the keyboard panels, moved out of
 * OpenLessImeService unchanged.
 */

/**
 * [LOCAL-ONLY] Key rows (direct children, each a horizontal LinearLayout
 * of keys) with gap-free hit-testing: when a finger goes down, its
 * position is read [touchOffsetYPx] higher, and if that point is not on a
 * key it is moved onto the nearest key. Only the new pointer's coordinates
 * change before normal dispatch, so multi-touch splitting (two-thumb
 * rollover typing) keeps working and every key's own touch handling is
 * untouched. Plain `View` children are spacers and never targets.
 */
internal class NearestKeyGrid(
    context: android.content.Context,
    private val topRowOffsetPx: Int,
    private val touchOffsetYPx: Int,
    private val bottomRowOffsetPx: Int,
) : LinearLayout(context) {
    private val rect = android.graphics.Rect()

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_POINTER_DOWN) {
            return super.dispatchTouchEvent(ev)
        }
        val index = ev.actionIndex
        val target = nearestPoint(ev.getX(index), ev.getY(index) - offsetFor(ev.getY(index)))
            ?: return super.dispatchTouchEvent(ev)
        val count = ev.pointerCount
        val properties = Array(count) { MotionEvent.PointerProperties().also { p -> ev.getPointerProperties(it, p) } }
        val coords = Array(count) { MotionEvent.PointerCoords().also { c -> ev.getPointerCoords(it, c) } }
        coords[index].x = target.first
        coords[index].y = target.second
        val adjusted = MotionEvent.obtain(
            ev.downTime, ev.eventTime, ev.action, count, properties, coords,
            ev.metaState, ev.buttonState, ev.xPrecision, ev.yPrecision,
            ev.deviceId, ev.edgeFlags, ev.source, ev.flags,
        )
        return try { super.dispatchTouchEvent(adjusted) } finally { adjusted.recycle() }
    }

    /** Upward correction for a touch at [y]: depends on which row it's in. */
    private fun offsetFor(y: Float): Int {
        val rows = (0 until childCount).map { getChildAt(it) }.filter { it is ViewGroup && it.visibility == View.VISIBLE }
        if (rows.size < 2) return touchOffsetYPx
        return when {
            y < rows.first().bottom -> topRowOffsetPx
            y >= rows.last().top -> bottomRowOffsetPx
            else -> touchOffsetYPx
        }
    }

    /** The point (in this view's coordinates) to dispatch for a touch at [x],[y]: inside the nearest key. */
    private fun nearestPoint(x: Float, y: Float): Pair<Float, Float>? {
        var best: Pair<Float, Float>? = null
        var bestDistance = Float.MAX_VALUE
        for (r in 0 until childCount) {
            val row = getChildAt(r) as? ViewGroup ?: continue
            if (row.visibility != View.VISIBLE) continue
            for (k in 0 until row.childCount) {
                val key = row.getChildAt(k)
                if (key.javaClass == View::class.java || key.visibility != View.VISIBLE || key.width == 0) continue
                rect.set(key.left, key.top, key.right, key.bottom)
                rect.offset(row.left - scrollX, row.top - scrollY)
                // Clamp into the key, 1px inside its edges so the hit test can't miss it.
                val cx = x.coerceIn(rect.left + 1f, rect.right - 1f)
                val cy = y.coerceIn(rect.top + 1f, rect.bottom - 1f)
                val dx = cx - x
                val dy = cy - y
                val distance = dx * dx + dy * dy
                if (distance < bestDistance) {
                    bestDistance = distance
                    best = cx to cy
                }
            }
        }
        return best
    }
}

/**
 * A vertical stack of keys that also recognizes a whole-column swipe:
 * once a drag exceeds touch slop, this claims the gesture from whichever
 * child key the drag started on (via onInterceptTouchEvent) so a single
 * swipe anywhere in the column advances exactly one group, rather than
 * being absorbed as a press/drag on one key.
 */
internal class SwipeRail(
    context: android.content.Context,
    private val onSwipe: (Int) -> Unit,
) : LinearLayout(context) {
    private var startY = 0f
    private var intercepting = false
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop

    init {
        excludeFromSystemGestures(this)
    }

    override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean {
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                startY = ev.y
                intercepting = false
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (!intercepting && kotlin.math.abs(ev.y - startY) > touchSlop) {
                    intercepting = true
                    // Stop the outer SwipeModeContainer (or any other
                    // ancestor) from also trying to claim this gesture
                    // once we've committed to handling it as a vertical
                    // drag — otherwise a still-moving finger can flip
                    // back and forth between the two interceptors.
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
        }
        return intercepting
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_UP ||
            event.actionMasked == android.view.MotionEvent.ACTION_CANCEL
        ) {
            val dy = startY - event.y
            // Swiping up (finger moves toward the top, dy > 0) advances to
            // the next group; swiping down goes back to the previous one.
            // Posted rather than called inline: onSwipe rebuilds the whole
            // input view, and doing that synchronously while this touch
            // gesture is still unwinding through the view we're about to
            // replace is what caused the panel to visibly flicker
            // closed/open under the finger.
            if (kotlin.math.abs(dy) > touchSlop) post { onSwipe(if (dy > 0) 1 else -1) }
            intercepting = false
        }
        return true
    }
}

/**
 * Horizontal swipe-to-switch-mode, applied to every panel's root
 * container: a left/right drag anywhere that isn't already claimed by a
 * vertical gesture (like SwipeRail) steps the input mode toward
 * Voice/English, matching the toggle switch's order. A downward drag
 * anywhere on the panel dismisses the keyboard entirely, same as any
 * other IME's own hide gesture.
 */
internal class SwipeModeContainer(
    context: android.content.Context,
    // Fraction of the container's width, measured from the left edge,
    // where a downward drag never triggers dismiss — the stroke panel's
    // punctuation rail lives there and owns vertical drags itself
    // (cycling punctuation groups). Without this, a clean vertical drag
    // starting on the rail was won by this container's own intercept
    // check on the very same touch-move event, before the rail (a
    // descendant, checked only after this ancestor) ever got a chance
    // to call requestDisallowInterceptTouchEvent — so its own "stop the
    // outer container" call never ran in time. Excluding the zone by
    // touch-down position sidesteps that dispatch-order race entirely.
    private val verticalDismissExclusionRatio: Float = 0f,
    // Off for the clipboard history sub-panel: its rows use left/right
    // swipes themselves (favorite / add correction rule), and trying to
    // exclude just their region would hit the exact same dispatch-order
    // race noted above for the punctuation rail — simplest to just not
    // compete for horizontal drags at all inside that sub-panel.
    private val horizontalSwipeEnabled: Boolean = true,
    // Checked once, at the moment a drag first looks vertical enough to
    // possibly claim (see onInterceptTouchEvent's ACTION_MOVE branch) —
    // returning false there lets the gesture fall through to a nested
    // scrollable child instead (e.g. the clipboard history list), so a
    // downward drag only dismisses the keyboard once that child is
    // already scrolled to its own top, the same "pull past the top to
    // dismiss" convention most scrollable sheets use. Defaults to
    // "always allowed" for every panel that has no such nested scroll.
    private val verticalDismissAllowed: () -> Boolean = { true },
    private val onSwipe: (Int) -> Unit,
) : LinearLayout(context) {
    private var startX = 0f
    private var startY = 0f
    private var interceptingHorizontal = false
    private var interceptingVertical = false
    private var verticalDismissBlockedForGesture = false
    private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private val dismissThreshold = (120 * resources.displayMetrics.density).toInt()
    // Committing an actual mode switch needs a much bigger, deliberate
    // drag than the touchSlop-based early claim above (which only
    // exists so a vertical scroll elsewhere doesn't get mistaken for a
    // mode swipe partway through) — a fraction of the panel's own width
    // rather than a fixed dp figure, so the required drag scales with
    // the device instead of feeling different on a small vs. large
    // screen. Computed against `width` at commit time (onTouchEvent),
    // not here at construction, since the view isn't laid out yet.
    private val commitThresholdFraction = 1f / 3f

    init {
        excludeFromSystemGestures(this)
    }

    // InputMethodService.setInputView() re-wraps whatever view we return
    // in its OWN FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
    // discarding the fixed-height LayoutParams every panel builder sets
    // on its root — confirmed via a live device: the attached root's
    // own layoutParams.height read back as WRAP_CONTENT (-2), not the
    // configured height we set. Under a generous (near-fullscreen)
    // WRAP_CONTENT/AT_MOST measure spec from the system, any 0dp/weight=1
    // flexible child (the spacer used by several panels) happily expands
    // to fill that huge bound instead of the real configured height.
    // Forcing an EXACTLY height spec here — regardless of what the parent
    // asks for — makes every panel's height genuinely fixed instead of
    // accidental.
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val fixedHeight = panelHeightPx(context)
        val exactHeightSpec = android.view.View.MeasureSpec.makeMeasureSpec(fixedHeight, android.view.View.MeasureSpec.EXACTLY)
        super.onMeasure(widthMeasureSpec, exactHeightSpec)
    }

    override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean {
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                startX = ev.x
                startY = ev.y
                interceptingHorizontal = false
                interceptingVertical = false
                verticalDismissBlockedForGesture = verticalDismissExclusionRatio > 0f &&
                    ev.x < width * verticalDismissExclusionRatio
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dx = ev.x - startX
                val dy = ev.y - startY
                // Require a clearly horizontal drag so this never steals a
                // vertical gesture meant for a nested SwipeRail.
                if (horizontalSwipeEnabled && !interceptingHorizontal && !interceptingVertical &&
                    kotlin.math.abs(dx) > touchSlop && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f
                ) {
                    interceptingHorizontal = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                // A downward drag anywhere not already claimed by a
                // nested vertical gesture (the candidate scroll) or
                // excluded by touch-down position (the punctuation rail)
                // dismisses the keyboard — unless verticalDismissAllowed()
                // says a nested scrollable child still has room to
                // scroll up first (the clipboard history list).
                if (!interceptingHorizontal && !interceptingVertical && !verticalDismissBlockedForGesture &&
                    dy > touchSlop && dy > kotlin.math.abs(dx) * 1.5f && verticalDismissAllowed()
                ) {
                    interceptingVertical = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
        }
        return interceptingHorizontal || interceptingVertical
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_UP ||
            event.actionMasked == android.view.MotionEvent.ACTION_CANCEL
        ) {
            val dx = event.x - startX
            val dy = event.y - startY
            if (interceptingVertical && dy > dismissThreshold) {
                post { (context as? OpenLessImeService)?.hideKeyboardPanel() }
            } else if (kotlin.math.abs(dx) > width * commitThresholdFraction) {
                // Swiping left (finger moves toward the start, dx < 0)
                // steps toward Voice; swiping right steps toward
                // English. (This is inverted from the raw dx sign — on-
                // device testing showed dx < 0 landing on English, so
                // the mapping below matches what actually happens rather
                // than the "obvious" sign.)
                // Posted for the same reason as SwipeRail: avoid
                // rebuilding the input view synchronously mid-gesture.
                post { onSwipe(if (dx < 0) 1 else -1) }
            }
            interceptingHorizontal = false
            interceptingVertical = false
        }
        return true
    }
}

internal class ModeToggle(
    context: android.content.Context,
    private val selectedMode: InputMode,
    private val darkTheme: Boolean,
    palette: ImePalette,
    private val onModeSelected: (InputMode) -> Unit,
) : View(context) {
    // Instance properties, not companion constants — this view is
    // rebuilt on every panel refresh, so a live theme switch just means
    // a fresh instance with the other branch's colors.
    // [LOCAL-ONLY] Track, pill and icon colors may come from the skin; the capsule itself never changes.
    private val trackColor = palette.toolbarTrack ?: if (darkTheme) Color.rgb(28, 28, 28) else Color.rgb(222, 222, 226)
    // Weakened from a fully-opaque line to a near-invisible one — the
    // floating selected pill below is meant to be the only thing the
    // user reads as "current mode", not these dividers, but the layout
    // math that positions the four icons/labels still uses the same
    // segmentWidth split, so the dividers stay (very faintly) for
    // continuity rather than being deleted outright.
    private val dividerColor = run {
        val base = if (darkTheme) Color.rgb(58, 58, 58) else Color.rgb(200, 200, 204)
        Color.argb(28, Color.red(base), Color.green(base), Color.blue(base))
    }
    // Same surface color as every ordinary key's own background
    // (roundedButton(tone(Color.rgb(52, 52, 54), Color.WHITE), ...) —
    // see buildEnglishCharKey()/keyboardKey()) — reusing it here ties
    // the selected pill into the keyboard's existing "raised key"
    // visual language instead of introducing a new floating-pill color.
    // [LOCAL-ONLY] From the skin, so the pill matches that skin's key face.
    private val selectedPillColor = palette.toolbarSelected ?: palette.key
    private val iconColor = palette.panelText ?: if (darkTheme) Color.rgb(240, 240, 240) else Color.rgb(50, 50, 54)
    // Unselected icons/labels dim slightly (not a color or hue change)
    // so the fully-opaque selected one reads as the one thing actively
    // "on" — a light touch, not the kind of visible recolor the spec
    // asks not to introduce.
    private val dimmedIconColor = Color.argb(178, Color.red(iconColor), Color.green(iconColor), Color.blue(iconColor))
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    // Labels are drawn at a size derived from the view height, not the
    // system text size, so they never shift with font scale or UI language.
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor
        typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
    }
    private val textBounds = android.graphics.Rect()
    private val chevronPath = Path()

    // Continuous [0, modes.size - 1] position of the selected pill, in
    // segment units — settles on the selected index, but slides through
    // fractional values mid-animation. This view is a fresh instance on
    // every panel rebuild (see the class doc above), so a real mode
    // switch is detected by comparing against lastRenderedMode (a
    // companion field, surviving across those rebuilds) rather than any
    // state this instance could hold itself; an unrelated rebuild that
    // leaves the mode unchanged just settles here with no animation.
    private var indicatorPosition: Float
    private var indicatorAnimator: android.animation.ValueAnimator? = null

    init {
        val modes = InputMode.entries
        val targetIndex = modes.indexOf(selectedMode).coerceAtLeast(0).toFloat()
        val previousMode = lastRenderedMode
        if (previousMode != null && previousMode != selectedMode) {
            val startIndex = modes.indexOf(previousMode).coerceAtLeast(0).toFloat()
            indicatorPosition = startIndex
            indicatorAnimator = android.animation.ValueAnimator.ofFloat(startIndex, targetIndex).apply {
                duration = 180L
                interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener {
                    indicatorPosition = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            indicatorPosition = targetIndex
        }
        lastRenderedMode = selectedMode
    }

    override fun onDetachedFromWindow() {
        indicatorAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    // Every proportion below is measured off the reference toggle design
    // and expressed in units of the pill height `h`.
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val modes = InputMode.entries
        val h = height.toFloat()
        val w = width.toFloat()
        val segmentWidth = w / modes.size
        val centerY = h / 2f

        paint.style = Paint.Style.FILL
        paint.color = trackColor
        canvas.drawRoundRect(0f, 0f, w, h, h / 2f, h / 2f, paint)

        paint.color = dividerColor
        paint.strokeWidth = h * 0.012f
        for (i in 1 until modes.size) {
            val x = segmentWidth * i
            canvas.drawLine(x, h * 0.2f, x, h * 0.8f, paint)
        }

        // Floating rounded pill instead of the old sharp, edge-to-edge
        // highlight: inset on every side so it reads as its own raised
        // surface hovering over the track rather than a panel-colored
        // cutout flush with the track's shape. Insets alone keep it
        // well inside the track's rounded corners even at the first/
        // last segment, so no extra clip path is needed the way the
        // sharp-cornered version required one.
        // Proportional again, not fixed dp — carries forward the exact
        // ratio the last explicit dp spec settled on (5dp inset / 38dp
        // track height, 53dp pill / 60dp segment width at the 240dp
        // outer track width in use then), so the pill keeps this same
        // look if the outer track's own width/height are ever tuned
        // again, instead of needing a matching manual dp recompute.
        val pillInsetV = h * (5f / 38f)
        val pillWidth = segmentWidth * (53f / 60f)
        val pillCenterX = segmentWidth * (indicatorPosition + 0.5f)
        val pillLeft = pillCenterX - pillWidth / 2f
        val pillRight = pillCenterX + pillWidth / 2f
        val pillTop = pillInsetV
        val pillBottom = h - pillInsetV
        paint.color = selectedPillColor
        canvas.drawRoundRect(pillLeft, pillTop, pillRight, pillBottom, (pillBottom - pillTop) / 2f, (pillBottom - pillTop) / 2f, paint)

        val selectedIndex = modes.indexOf(selectedMode).coerceAtLeast(0)
        fun colorFor(index: Int) = if (index == selectedIndex) iconColor else dimmedIconColor

        paint.color = colorFor(0)
        drawWaveform(canvas, segmentWidth * 0.5f, centerY, h)
        textPaint.color = colorFor(1)
        drawLabel(canvas, "笔画", segmentWidth * 1.5f, centerY, h * 0.38f, extraBold = true)
        paint.color = colorFor(2)
        drawCursorBrackets(canvas, segmentWidth * 2.5f, centerY, h)
        textPaint.color = colorFor(3)
        drawLabel(canvas, "EN", segmentWidth * 3.5f, centerY, h * 0.28f)
    }

    /** Five bars — short, mid, tall, mid, short. */
    private fun drawWaveform(canvas: Canvas, centerX: Float, centerY: Float, h: Float) {
        paint.strokeWidth = h * 0.033f
        val spacing = h * 0.11f
        floatArrayOf(0.078f, 0.153f, 0.225f, 0.153f, 0.078f).forEachIndexed { index, half ->
            val x = centerX + (index - 2) * spacing
            canvas.drawLine(x, centerY - h * half, x, centerY + h * half, paint)
        }
    }

    /** "<I>": a bold capital-I beam (with top/bottom serifs) flanked by chevrons nearly as tall as it. */
    private fun drawCursorBrackets(canvas: Canvas, centerX: Float, centerY: Float, h: Float) {
        // Overall extent (openX/tipX/halfH below) is unchanged from the
        // plain-bar version, so the icon's total width/height stays put
        // even though the center beam is now a thicker "I" with serifs.
        val barHalfH = h * 0.16f
        val serifHalfW = h * 0.05f
        paint.strokeWidth = h * 0.045f
        canvas.drawLine(centerX, centerY - barHalfH, centerX, centerY + barHalfH, paint)
        canvas.drawLine(centerX - serifHalfW, centerY - barHalfH, centerX + serifHalfW, centerY - barHalfH, paint)
        canvas.drawLine(centerX - serifHalfW, centerY + barHalfH, centerX + serifHalfW, centerY + barHalfH, paint)

        paint.strokeWidth = h * 0.03f
        val openX = h * 0.14f
        val tipX = h * 0.289f
        val halfH = h * 0.143f
        paint.style = Paint.Style.STROKE
        chevronPath.reset()
        chevronPath.moveTo(centerX - openX, centerY - halfH)
        chevronPath.lineTo(centerX - tipX, centerY)
        chevronPath.lineTo(centerX - openX, centerY + halfH)
        chevronPath.moveTo(centerX + openX, centerY - halfH)
        chevronPath.lineTo(centerX + tipX, centerY)
        chevronPath.lineTo(centerX + openX, centerY + halfH)
        canvas.drawPath(chevronPath, paint)
        paint.style = Paint.Style.FILL
    }

    /** Bold label scaled so its actual ink height (not the font's line height) equals [inkHeight]. */
    private fun drawLabel(canvas: Canvas, label: String, centerX: Float, centerY: Float, inkHeight: Float, extraBold: Boolean = false) {
        textPaint.isFakeBoldText = extraBold
        textPaint.textSize = 100f
        textPaint.getTextBounds(label, 0, label.length, textBounds)
        textPaint.textSize = 100f * inkHeight / textBounds.height().coerceAtLeast(1)
        textPaint.getTextBounds(label, 0, label.length, textBounds)
        canvas.drawText(label, centerX - textBounds.exactCenterX(), centerY - textBounds.exactCenterY(), textPaint)
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.action == android.view.MotionEvent.ACTION_UP) {
            val modes = InputMode.entries
            val index = (event.x / (width / modes.size.toFloat())).toInt().coerceIn(0, modes.lastIndex)
            onModeSelected(modes[index])
        }
        return true
    }

    private companion object {
        // Survives across this view's per-rebuild instances (see the
        // class doc above) so a fresh instance can tell "the mode
        // actually changed since last drawn" from "this rebuild is for
        // some unrelated reason" and only animate the former.
        @Volatile
        private var lastRenderedMode: InputMode? = null
    }
}

/** Central stroke keys use a canvas glyph so their proportions do not depend on a font. */
internal class StrokeGlyphView(
    context: android.content.Context,
    private val glyphCode: String,
    darkTheme: Boolean,
    /** [LOCAL-ONLY] The skin's hint color for the 6–9 digits; null = the built-in grey. */
    hintColor: Int? = null,
    /** [LOCAL-ONLY] Fixed size (px) for the Chinese labels, to match the panel's text keys; null = scaled to the key. */
    private val labelTextPx: Float? = null,
    /** [LOCAL-ONLY] The skin's icon color on keys; null = the built-in grey. */
    onKeyColor: Int? = null,
) : TextView(context) {
    private val iconColor = onKeyColor ?: if (darkTheme) Color.rgb(232, 232, 232) else Color.rgb(40, 40, 44)
    private val mutedColor = hintColor ?: if (darkTheme) Color.rgb(155, 155, 155) else Color.rgb(130, 130, 135)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
    }

    override fun onDraw(canvas: Canvas) {
        val unit = minOf(width, height).coerceAtLeast(1) / 100f
        val x = width / 2f
        paint.style = Paint.Style.FILL
        paint.textSize = 19f * unit
        val text = when (glyphCode) {
            "*" -> "通配"
            " " -> "分词"
            ":" -> ":"
            ";" -> ";"
            "symbols" -> "符号"
            "script" -> "繁"
            else -> glyphCode
        }
        val top = when (glyphCode) {
            "*" -> "6"
            " " -> "7"
            ":" -> "8"
            ";" -> "9"
            else -> ""
        }
        if (top.isNotEmpty()) {
            paint.color = mutedColor
            paint.textSize = 20f * unit
            // Matches the "0" key's TextView-rendered top-gravity number, which
            // sits lower than this baseline-based canvas position implied.
            canvas.drawText(top, x, 32f * unit, paint)
            paint.color = iconColor
        }
        val chineseLabel = text in listOf("符号", "通配", "分词", "繁")
        paint.textSize = if (chineseLabel) labelTextPx ?: (33f * unit) else 27f * unit
        canvas.drawText(text, x, if (top.isEmpty()) 61f * unit else 76f * unit, paint)
    }
}

/**
 * [LOCAL-ONLY] Line icon for the clipboard panel, with an optional small
 * label under it. Drawn on a fixed [iconSizeDp] box in [color]; the key
 * face itself (if any) comes from the skin via the view's background.
 */
internal class ClipIconKeyView(
    context: android.content.Context,
    private val code: String,
    private val label: String?,
    private val color: Int,
    private val rotation: Float = 0f,
    private val iconSizeDp: Float = 22f,
    /** [LOCAL-ONLY] Icon color while pressed; null = unchanged. */
    private val pressedColor: Int? = null,
) : TextView(context) {
    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@ClipIconKeyView.color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@ClipIconKeyView.color
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = this@ClipIconKeyView.color
        textAlign = Paint.Align.CENTER
        textSize = 13f * resources.displayMetrics.scaledDensity
    }
    private val rect = android.graphics.RectF()

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        if (pressedColor != null) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (pressedColor != null) {
            val c = if (isPressed) pressedColor else color
            line.color = c; fill.color = c; labelPaint.color = c
        }
        val size = iconSizeDp * density
        val gap = 3f * density
        val labelHeight = if (label != null) labelPaint.descent() - labelPaint.ascent() else 0f
        val total = size + if (label != null) gap + labelHeight else 0f
        val top = (height - total) / 2f
        val cx = width / 2f
        val cy = top + size / 2f
        drawIcon(canvas, cx, cy, size / 2f)
        if (label != null) canvas.drawText(label, cx, top + size + gap - labelPaint.ascent(), labelPaint)
    }

    /** Icon in a unit box: coordinates are multiples of [h] around (cx, cy). */
    private fun drawIcon(canvas: Canvas, cx: Float, cy: Float, h: Float) {
        line.strokeWidth = 0.17f * h
        fun x(v: Float) = cx + v * h
        fun y(v: Float) = cy + v * h
        fun box(l: Float, t: Float, r: Float, b: Float, radius: Float = 0.15f) {
            rect.set(x(l), y(t), x(r), y(b))
            canvas.drawRoundRect(rect, radius * h, radius * h, line)
        }
        fun path(vararg points: Float) {
            val p = Path()
            p.moveTo(x(points[0]), y(points[1]))
            var i = 2
            while (i < points.size) { p.lineTo(x(points[i]), y(points[i + 1])); i += 2 }
            canvas.drawPath(p, line)
        }
        canvas.save()
        if (rotation != 0f) canvas.rotate(rotation, cx, cy)
        when (code) {
            "backspace" -> drawEditKeyIcon(canvas, "⌫", cx, cy, line, density)
            // Arrow with a shaft (like the keyboard's ← key), pointing up; rotated per key.
            "dir" -> { path(0f, 0.7f, 0f, -0.7f); path(-0.45f, -0.25f, 0f, -0.7f, 0.45f, -0.25f) }
            "pencil" -> {
                canvas.rotate(45f, cx, cy)
                box(-0.2f, -0.95f, 0.2f, 0.45f, 0.05f)
                path(-0.2f, 0.45f, 0f, 0.85f, 0.2f, 0.45f)
            }
            "pin" -> {
                canvas.rotate(45f, cx, cy)
                box(-0.3f, -0.85f, 0.3f, -0.2f, 0.08f)
                path(-0.6f, -0.2f, 0.6f, -0.2f); path(0f, -0.2f, 0f, 0.85f)
            }
            "link" -> {
                canvas.rotate(-45f, cx, cy)
                box(-0.95f, -0.32f, 0.12f, 0.32f, 0.32f)
                box(-0.12f, -0.32f, 0.95f, 0.32f, 0.32f)
            }
            "doc" -> {
                box(-0.6f, -0.8f, 0.6f, 0.8f)
                path(-0.3f, -0.3f, 0.3f, -0.3f); path(-0.3f, 0.05f, 0.3f, 0.05f); path(-0.3f, 0.4f, 0.1f, 0.4f)
            }
            "clock" -> {
                canvas.drawCircle(cx, cy, 0.8f * h, line)
                path(0f, -0.45f, 0f, 0f, 0.35f, 0.2f)
            }
            "star" -> {
                val p = Path()
                for (k in 0 until 10) {
                    val r = if (k % 2 == 0) 0.9f else 0.4f
                    val a = Math.toRadians(-90.0 + k * 36.0)
                    val px = x(r * Math.cos(a).toFloat()); val py = y(r * Math.sin(a).toFloat() + 0.08f)
                    if (k == 0) p.moveTo(px, py) else p.lineTo(px, py)
                }
                p.close()
                canvas.drawPath(p, line)
            }
            "dots-v", "dots-h" -> listOf(-0.6f, 0f, 0.6f).forEach { d ->
                if (code == "dots-v") canvas.drawCircle(cx, y(d), 0.13f * h, fill)
                else canvas.drawCircle(x(d), cy, 0.13f * h, fill)
            }
        }
        canvas.restore()
    }
}

/**
 * Red actions are also custom-drawn to keep the reference glyph geometry
 * stable. Takes an explicit icon color rather than a theme flag: this
 * view is reused both on the always-dark-red action keys (icon always
 * white, in both themes) and, undecorated, on the clipboard panel's
 * normal/highlighted keys (icon needs to flip with the theme there).
 */
internal class StrokeActionView(
    context: android.content.Context,
    private val actionCode: String,
    private val iconRotation: Float = 0f,
    private val iconColor: Int = Color.WHITE,
) : TextView(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor
        style = Paint.Style.STROKE
        strokeWidth = 5.2f
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        val u = minOf(width, height).coerceAtLeast(1) / 100f
        val cx = width / 2f
        val cy = height / 2f
        paint.strokeWidth = 5.2f * u
        when (actionCode) {
            "chevron-down" -> {
                // [LOCAL-ONLY] Lighter "more candidates" mark: an open chevron
                // about half a candidate glyph wide, on the row's centre line.
                val d = resources.displayMetrics.density
                val half = 5f * d
                val path = Path().apply {
                    moveTo(cx - half, cy - half / 2f)
                    lineTo(cx, cy + half / 2f)
                    lineTo(cx + half, cy - half / 2f)
                }
                val old = paint.strokeWidth
                paint.strokeWidth = 1.8f * d
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeJoin = Paint.Join.ROUND
                canvas.drawPath(path, paint)
                paint.strokeWidth = old
                paint.strokeCap = Paint.Cap.SQUARE
                paint.strokeJoin = Paint.Join.MITER
            }
            "triangle-down" -> {
                // Fixed absolute size, independent of this button's own
                // (roughly 28x36dp, non-square) cell — about the same
                // visual footprint as a single candidate glyph
                // (candidateItemView's 20sp text), not scaled to the
                // fixed-100-unit icon canvas the other cases share.
                val triangleSize = 16f * resources.displayMetrics.density
                val topY = cy - triangleSize / 2f
                val path = Path().apply {
                    moveTo(cx - triangleSize / 2f, topY)
                    lineTo(cx + triangleSize / 2f, topY)
                    lineTo(cx, topY + triangleSize)
                    close()
                }
                canvas.drawPath(path, fillPaint)
            }
            "←" -> {
                canvas.drawLine(cx - 23f * u, cy, cx + 23f * u, cy, paint)
                canvas.drawLine(cx - 23f * u, cy, cx - 8f * u, cy - 12f * u, paint)
                canvas.drawLine(cx - 23f * u, cy, cx - 8f * u, cy + 12f * u, paint)
            }
            "↵", "⌫" -> drawEditKeyIcon(canvas, actionCode, cx, cy, paint, resources.displayMetrics.density)
            "dir-up", "backspace-icon" -> {
                // Fixed 32dp icon canvas (not scaled to the button's own,
                // possibly larger, size) so all four rotated direction
                // keys and the backspace key render at one identical
                // visual size no matter how the grid divides the row.
                // Rotating the canvas (not the whole View) keeps the
                // button's own rectangular background undistorted even
                // when the cell itself isn't perfectly square.
                val iconUnit = (32 * resources.displayMetrics.density) / 100f
                paint.strokeWidth = 9f * iconUnit
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeJoin = Paint.Join.ROUND
                canvas.save()
                if (iconRotation != 0f) canvas.rotate(iconRotation, cx, cy)
                if (actionCode == "dir-up") {
                    val chevron = Path().apply {
                        moveTo(cx - 22f * iconUnit, cy + 12f * iconUnit)
                        lineTo(cx, cy - 12f * iconUnit)
                        lineTo(cx + 22f * iconUnit, cy + 12f * iconUnit)
                    }
                    canvas.drawPath(chevron, paint)
                } else {
                    // Classic backspace silhouette: a left-pointing tag
                    // outline with an "X" inside, same line weight as the
                    // direction arrows.
                    val outline = Path().apply {
                        moveTo(cx - 26f * iconUnit, cy)
                        lineTo(cx - 8f * iconUnit, cy - 22f * iconUnit)
                        lineTo(cx + 26f * iconUnit, cy - 22f * iconUnit)
                        lineTo(cx + 26f * iconUnit, cy + 22f * iconUnit)
                        lineTo(cx - 8f * iconUnit, cy + 22f * iconUnit)
                        close()
                    }
                    canvas.drawPath(outline, paint)
                    canvas.drawLine(cx - 2f * iconUnit, cy - 10f * iconUnit, cx + 16f * iconUnit, cy + 10f * iconUnit, paint)
                    canvas.drawLine(cx + 16f * iconUnit, cy - 10f * iconUnit, cx - 2f * iconUnit, cy + 10f * iconUnit, paint)
                }
                canvas.restore()
            }
            else -> {
                textPaint.textSize = if (actionCode == "清除") 32f * u else 30f * u
                canvas.drawText(actionCode, cx, cy - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint)
            }
        }
    }
}

internal class StrokeKeyView(
    context: android.content.Context,
    private val strokeCode: String,
    darkTheme: Boolean,
    /** [LOCAL-ONLY] The skin's secondary-character color, when it sets one. */
    hintColor: Int? = null,
    /** [LOCAL-ONLY] Regular instead of light digits, to match the other stroke-key digits. */
    regularNumber: Boolean = false,
    /** [LOCAL-ONLY] The skin's icon color on keys; null = the built-in grey. */
    private val onKeyColor: Int? = null,
) : TextView(context) {
    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = hintColor ?: if (darkTheme) Color.rgb(155, 155, 155) else Color.rgb(130, 130, 135)
        textAlign = Paint.Align.CENTER
        // Lighter than the stroke: clear but secondary.
        typeface = android.graphics.Typeface.create(if (regularNumber) "sans-serif" else "sans-serif-light", android.graphics.Typeface.NORMAL)
    }
    private val strokeBounds = android.graphics.RectF()
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = onKeyColor ?: if (darkTheme) Color.rgb(232, 232, 232) else Color.rgb(40, 40, 44)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val unit = minOf(width, height).coerceAtLeast(1) / 100f
        val centerX = width / 2f
        val topNumber = when (strokeCode) {
            "h" -> "1"
            "s" -> "2"
            "p" -> "3"
            "n" -> "4"
            else -> "5"
        }
        numberPaint.textSize = 20f * unit
        // Matches the "0" key's TextView-rendered top-gravity number, which
        // sits lower than this baseline-based canvas position implied.
        canvas.drawText(topNumber, centerX, 32f * unit, numberPaint)

        strokePaint.strokeWidth = 3.2f * unit
        val stroke = Path()
        // [LOCAL-ONLY] All five strokes are drawn in one 34-unit box, then moved
        // so each one's own bounds are centred on the same point (optical
        // centring): same size, same line width, same centre.
        val u = unit
        when (strokeCode) {
            "h" -> { stroke.moveTo(-17f * u, 0f); stroke.lineTo(17f * u, 0f) }
            "s" -> { stroke.moveTo(0f, -16f * u); stroke.lineTo(0f, 16f * u) }
            "p" -> {
                stroke.moveTo(3f * u, -16f * u)
                stroke.cubicTo(3f * u, -4f * u, 0f, 7f * u, -12f * u, 16f * u)
            }
            "n" -> { stroke.moveTo(-6f * u, -8f * u); stroke.lineTo(7f * u, 8f * u) }
            else -> {
                stroke.moveTo(1f * u, -14f * u)
                stroke.lineTo(-13f * u, 14f * u)
                stroke.lineTo(15f * u, 14f * u)
            }
        }
        stroke.computeBounds(strokeBounds, true)
        stroke.offset(centerX - strokeBounds.centerX(), 62f * unit - strokeBounds.centerY())
        canvas.drawPath(stroke, strokePaint)
    }
}

/**
 * Two-line label (via a plain "\n") with a thin horizontal divider
 * drawn between the lines — the divider just needs the vertical
 * midpoint of the view, which lands between the two centered lines of
 * text closely enough without measuring actual text layout bounds.
 */
/**
 * The one key-press preview bubble shared by every keyboard (English
 * and stroke) — a short, wide "floating keycap": a rounded rect with a
 * short stubby arrow, soft light-gray body and near-black text, no
 * accent color. Always sized/positioned by its owner (KeyPreviewOverlay)
 * rather than by itself; this class only draws. Plain Canvas drawing,
 * matching every other custom key glyph in this file (ShiftKeyView,
 * ActionSymbolView, etc.) — no new dependency.
 */
/**
 * [LOCAL-ONLY] The bundled key font (SIL OFL; assets/keyfont-*.ttf, licence
 * in keyfont.LICENSE.txt) for the letter keyboard and the key preview bubble,
 * so they look the same whatever the phone's system font is. Falls back to
 * the system font if an asset is missing.
 */
internal object KeyFont {
    const val LETTER_TEXT_SIZE_SP = 24f
    /**
     * [LOCAL-ONLY] Bundled key font families (all SIL OFL, licences in assets):
     * Inter (keyfont-inter-*, closest to Apple's SF; current), IBM Plex Sans
     * (keyfont-plex-*, tried 2026-12-11) and Figtree (keyfont-letter/bold,
     * the first, no regular weight). Change [FAMILY] to switch.
     */
    private enum class Family(val medium: String, val bold: String, val regular: String?) {
        INTER("keyfont-inter-medium.ttf", "keyfont-inter-bold.ttf", "keyfont-inter-regular.ttf"),
        PLEX("keyfont-plex-medium.ttf", "keyfont-plex-bold.ttf", "keyfont-plex-regular.ttf"),
        FIGTREE("keyfont-letter.ttf", "keyfont-bold.ttf", null),
    }
    private val FAMILY = Family.INTER
    private val LETTER_ASSET = FAMILY.medium
    private val BOLD_ASSET = FAMILY.bold
    private var regular: android.graphics.Typeface? = null

    /** One weight below [letter]: secondary function labels (Space, Sym); a family without one falls back to [letter]. */
    @Synchronized fun regular(context: android.content.Context): android.graphics.Typeface =
        regular ?: (FAMILY.regular?.let { load(context, it, letter(context)) } ?: letter(context)).also { regular = it }
    private var letter: android.graphics.Typeface? = null
    private var bold: android.graphics.Typeface? = null

    @Synchronized fun letter(context: android.content.Context): android.graphics.Typeface =
        letter ?: load(context, LETTER_ASSET, android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)).also { letter = it }

    @Synchronized fun bold(context: android.content.Context): android.graphics.Typeface =
        bold ?: load(context, BOLD_ASSET, android.graphics.Typeface.DEFAULT_BOLD).also { bold = it }

    private fun load(context: android.content.Context, asset: String, fallback: android.graphics.Typeface) =
        runCatching { android.graphics.Typeface.createFromAsset(context.assets, asset) }.getOrElse { fallback }
}

internal class KeyPreviewBubbleView(
    context: android.content.Context,
    darkTheme: Boolean,
    palette: ImePalette,
) : View(context) {
    var label: String = ""
        set(value) {
            field = value
            invalidate()
        }
    // Non-null (the stroke keyboard's swipe-up digit preview) matches
    // the actual pressed key's own font size (TextView.getTextSize(),
    // already resolved to raw pixels, so no sp->px conversion is
    // needed here) instead of the default size derived from the
    // bubble's own height, which the English tap preview still relies on.
    var fixedTextSizePx: Float? = null
        set(value) {
            field = value
            invalidate()
        }
    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // Lighter than the stroke encode/candidate row's own card
        // background in both themes (buildEncodeAreaBackground():
        // 58,58,58 dark / 228,228,232 light) rather than darker — a
        // darker-than-the-card bubble read as low-contrast/blended-in;
        // sitting a step lighter than that card makes the bubble read
        // as its own raised surface instead.
        // [LOCAL-ONLY] A skin with its own icon colors (Twilight) uses its key color.
        color = if (palette.iconOnKey != null) palette.key else if (darkTheme) Color.rgb(96, 96, 100) else Color.rgb(246, 246, 249)
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        // Dark theme: a lighter outline than the body for definition
        // against a similarly-dark panel. Light theme: a slightly
        // darker outline than the now near-white body, since a lighter
        // outline there would have no contrast against anything.
        color = palette.iconOnKey?.let { palette.functionKey ?: palette.divider } ?: if (darkTheme) Color.rgb(128, 128, 133) else Color.rgb(210, 210, 215)
    }
    // Same red as the right-hand action rail's ←/↵/清除/123 keys and
    // the stroke candidate row's own selected/first candidate
    // (candidateItemView()), brightened for dark theme by the same
    // amount as candidateItemView()'s own dark-theme branch — the two
    // stay in sync since they're tuned together.
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // [LOCAL-ONLY] The skin's accent text color (Cherry red in the classic skin).
        color = palette.accentText
        textAlign = Paint.Align.CENTER
        typeface = KeyFont.bold(context)
        // FILL_AND_STROKE over the bold face's own fill adds a touch more
        // weight than the typeface alone.
        style = Paint.Style.FILL_AND_STROKE
        strokeWidth = 1.4f
    }
    private val outline = Path()

    private fun dp(value: Int): Float = value * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val arrowHeight = dp(ARROW_HEIGHT_DP)
        val arrowHalfWidth = dp(ARROW_WIDTH_DP) / 2f
        val bodyBottom = h - arrowHeight
        // Also capped by the flat run left on either side of the arrow
        // notch (w/2 - arrowHalfWidth) — at the narrowest bubble widths
        // this is tighter than bodyBottom/2, and skipping it would let
        // the bottom-corner arcs overrun the notch and self-intersect.
        val radius = dp(CORNER_RADIUS_DP)
            .coerceAtMost(bodyBottom / 2f)
            .coerceAtMost((w / 2f - arrowHalfWidth).coerceAtLeast(0f))
        val cx = w / 2f
        // One continuous outline (all four corners rounded to the same
        // radius, short triangular notch at the bottom center) so a
        // stroked border never shows a seam where the arrow meets the
        // body.
        outline.reset()
        outline.moveTo(radius, 0f)
        outline.lineTo(w - radius, 0f)
        outline.arcTo(android.graphics.RectF(w - 2f * radius, 0f, w, 2f * radius), -90f, 90f)
        outline.lineTo(w, bodyBottom - radius)
        outline.arcTo(android.graphics.RectF(w - 2f * radius, bodyBottom - 2f * radius, w, bodyBottom), 0f, 90f)
        outline.lineTo(cx + arrowHalfWidth, bodyBottom)
        outline.lineTo(cx, h)
        outline.lineTo(cx - arrowHalfWidth, bodyBottom)
        outline.lineTo(radius, bodyBottom)
        outline.arcTo(android.graphics.RectF(0f, bodyBottom - 2f * radius, 2f * radius, bodyBottom), 90f, 90f)
        outline.lineTo(0f, radius)
        outline.arcTo(android.graphics.RectF(0f, 0f, 2f * radius, 2f * radius), 180f, 90f)
        outline.close()
        canvas.drawPath(outline, bodyPaint)
        canvas.drawPath(outline, borderPaint)
        textPaint.textSize = fixedTextSizePx ?: (bodyBottom * 0.5f)
        val metrics = textPaint.fontMetrics
        val textY = bodyBottom / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(label, cx, textY, textPaint)
    }

    companion object {
        const val ARROW_HEIGHT_DP = 12
        const val ARROW_WIDTH_DP = 22
        const val CORNER_RADIUS_DP = 4
        const val BODY_HEIGHT_DP = 48
        const val TOTAL_HEIGHT_DP = BODY_HEIGHT_DP + ARROW_HEIGHT_DP
    }
}

/**
 * Single top-level overlay hosting the one KeyPreviewBubbleView shared
 * by every key in a panel (see wrapWithKeyPreviewOverlay()). Added as
 * the last (topmost-drawn) child of the FrameLayout that wraps a
 * panel's own root, so the bubble renders above the whole keyboard —
 * unaffected by the panel's own clipChildren/candidate-row/mode-toggle
 * bounds — without taking part in that panel's layout: it never
 * changes size, position, or measurement of anything else, and it
 * never intercepts touch (dispatchTouchEvent always returns false, so
 * every gesture falls straight through to whatever key is underneath).
 */
internal class KeyPreviewOverlay(
    context: android.content.Context,
    darkTheme: Boolean,
    palette: ImePalette,
) : FrameLayout(context) {
    private val bubble = KeyPreviewBubbleView(context, darkTheme, palette).apply {
        alpha = 0f
        visibility = View.GONE
    }

    init {
        isClickable = false
        isFocusable = false
        clipChildren = false
        clipToPadding = false
        addView(bubble, LayoutParams(0, 0))
    }

    // A pure visual layer: never claims a touch sequence, regardless of
    // where the bubble is currently drawn, so a stroke swipe or an
    // English drag-retarget already in progress is never disturbed by
    // the preview appearing on top of it.
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = false
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean = false

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun relativeLocation(target: View): IntArray {
        val targetLoc = IntArray(2)
        target.getLocationOnScreen(targetLoc)
        val selfLoc = IntArray(2)
        getLocationOnScreen(selfLoc)
        return intArrayOf(targetLoc[0] - selfLoc[0], targetLoc[1] - selfLoc[1])
    }

    private fun placeBubble(centerX: Int, top: Int, bubbleWidth: Int, bubbleHeight: Int) {
        val maxLeft = (width - bubbleWidth - dp(4)).coerceAtLeast(dp(4))
        val left = (centerX - bubbleWidth / 2).coerceIn(dp(4), maxLeft)
        val clampedTop = top.coerceAtLeast(dp(2))
        val params = bubble.layoutParams as LayoutParams
        params.width = bubbleWidth
        params.height = bubbleHeight
        params.leftMargin = left
        params.topMargin = clampedTop
        bubble.layoutParams = params
    }

    /**
     * TAP preview (English/number/symbol keys): centered directly above
     * the anchor key, sized relative to it, with the default
     * proportional-to-body text size (fixedTextSizePx left null).
     */
    fun showTapPreview(text: String, anchor: View) {
        val loc = relativeLocation(anchor)
        val bubbleWidth = (anchor.width * BUBBLE_WIDTH_RATIO).toInt().coerceAtLeast(dp(40))
        val bubbleHeight = dp(KeyPreviewBubbleView.TOTAL_HEIGHT_DP)
        bubble.fixedTextSizePx = null
        bubble.label = text
        val centerX = loc[0] + anchor.width / 2
        val top = loc[1] - bubbleHeight - dp(TAP_GAP_DP)
        placeBubble(centerX, top, bubbleWidth, bubbleHeight)
        show()
    }

    /**
     * SWIPE preview (stroke digit swipe-up): pinned to the actual
     * anchor key's own on-screen position, same as showTapPreview —
     * not to the finger's current height. It used to float a fixed
     * distance above the raw touch point instead, which looked right
     * for a straight vertical swipe on one key but drifted away from
     * the real key as soon as a drag retargeted sideways or across
     * rows (the bubble's X snapped to the new key while its Y stayed
     * tied to wherever the finger happened to be).
     *
     * Text size is a fixed constant here, not the tracked key's own
     * face text size — the "0" digit's key is the microphone icon key,
     * whose own face text is much smaller than every other digit key's
     * (10sp vs 17sp, since it's mostly an icon), so sizing off the key
     * made "0"'s bubble read noticeably smaller than the other nine.
     */
    fun showSwipePreview(text: String, anchor: View) {
        val loc = relativeLocation(anchor)
        val bubbleWidth = (anchor.width * BUBBLE_WIDTH_RATIO).toInt().coerceAtLeast(dp(40))
        val bubbleHeight = dp(KeyPreviewBubbleView.TOTAL_HEIGHT_DP)
        bubble.fixedTextSizePx = dp(SWIPE_TEXT_SIZE_DP).toFloat()
        bubble.label = text
        val centerX = loc[0] + anchor.width / 2
        // 20dp further above the key than the tap preview's own gap —
        // a separate constant so this doesn't also shift
        // showTapPreview's gap for the English/number keys.
        val top = loc[1] - bubbleHeight - dp(SWIPE_GAP_DP)
        placeBubble(centerX, top, bubbleWidth, bubbleHeight)
        show()
    }

    // No fade animation: a fast tap's down-to-up gap is often shorter
    // than any fade would take, so an animated show/hide left the
    // bubble stuck mid-fade — either never reaching full opacity
    // (looked "too transparent to read") or reversing before it ever
    // became visible at all. Popping straight to alpha=1 (matching the
    // pre-refactor PopupWindow, which never animated either)
    // guarantees the bubble is fully opaque the instant it shows,
    // regardless of tap speed.
    private fun show() {
        bubble.animate().cancel()
        bubble.alpha = 1f
        bubble.scaleX = 1f
        bubble.scaleY = 1f
        bubble.visibility = View.VISIBLE
    }

    fun hide() {
        bubble.animate().cancel()
        bubble.visibility = View.GONE
    }

    private companion object {
        const val BUBBLE_WIDTH_RATIO = 1.2f
        const val TAP_GAP_DP = 3
        const val SWIPE_GAP_DP = TAP_GAP_DP + 20
        // Bigger than the default proportional size the tap preview
        // falls back to (bodyBottom * 0.5, ~24dp-equivalent here) and,
        // being a flat constant rather than derived from any one key's
        // own face size, the same for every digit including "0".
        const val SWIPE_TEXT_SIZE_DP = 22
    }
}

internal class MidDividerTextView(
    context: android.content.Context,
    private val dividerColor: Int,
) : TextView(context) {
    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.5f }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        dividerPaint.color = dividerColor
        val marginX = width * 0.22f
        canvas.drawLine(marginX, height / 2f, width - marginX, height / 2f, dividerPaint)
    }
}

/**
 * [LOCAL-ONLY] The one backspace ("⌫", the classic delete-key tag) and Return ("↵") icon every panel
 * draws, so no panel spells either key out in letters. A fixed size in dp,
 * not scaled to the key, so wide and narrow keys show the same icon.
 */
internal fun drawEditKeyIcon(canvas: Canvas, code: String, cx: Float, cy: Float, paint: Paint, density: Float, sizeDp: Float = 26f) {
    val h = sizeDp * density / 2f
    fun x(v: Float) = cx + v * h
    fun y(v: Float) = cy + v * h
    val style = paint.style
    val width = paint.strokeWidth
    val cap = paint.strokeCap
    val join = paint.strokeJoin
    paint.style = Paint.Style.STROKE
    paint.strokeWidth = 0.15f * h
    paint.strokeCap = Paint.Cap.ROUND
    paint.strokeJoin = Paint.Join.ROUND
    if (code == "⌫") {
        // [LOCAL-ONLY] The classic delete key (a left-pointing tag with an ×), so it
        // cannot be mistaken for the edit panel's "move left" arrow (Codex review).
        paint.strokeWidth = 0.13f * h
        canvas.drawPath(Path().apply {
            moveTo(x(-0.95f), y(0f)); lineTo(x(-0.45f), y(-0.62f)); lineTo(x(0.92f), y(-0.62f))
            lineTo(x(0.92f), y(0.62f)); lineTo(x(-0.45f), y(0.62f)); close()
        }, paint)
        canvas.drawLine(x(0.03f), y(-0.26f), x(0.53f), y(0.26f), paint)
        canvas.drawLine(x(0.53f), y(-0.26f), x(0.03f), y(0.26f), paint)
    } else {
        canvas.drawPath(Path().apply {
            moveTo(x(0.85f), y(-0.75f)); lineTo(x(0.85f), y(0.25f)); lineTo(x(-0.9f), y(0.25f))
        }, paint)
        canvas.drawPath(Path().apply {
            moveTo(x(-0.5f), y(-0.18f)); lineTo(x(-0.9f), y(0.25f)); lineTo(x(-0.5f), y(0.68f))
        }, paint)
    }
    paint.style = style
    paint.strokeWidth = width
    paint.strokeCap = cap
    paint.strokeJoin = join
}

internal class ActionSymbolView(
    context: android.content.Context,
    private val symbol: String,
    darkTheme: Boolean,
) : TextView(context) {
    private val symbolPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (darkTheme) Color.WHITE else Color.rgb(30, 30, 34)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val unit = minOf(width, height).coerceAtLeast(1) / 100f
        val centerX = width / 2f
        val centerY = height / 2f
        symbolPaint.strokeWidth = 5.5f * unit
        if (symbol == "⌫" || symbol == "↵") {
            // Follows the key's text color (white on the red action keys).
            symbolPaint.color = currentTextColor
            drawEditKeyIcon(canvas, symbol, centerX, centerY, symbolPaint, resources.displayMetrics.density)
        } else if (symbol == "←") {
            val left = centerX - 27f * unit
            val right = centerX + 27f * unit
            canvas.drawLine(left + 13f * unit, centerY, right, centerY, symbolPaint)
            val arrow = Path().apply {
                moveTo(left + 13f * unit, centerY)
                lineTo(left + 27f * unit, centerY - 12f * unit)
                moveTo(left + 13f * unit, centerY)
                lineTo(left + 27f * unit, centerY + 12f * unit)
            }
            canvas.drawPath(arrow, symbolPaint)
        } else {
            val path = Path().apply {
                moveTo(centerX + 29f * unit, centerY - 14f * unit)
                lineTo(centerX + 29f * unit, centerY + 8f * unit)
                lineTo(centerX + 21f * unit, centerY + 18f * unit)
                lineTo(centerX + 7f * unit, centerY + 18f * unit)
                lineTo(centerX - 25f * unit, centerY + 18f * unit)
            }
            canvas.drawPath(path, symbolPaint)
            val arrow = Path().apply {
                moveTo(centerX - 25f * unit, centerY + 18f * unit)
                lineTo(centerX - 12f * unit, centerY + 8f * unit)
                moveTo(centerX - 25f * unit, centerY + 18f * unit)
                lineTo(centerX - 12f * unit, centerY + 28f * unit)
            }
            canvas.drawPath(arrow, symbolPaint)
        }
    }
}

/**
 * The English keyboard's shift key draws one of three distinct icons so
 * its state is visible at a glance: a hollow arrow (lowercase), a solid
 * arrow (capitalize the next letter only), or a solid arrow with an
 * underline bar (caps lock — every letter is capitalized until toggled
 * off again).
 */
internal class ShiftKeyView(
    context: android.content.Context,
    initialState: ShiftState,
    private val darkTheme: Boolean,
    /** [LOCAL-ONLY] The skin's icon colors; null = the built-in greys. */
    onKey: Int? = null,
    muted: Int? = null,
    /** [LOCAL-ONLY] Arrow color on the accent (Caps Lock) face. */
    private val activeOnAccent: Int = Color.WHITE,
) : TextView(context) {
    var state: ShiftState = initialState
        set(value) {
            if (field == value) return
            field = value
            applyBackground()
            invalidate()
        }

    /**
     * [LOCAL-ONLY] (off, on) key backgrounds: while Shift is on (once or
     * locked) the key takes the "on" one — the skin's accent, like Return —
     * and its arrow turns white.
     */
    var backgrounds: Pair<android.graphics.drawable.Drawable, android.graphics.drawable.Drawable>? = null
        set(value) {
            field = value
            applyBackground()
            invalidate()
        }

    /** [LOCAL-ONLY] Optional face for one-letter Shift; null = the "on" one, like Caps Lock. */
    var onceBackground: android.graphics.drawable.Drawable? = null
        set(value) {
            field = value
            applyBackground()
            invalidate()
        }

    private fun applyBackground() {
        backgrounds?.let {
            background = when (state) {
                ShiftState.OFF -> it.first
                ShiftState.SHIFT_ONCE -> onceBackground ?: it.second
                ShiftState.CAPS_LOCK -> it.second
            }
        }
    }

    private val mutedColor = muted ?: if (darkTheme) Color.rgb(190, 190, 190) else Color.rgb(120, 120, 125)
    private val onKeyColor = onKey ?: if (darkTheme) Color.rgb(245, 245, 245) else Color.rgb(30, 30, 34)
    private val activeColor: Int get() = if (backgrounds != null) activeOnAccent else onKeyColor
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val unit = minOf(width, height).coerceAtLeast(1) / 100f
        val cx = width / 2f
        val cy = height / 2f - 1f * unit
        val arrow = Path().apply {
            moveTo(cx, cy - 20f * unit)
            lineTo(cx + 17f * unit, cy - 2f * unit)
            lineTo(cx + 8f * unit, cy - 2f * unit)
            lineTo(cx + 8f * unit, cy + 15f * unit)
            lineTo(cx - 8f * unit, cy + 15f * unit)
            lineTo(cx - 8f * unit, cy - 2f * unit)
            lineTo(cx - 17f * unit, cy - 2f * unit)
            close()
        }
        when (state) {
            ShiftState.OFF -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f * unit
                paint.color = mutedColor
            }
            ShiftState.SHIFT_ONCE, ShiftState.CAPS_LOCK -> {
                paint.style = Paint.Style.FILL
                paint.color = activeColor
            }
        }
        canvas.drawPath(arrow, paint)
        if (state == ShiftState.CAPS_LOCK) {
            paint.style = Paint.Style.FILL
            paint.color = activeColor
            canvas.drawRoundRect(
                cx - 17f * unit, cy + 22f * unit, cx + 17f * unit, cy + 28f * unit,
                3f * unit, 3f * unit, paint,
            )
        }
    }
}

internal class MicrophoneKeyView(context: android.content.Context, darkTheme: Boolean, iconColor: Int? = null) : TextView(context) {
    private val microphonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor ?: if (darkTheme) Color.rgb(190, 190, 190) else Color.rgb(110, 110, 115)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        style = Paint.Style.FILL
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Keep the same proportions as VoiceButton, but leave room for the small 0 label.
        val unit = minOf(width, height).coerceAtLeast(1) / 160f
        val centerX = width / 2f
        val centerY = height * 0.56f
        val bodyWidth = 11.5f * unit
        val bodyTop = centerY - 24f * unit
        val bodyBottom = centerY + 20f * unit
        canvas.drawRoundRect(
            centerX - bodyWidth,
            bodyTop,
            centerX + bodyWidth,
            bodyBottom,
            bodyWidth,
            bodyWidth,
            microphonePaint,
        )
        microphonePaint.style = Paint.Style.STROKE
        microphonePaint.strokeWidth = 4.5f * unit
        val arc = Path().apply {
            moveTo(centerX - 19f * unit, centerY + 8f * unit)
            cubicTo(
                centerX - 18f * unit, centerY + 25f * unit,
                centerX - 9f * unit, centerY + 30f * unit,
                centerX, centerY + 30f * unit,
            )
            cubicTo(
                centerX + 9f * unit, centerY + 30f * unit,
                centerX + 18f * unit, centerY + 25f * unit,
                centerX + 19f * unit, centerY + 8f * unit,
            )
        }
        canvas.drawPath(arc, microphonePaint)
        canvas.drawLine(
            centerX,
            centerY + 30f * unit,
            centerX,
            centerY + 39f * unit,
            microphonePaint,
        )
        microphonePaint.style = Paint.Style.FILL
    }
}
