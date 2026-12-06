package com.openless.app

import com.openless.app.OpenLessImeService.Companion.KEY_TOUCH_OFFSET_BOTTOM_DP
import com.openless.app.OpenLessImeService.Companion.KEY_TOUCH_OFFSET_DP
import com.openless.app.OpenLessImeService.Companion.KEY_TOUCH_OFFSET_TOP_DP
import com.openless.app.OpenLessImeService.Companion.LATIN_PANEL_BOTTOM_PADDING_DP
import com.openless.app.OpenLessImeService.Companion.LATIN_PANEL_TOP_PADDING_DP
import com.openless.app.OpenLessImeService.Companion.LETTER_VERTICAL_NUDGE_DP
import com.openless.app.OpenLessImeService.Companion.SWIPE_SYMBOL_HINT_TEXT_SIZE_SP
import com.openless.app.OpenLessImeService.Companion.SWIPE_SYMBOL_HINT_TOP_PADDING_DP
import com.openless.app.OpenLessImeService.Companion.SWIPE_UP_THRESHOLD_DP
import com.openless.app.OpenLessImeService.EnglishLayer
import com.openless.app.OpenLessImeService.LatinCandidate
import com.openless.app.OpenLessImeService.LatinCandidateSlot
import com.openless.app.OpenLessImeService.LatinInputMode
import com.openless.app.OpenLessImeService.ShiftState
import kotlin.math.roundToInt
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

/**
 * [LOCAL-ONLY] Pinyin/English panel: key grid, bottom row and candidate bar. Moved out of OpenLessImeService unchanged; each
 * function body runs with the service as receiver.
 */
internal class LatinPanel(private val service: OpenLessImeService) {
    internal fun buildKeyboardView(): View = with(service) {
        val root = SwipeModeContainer(this) { direction -> swipeInputMode(direction) }.apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, keyboardPanelHeightPx())
            minimumHeight = keyboardPanelHeightPx()
            // [LOCAL-ONLY] Thin top/bottom padding (was 8dp each): the space goes to the keys.
            // No bottom padding: the key grid supplies it, so touches there still reach a key.
            setPadding(dp(8), dp(LATIN_PANEL_TOP_PADDING_DP), dp(8), 0)
            setBackgroundColor(palette.panel)
        }
        val header = LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        header.addView(buildBrandView(), LinearLayout.LayoutParams(0, dp(38), 1f))
        header.addView(buildModeToggle(), LinearLayout.LayoutParams(dp(240), dp(38)))
        // This panel's own root padding (8dp) is narrower than the voice panel's
        // (16dp), which it needs for its body rows. Compensate with margins so
        // the header/toggle still land at the same canonical 16dp/8dp inset as
        // every other panel — otherwise the logo and toggle visibly jump left
        // and up when switching modes.
        root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
            // [LOCAL-ONLY] Header 8dp from the top like every other panel (stroke: 3dp
            // padding + 5dp margin), so the logo/mode toggle don't jump on a mode switch.
            topMargin = dp(8 - LATIN_PANEL_TOP_PADDING_DP)
        })

        root.addView(buildEnglishCandidateBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        refreshLatinCandidateBar()

        // [LOCAL-ONLY] Every key row lives in one NearestKeyGrid so a touch in
        // a gap (between keys, or the half-key spacers beside a/l) still
        // lands on the nearest key instead of being dropped.
        val keys = NearestKeyGrid(this, dp(KEY_TOUCH_OFFSET_TOP_DP), dp(KEY_TOUCH_OFFSET_DP), dp(KEY_TOUCH_OFFSET_BOTTOM_DP))
            .apply { orientation = LinearLayout.VERTICAL }
        when (englishLayer) {
            EnglishLayer.LETTERS -> {
                addEnglishCharRow(
                    keys,
                    listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
                    swipeSymbols = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
                )
                // iOS insets this row by half a key on each side (9 keys
                // spanning the same width as the 10-key rows above/below);
                // 0.5f spacers on either side of 1f-weight letter keys
                // reproduce that without a second, differently-measured row.
                val row2 = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER }
                row2.addView(View(this), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.5f))
                listOf("a", "s", "d", "f", "g", "h", "j", "k", "l")
                    .zip(listOf("~", "@", "#", "!", "%", "&", "*", "(", ")"))
                    .forEach { (key, symbol) -> row2.addView(buildEnglishCharKey(key, 1f, swipeSymbol = symbol)) }
                row2.addView(View(this), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.5f))
                keys.addView(row2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

                val row3 = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER }
                row3.addView(keyboardKey("⇧", 1.5f, action = { cycleEnglishShift() }))
                listOf("z", "x", "c", "v", "b", "n", "m")
                    .zip(listOf("'", "/", "-", "_", ":", ";", "?"))
                    .forEach { (key, symbol) -> row3.addView(buildEnglishCharKey(key, 1f, swipeSymbol = symbol)) }
                row3.addView(
                    keyboardKey("⌫", 1.5f, action = { englishDeleteBackward() }, repeatOnLongPress = true, repeatAction = { englishDeleteBackward() }).apply {
                        // Same cherry red as the stroke panel's own
                        // right-side action rail, matching the Return key
                        // right next to it.
                        background = roundedButton(palette.accent, dp(5))
                        setTextColor(Color.WHITE)
                    },
                )
                keys.addView(row3, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
            EnglishLayer.NUMBERS -> {
                addEnglishCharRow(keys, listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"))
                addEnglishCharRow(keys, listOf("-", "/", ":", ";", "(", ")", "$", "&", "@", "\""))
                addEnglishSymbolActionRow(keys, listOf(".", ",", "?", "!", "'"))
            }
            EnglishLayer.SYMBOLS -> {
                addEnglishCharRow(keys, listOf("[", "]", "{", "}", "#", "%", "^", "*", "+", "="))
                addEnglishCharRow(keys, listOf("_", "\\", "|", "~", "<", ">", "€", "£", "¥", "•"))
                addEnglishSymbolActionRow(keys, listOf(".", ",", "?", "!", "'"))
            }
        }

        val bottom = LinearLayout(this).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        // Same sans-serif-medium as the letter grid (buildEnglishCharKey()'s
        // letterView), applied after the fact rather than as a keyboardKey()
        // parameter — keyboardKey() is shared by every panel's keys, and
        // only these two English bottom-row labels are meant to match the
        // letters' new weight for now. Size/color/position left exactly as
        // keyboardKey() already set them.
        // Swipe up on "123" for a comma and on Space for a full stop — the
        // two marks the letter grid's own swipe-up symbols leave out. Neither
        // key shows a hint for it; the preview bubble names the mark mid-swipe.
        val onLetters = englishLayer == EnglishLayer.LETTERS
        val modeButton = keyboardKey(
            if (onLetters) "123" else "ABC",
            1.5f,
            action = { handleEnglishBottomModeToggle() },
            swipeUpAction = if (onLetters) ({ commitEnglishChar(",") }) else null,
            swipePreview = if (onLetters) "," else null,
        ).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        // "Space" stays keyboardKey()'s own plain centered label (own
        // View, own vertical centering, untouched by the hint) — per
        // real-device feedback, side-by-side (hint right-aligned next to
        // "Space", both 12sp) reads much better than the two stacked-line
        // approaches tried first (a single two-line SpannableString label,
        // and before that a padding-pushed overlay), both of which fought
        // this row's actual (tighter than assumed) real height.
        val spaceButton = keyboardKey("Space", 5f, action = {
            if (latinInputMode == LatinInputMode.PINYIN) {
                rimePinyinController.space { renderPinyinCandidates(it) }
                return@keyboardKey
            }
            finalizeEnglishComposingWord()
            rimePinyinController.clear()
            commitEnglishSpace()
        }, longPressAction = { toggleLatinInputMode() }).apply {
            // Same size as Return (17sp — keyboardKey()'s own special case
            // for that label), per real-device feedback.
            textSize = 17f
        }
        // Own View, overlaid on top of spaceButton (not inside its own
        // text) — left-aligned and vertically centered. The hint keeps its
        // own tap/long-press target, while upward swipes are delegated to
        // spaceButton so the key's existing preview and commit handling is
        // shared. Shows BOTH labels (拼音 always on top, 英文 always on the
        // bottom — fixed position, per user request) rather than just naming
        // the target mode — whichever is currently active is cherry red, the
        // other gray, so long-press's effect is legible at a glance either
        // way.
        // [LOCAL-ONLY] Pinyin/English toggle as its own key (was a label drawn over the space key).
        val latinToggleKey = keyboardKey("", 1f, action = { toggleLatinInputMode() }).apply {
            val pinyinLabel = ui("拼音", "PY")
            val englishLabel = "EN"
            val hintText = "$pinyinLabel\n$englishLabel"
            val englishStart = hintText.length - englishLabel.length
            val activeColor = palette.accentText
            val inactiveColor = tone(Color.rgb(150, 150, 150), Color.rgb(140, 140, 145))
            text = android.text.SpannableString(hintText).apply {
                setSpan(
                    android.text.style.ForegroundColorSpan(if (latinInputMode == LatinInputMode.PINYIN) activeColor else inactiveColor),
                    0, pinyinLabel.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                setSpan(
                    android.text.style.ForegroundColorSpan(if (latinInputMode == LatinInputMode.ENGLISH) activeColor else inactiveColor),
                    englishStart, hintText.length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            textSize = 12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            contentDescription = ui("切换拼音和英文", "Switch between Pinyin and English")
        }
        // [LOCAL-ONLY] Symbol key: opens the symbol layer (on it, goes back to letters);
        // swipe up commits "." (moved here from the space key), shown as a superscript.
        val symbolLabel = when {
            englishLayer == EnglishLayer.SYMBOLS -> "ABC"
            latinInputMode == LatinInputMode.ENGLISH -> "Sym"
            else -> "符"
        }
        val symbolButton = keyboardKey(
            symbolLabel,
            1f,
            action = { handleEnglishSymbolKey() },
            swipeUpAction = { commitEnglishChar(".") },
            swipePreview = ".",
        ).apply {
            textSize = if (symbolLabel == "符") 18f else 15f
            contentDescription = ui("符号键盘", "Symbols")
        }
        val symbolKey = FrameLayout(this).apply {
            layoutParams = symbolButton.layoutParams
            symbolButton.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            addView(symbolButton)
            addView(
                TextView(service).apply {
                    text = "."
                    textSize = SWIPE_SYMBOL_HINT_TEXT_SIZE_SP
                    gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
                    setTextColor(tone(Color.rgb(150, 150, 150), Color.rgb(140, 140, 145)))
                    setPadding(0, dp(SWIPE_SYMBOL_HINT_TOP_PADDING_DP), 0, 0)
                    isClickable = false
                    // Above the key's own elevation, or the raised key would cover it.
                    translationZ = dp(10).toFloat()
                },
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP),
            )
        }
        val returnButton = keyboardKey("Return", 1.5f, action = {
            if (latinInputMode != LatinInputMode.PINYIN) finalizeEnglishComposingWord()
            sendEnterKey()
        }).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            // Same cherry red as the stroke panel's own right-side action
            // rail (Color.rgb(153, 26, 40)), per product request; fixed
            // white text regardless of theme since keyboardKey()'s own
            // default text color reads poorly against red in light theme.
            background = roundedButton(palette.accent, dp(5))
            setTextColor(Color.WHITE)
        }
        bottom.addView(modeButton)
        bottom.addView(latinToggleKey)
        bottom.addView(spaceButton)
        bottom.addView(symbolKey)
        bottom.addView(returnButton)
        keys.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // [LOCAL-ONLY] Gaps between keys come from the skin (classic: 3dp across, 6dp down).
        val density = resources.displayMetrics.density
        val halfGapX = (skin.keyGapHorizontalDp * density / 2f).roundToInt()
        val halfGapY = (skin.keyGapVerticalDp * density / 2f).roundToInt()
        for (r in 0 until keys.childCount) {
            val row = keys.getChildAt(r) as? ViewGroup ?: continue
            for (k in 0 until row.childCount) {
                val params = row.getChildAt(k).layoutParams as? ViewGroup.MarginLayoutParams ?: continue
                if (params.leftMargin == dp(3) && params.rightMargin == dp(3)) {
                    // First/last rows sit 1dp from the grid edge, like the stroke
                    // panel's keys, whatever the skin's row gap.
                    // The iOS skin's light keys read as touching the candidate bar's
                    // divider at 1dp; give its first row 1dp more.
                    val firstRowTop = if (skin.shape == KeyShape.GLASS) dp(2) else dp(1)
                    val topMargin = if (r == 0) firstRowTop else halfGapY
                    val bottomMargin = if (r == keys.childCount - 1) dp(1) else halfGapY
                    params.setMargins(halfGapX, topMargin, halfGapX, bottomMargin)
                }
            }
        }
        // [LOCAL-ONLY] The grid reaches over the panel's side padding and down to its
        // bottom edge, so a touch there goes to the nearest key instead of nowhere.
        // Only the side margins are negative: a vertical LinearLayout ignores negative
        // top/bottom margins when sizing a weighted child (the grid then came out
        // shorter and left a larger gap under the keys than the stroke panel).
        keys.setPadding(dp(8), 0, dp(8), dp(LATIN_PANEL_BOTTOM_PADDING_DP))
        root.addView(keys, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            setMargins(-dp(8), 0, -dp(8), 0)
        })
        return root
    }

    /**
     * A plain character row (digits/symbols, no shift-sensitivity) built
     * from buildEnglishCharKey() — key preview, no drag-to-adjacent-key
     * distinction from a letter row since neither cares about shift.
     *
     * @param swipeSymbols Same size as [keys] when given (the QWERTY top
     *   row's own q..p -> 1..0 mapping) — forwarded 1:1 as each key's own
     *   swipe-up symbol. Left null for every other row (NUMBERS/SYMBOLS
     *   layers are already digits/symbols themselves; nothing to swipe up
     *   to). Clears englishSwipeSymbols first — this is always the first
     *   row built for a fresh LETTERS render (see buildKeyboardView()), so
     *   row2/row3's own direct buildEnglishCharKey() calls right after can
     *   add straight into the same now-fresh map without re-clearing it.
     */
    internal fun addEnglishCharRow(parent: LinearLayout, keys: List<String>, swipeSymbols: List<String>? = null): Unit = with(service) {
        if (swipeSymbols != null) {
            englishSwipeSymbols.clear()
            englishLetterKeys.clear()
        }
        val row = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER }
        keys.forEachIndexed { index, key ->
            row.addView(buildEnglishCharKey(key, 1f, swipeSymbol = swipeSymbols?.getOrNull(index)))
        }
        parent.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    /**
     * 123 page's row 3 (`#+=  .  ,  ?  !  '  ⌫`) and #+= page's row 3
     * (`123  .  ,  ?  !  '  ⌫`) — same shape, only the leading toggle
     * key's label/action differs, so both layers share this one builder.
     */
    internal fun addEnglishSymbolActionRow(parent: LinearLayout, middleKeys: List<String>): Unit = with(service) {
        val row = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER }
        val toggleLabel = if (englishLayer == EnglishLayer.NUMBERS) "#+=" else "123"
        row.addView(keyboardKey(toggleLabel, 1.5f, action = { handleEnglishRow3ModeToggle() }))
        middleKeys.forEach { row.addView(buildEnglishCharKey(it, 1f)) }
        row.addView(
            keyboardKey("⌫", 1.5f, action = { englishDeleteBackward() }, repeatOnLongPress = true, repeatAction = { englishDeleteBackward() }).apply {
                background = roundedButton(palette.accent, dp(5))
                setTextColor(Color.WHITE)
            },
        )
        parent.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    /** Bottom-row toggle: always jumps straight to/from Letters, regardless of which of Numbers/Symbols was showing (matches iOS's own "ABC" key). */
    internal fun handleEnglishBottomModeToggle(): Unit = with(service) {
        englishLayer = if (englishLayer == EnglishLayer.LETTERS) EnglishLayer.NUMBERS else EnglishLayer.LETTERS
        shiftState = ShiftState.OFF
        autoShift = false
        finalizeEnglishComposingWord()
        updateAutoShift(refresh = false)
        refreshInputView()
    }

    /** [LOCAL-ONLY] Bottom-row symbol key: Letters/Numbers -> Symbols, Symbols -> Letters. */
    internal fun handleEnglishSymbolKey(): Unit = with(service) {
        englishLayer = if (englishLayer == EnglishLayer.SYMBOLS) EnglishLayer.LETTERS else EnglishLayer.SYMBOLS
        shiftState = ShiftState.OFF
        autoShift = false
        finalizeEnglishComposingWord()
        updateAutoShift(refresh = false)
        refreshInputView()
    }

    /** Row-3 toggle: only ever switches between Numbers and Symbols, never touches Letters (matches iOS's own "#+="/"123" key). */
    internal fun handleEnglishRow3ModeToggle(): Unit = with(service) {
        englishLayer = if (englishLayer == EnglishLayer.NUMBERS) EnglishLayer.SYMBOLS else EnglishLayer.NUMBERS
        refreshInputView()
    }

    internal fun buildEnglishCharKey(baseChar: String, weight: Float, swipeSymbol: String? = null): View = with(service) {
        fun charFor(view: View): String = englishCharFor(view)
        val letterView = TextView(this).apply {
            textSize = 22f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = android.view.Gravity.CENTER
            setTextColor(palette.keyText)
            isClickable = false
            // A small nudge off dead-center, down toward the digit/symbol
            // hint's baseline — a plain translationY (not padding) so it's
            // a pure render-time shift that doesn't touch this view's
            // measured layout at all.
            translationY = dp(LETTER_VERTICAL_NUDGE_DP).toFloat()
        }
        return FrameLayout(this).apply {
            tag = baseChar
            if (swipeSymbol != null) englishSwipeSymbols[this] = swipeSymbol
            letterView.text = charFor(this)
            if (baseChar.length == 1 && baseChar[0].isLetter()) englishLetterKeys += this to letterView
            addView(letterView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            if (swipeSymbol != null) {
                addView(
                    TextView(service).apply {
                        text = swipeSymbol
                        textSize = SWIPE_SYMBOL_HINT_TEXT_SIZE_SP
                        gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
                        // Muted/secondary, not the same bright/near-black
                        // tone as the letter — a small top-corner hint
                        // should read as secondary at a glance, not
                        // compete with the actual letter for attention.
                        // (Tried matching the swipe-preview bubble's red
                        // here — read as less legible at this size than
                        // the plain gray, so reverted.)
                        setTextColor(tone(Color.rgb(150, 150, 150), Color.rgb(140, 140, 145)))
                        setPadding(0, dp(SWIPE_SYMBOL_HINT_TOP_PADDING_DP), 0, 0)
                        isClickable = false
                    },
                    FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP),
                )
            }
            background = roundedButton(palette.key, dp(5))
            elevation = dp(skin.keyElevationDp).toFloat()
            translationZ = dp(skin.keyRestZDp).toFloat()
            contentDescription = charFor(this)
            var downY = 0f
            var swipePreviewShown = false

            // [LOCAL-ONLY] The key pressed down is the key committed: sliding
            // onto a neighbour no longer switches keys (finger jitter used to
            // turn a press into its neighbour's letter, and the old cross-row
            // slop let a press on a key's upper part retarget to the key
            // above). Only the swipe-up symbol gesture remains, and it always
            // commits this key's own symbol.
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        // Claimed on DOWN so the enclosing SwipeModeContainer's
                        // horizontal panel-switch intercept can't steal a press
                        // that drifts sideways and swallow its commit.
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                        downY = event.y
                        swipePreviewShown = false
                        view.animate().scaleX(0.97f).scaleY(0.97f).translationZ(dp(skin.keyPressZDp).toFloat()).alpha(0.90f).setDuration(65L).start()
                        performKeyHaptic()
                        keyPreviewOverlay?.showTapPreview(charFor(view), view)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        // Swipe-up-for-symbol: armed past the same SWIPE_UP_THRESHOLD_DP
                        // threshold as keyboardKey(). Live, not a latch:
                        // dragging back below it un-arms, a way to back out of
                        // the symbol without lifting the finger.
                        if (swipeSymbol != null) {
                            val armed = downY - event.y >= dp(SWIPE_UP_THRESHOLD_DP)
                            if (armed != swipePreviewShown) {
                                swipePreviewShown = armed
                                if (armed) keyPreviewOverlay?.showSwipePreview(swipeSymbol, view)
                                else keyPreviewOverlay?.showTapPreview(charFor(view), view)
                            }
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        keyPreviewOverlay?.hide()
                        view.animate().scaleX(1f).scaleY(1f).translationZ(0f).alpha(1f).setDuration(90L).start()
                        commitEnglishChar(if (swipeSymbol != null && swipePreviewShown) swipeSymbol else charFor(view))
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        keyPreviewOverlay?.hide()
                        view.animate().scaleX(1f).scaleY(1f).translationZ(0f).alpha(1f).setDuration(90L).start()
                    }
                }
                true
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
        }
    }

    /**
     * Same presentation as the stroke panel's own candidate row: a
     * HorizontalScrollView (so as many words as actually exist can be
     * scrolled through, not a fixed 3-slot row) with the same
     * touch-intercept override and the same overflow-triggered "▼ show
     * more" button opening showCandidateOverlay() — the exact mechanism
     * and candidateItemView() styling the stroke panel itself uses, reused
     * as-is rather than a parallel implementation.
     */
    internal fun buildEnglishCandidateBar(): View = with(service) {
        // Outer vertical wrapper — divider, the actual bar, divider — so
        // hiding it (see updateEnglishCandidates()) when suggestions are
        // off takes both border lines with it instead of leaving two empty
        // lines with nothing between them.
        val wrapper = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        englishCandidateBarContainer = wrapper
        wrapper.addView(
            buildDivider(),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                marginStart = dp(1)
                marginEnd = dp(1)
            },
        )
        val container = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        wrapper.addView(container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)))
        wrapper.addView(
            buildDivider(),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                marginStart = dp(1)
                marginEnd = dp(1)
                bottomMargin = dp(2)
            },
        )
        val scroll = object : android.widget.HorizontalScrollView(this) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                return super.onInterceptTouchEvent(ev)
            }
        }.apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val row = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        englishCandidateRow = row
        scroll.addView(row, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        container.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        val expandButton = StrokeActionView(
            this,
            "triangle-down",
            iconColor = tone(Color.rgb(180, 180, 180), Color.rgb(130, 130, 135)),
        ).apply {
            contentDescription = ui("展开更多候选", "Show more candidates")
            visibility = View.GONE
            setOnClickListener { showCandidateOverlay(this) }
        }
        englishExpandCandidatesButton = expandButton
        container.addView(expandButton, LinearLayout.LayoutParams(dp(28), ViewGroup.LayoutParams.MATCH_PARENT))
        // Same idea as the stroke candidate row's own listener: only shown
        // once the candidates actually overflow the visible scroll width.
        scroll.viewTreeObserver.addOnGlobalLayoutListener {
            expandButton.visibility = if (row.width > scroll.width) View.VISIBLE else View.GONE
        }
        return wrapper
    }

    /**
     * Fills englishCandidateRow with [candidates] (after an optional
     * non-clickable [leadingLabel], pinyin's in-progress encoding), reusing
     * the candidate views already there — same idea as the stroke row's
     * populateCandidateRow(): this runs on every keystroke, and creating a
     * dozen keyboardKey() views each time was the costly part. A view's tap
     * and long-press go through its LatinCandidateSlot, so reusing it only
     * swaps the slot's actions; keyboardKey()'s own long-press handling
     * (including swallowing the tap that ends a long press) stays intact.
     * Only a view of the same kind is reused — whether it has a long press
     * is fixed when keyboardKey() builds it.
     */
    internal fun populateLatinCandidateRow(candidates: List<LatinCandidate>, leadingLabel: String? = null): Unit = with(service) {
        val row = englishCandidateRow ?: return
        val firstIsLabel = row.childCount > 0 && row.getChildAt(0) === pinyinEncodingLabel
        var offset = 0
        if (leadingLabel != null) {
            val label = if (firstIsLabel) pinyinEncodingLabel!! else TextView(this).apply {
                textSize = 16f
                setSingleLine(true)
                gravity = android.view.Gravity.CENTER
                // [LOCAL-ONLY] Same blue as the stroke panel's code.
                setTextColor(strokeEncodeAccentColor)
                setPadding(dp(9), 0, dp(9), 0)
                isClickable = false
            }.also {
                pinyinEncodingLabel = it
                row.addView(it, 0, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            label.text = leadingLabel
            offset = 1
        } else if (firstIsLabel) {
            row.removeViewAt(0)
        }
        candidates.forEachIndexed { index, candidate ->
            val position = offset + index
            val existing = row.getChildAt(position) as? TextView
            val existingSlot = existing?.let { latinCandidateSlots[it] }
            val view: TextView
            val slot: LatinCandidateSlot
            if (existing != null && existingSlot != null && existingSlot.hasLongPress == (candidate.longPress != null)) {
                view = existing
                slot = existingSlot
            } else {
                val fresh = LatinCandidateSlot(candidate.longPress != null)
                slot = fresh
                view = candidateItemView(
                    candidate.label,
                    isFirst = index == 0,
                    onLongPress = if (fresh.hasLongPress) ({ fresh.longPress() }) else null,
                    action = { fresh.action() },
                )
                latinCandidateSlots[view] = fresh
                if (existing != null || position < row.childCount) row.removeViewAt(position)
                row.addView(view, position, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            slot.action = candidate.action
            candidate.longPress?.let { slot.longPress = it }
            if (view.text.toString() != candidate.label) view.text = candidate.label
            view.contentDescription = candidate.label
            styleCandidateFirstState(view, index == 0)
        }
        while (row.childCount > offset + candidates.size) row.removeViewAt(row.childCount - 1)
        // Shared with the stroke panel's own candidate row (only one of the
        // two is ever visible at a time) — see showCandidateOverlay().
        candidateOverlayEntries = candidates.map { it.label to it.action }
        if (candidates.isEmpty()) englishExpandCandidatesButton?.visibility = View.GONE
    }
}
