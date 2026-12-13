package com.openless.app

import android.content.Context.MODE_PRIVATE
import android.widget.Toast
import com.openless.app.OpenLessImeService.Companion.CANDIDATE_ROW_HEIGHT_DP
import com.openless.app.OpenLessImeService.Companion.DOUBLE_SPACE_WINDOW_MS
import com.openless.app.OpenLessImeService.Companion.ENGLISH_CANDIDATE_QUERY_LIMIT
import com.openless.app.OpenLessImeService.InputMode

import com.openless.app.OpenLessImeService.Companion.KEY_TOUCH_OFFSET_BOTTOM_DP
import com.openless.app.OpenLessImeService.Companion.KEY_TOUCH_OFFSET_DP
import com.openless.app.OpenLessImeService.Companion.KEY_TOUCH_OFFSET_TOP_DP
import com.openless.app.OpenLessImeService.Companion.LATIN_PANEL_BOTTOM_PADDING_DP
import com.openless.app.OpenLessImeService.Companion.LATIN_PANEL_TOP_PADDING_DP
import com.openless.app.OpenLessImeService.Companion.SWIPE_SYMBOL_HINT_TEXT_SIZE_SP
import com.openless.app.OpenLessImeService.Companion.SWIPE_SYMBOL_HINT_TOP_PADDING_DP
import com.openless.app.OpenLessImeService.Companion.SWIPE_UP_THRESHOLD_DP
import com.openless.app.OpenLessImeService.EnglishLayer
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
        val root = SwipeModeContainer(this).apply {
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
            topMargin = dp(OpenLessImeService.PANEL_HEADER_TOP_DP - LATIN_PANEL_TOP_PADDING_DP)
        })

        root.addView(buildEnglishCandidateBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        refreshLatinCandidateBar()

        // [LOCAL-ONLY] Every key row lives in one NearestKeyGrid so a touch in
        // a gap (between keys, or the half-key spacers beside a/l) still
        // lands on the nearest key instead of being dropped.
        val keys = NearestKeyGrid(this, dp(KEY_TOUCH_OFFSET_TOP_DP), dp(KEY_TOUCH_OFFSET_DP), dp(KEY_TOUCH_OFFSET_BOTTOM_DP))
            .apply { orientation = LinearLayout.VERTICAL }
        // Swipe symbols and letter labels are per render; cleared here once, not
        // per row, since sub-page rows each carry their own swipe symbols.
        englishSwipeSymbols.clear()
        englishLetterKeys.clear()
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
                row3.addView(keyboardKey("⇧", 1.5f, action = { cycleEnglishShift() }).apply {
                    background = roundedButton(functionKeyColor, dp(5))
                    // [LOCAL-ONLY] A palette with its own action-key grey (iOS) shows Shift on as an ordinary (light) key.
                    (this as? ShiftKeyView)?.backgrounds = background to roundedButton(if (palette.actionKey != null) palette.key else palette.accent, dp(5))
                    // [LOCAL-ONLY] Polish: one-letter Shift on a light grey face, Caps Lock stays red.
                    palette.polish?.let { (this as? ShiftKeyView)?.onceBackground = roundedButton(it.shiftOnce, dp(5)) }
                })
                listOf("z", "x", "c", "v", "b", "n", "m")
                    .zip(listOf("'", "/", "-", "_", ":", ";", "?"))
                    .forEach { (key, symbol) -> row3.addView(buildEnglishCharKey(key, 1f, swipeSymbol = symbol)) }
                row3.addView(
                    keyboardKey("⌫", 1.5f, action = { englishDeleteBackward() }, repeatOnLongPress = true, repeatAction = { englishDeleteBackward() }).apply {
                        // [LOCAL-ONLY] Action key: the accent face with white text.
                        styleActionKey(this)
                    },
                )
                keys.addView(row3, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
            // [LOCAL-ONLY] Sub pages (DEV_SYNC 2026-12-11 重规划): same key slots,
            // values from SubPageKeys by the current full/half-width set.
            EnglishLayer.NUMBERS, EnglishLayer.SYMBOLS -> {
                val page = SubPageKeys.page(englishLayer == EnglishLayer.NUMBERS, subPageFullWidth())
                page.rows.forEachIndexed { i, row ->
                    if (i < 2) addEnglishCharRow(keys, row.keys, row.swipes) else addEnglishSymbolActionRow(keys, row.keys, row.swipes)
                }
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
            // [LOCAL-ONLY] On a sub page it returns to the current language's letters.
            when {
                onLetters -> "123"
                latinInputMode == LatinInputMode.PINYIN -> "← 拼音"
                else -> "← ABC"
            },
            1.5f,
            action = { handleEnglishBottomModeToggle() },
            swipeUpAction = if (onLetters) ({ commitEnglishChar(",") }) else null,
            swipePreview = if (onLetters) "," else null,
        ).apply {
            typeface = letterTypeface
            // [LOCAL-ONLY] The skin may set one size for every function key.
            textSize = skin.keyType?.functionSp ?: 18f
            background = roundedButton(functionKeyColor, dp(5))
            if (!onLetters) {
                textSize = 14f
                contentDescription = if (latinInputMode == LatinInputMode.PINYIN) ui("返回拼音", "Back to Pinyin") else ui("返回英文字母", "Back to ABC")
            }
        }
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
        // [LOCAL-ONLY] Long-press Space = the stroke panel's long-press 0: open the
        // Voice panel and start recording (拼音/EN has its own key).
        }, longPressDelayMs = 900L, longPressAction = { openVoicePanel(startRecording = true) }).apply {
            // [LOCAL-ONLY] Polish: Space one weight below the letters.
            typeface = if (palette.polish != null) KeyFont.regular(service) else letterTypeface
            // Same size as Return (17sp — keyboardKey()'s own special case
            // for that label), per real-device feedback.
            textSize = skin.keyType?.spaceSp ?: 17f
        }
        // [LOCAL-ONLY] Pinyin/English toggle as its own key, tap to switch. Shows
        // BOTH labels (拼音 on top, EN below, fixed positions); the current mode
        // is in the active color, the other in the hint color.
        val latinToggleKey = keyboardKey("", 1f, action = { toggleLatinInputMode() }).apply {
            val pinyinLabel = ui("拼音", "PY")
            val englishLabel = "EN"
            val hintText = "$pinyinLabel\n$englishLabel"
            val englishStart = hintText.length - englishLabel.length
            val activeColor = palette.latinType?.toggleActiveColor ?: palette.accentText
            val inactiveColor = hintColor
            val label = android.text.SpannableString(hintText).apply {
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
            typeface = KeyFont.bold(service)
            // [LOCAL-ONLY] A palette may size the two lines apart: the current
            // mode large and bold, the other small and regular, same order.
            // Spans go on [label] before it is set: TextView keeps its own
            // read-only copy, which must not be cast back and edited.
            palette.latinType?.let { type ->
                typeface = letterTypeface
                val pinyinActive = latinInputMode == LatinInputMode.PINYIN
                fun style(start: Int, end: Int, active: Boolean) {
                    label.setSpan(android.text.style.AbsoluteSizeSpan((if (active) type.toggleActiveSp else type.toggleInactiveSp).toInt(), true),
                        start, end, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (active) label.setSpan(android.text.style.StyleSpan(Typeface.BOLD), start, end, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                style(0, pinyinLabel.length, pinyinActive)
                style(englishStart, hintText.length, !pinyinActive)
            }
            text = label
            contentDescription = ui("切换拼音和英文", "Switch between Pinyin and English")
            background = roundedButton(functionKeyColor, dp(5))
        }
        // [LOCAL-ONLY] Symbol key. Letters: straight to the symbol page, swipe up
        // "。" (pinyin) / "." (EN), shown as a superscript. Number and symbol
        // pages: a full-width on/off switch, always labelled "全角", red while on.
        val fullNow = subPageFullWidth()
        val symbolLabel = when {
            !onLetters -> "全角"
            latinInputMode == LatinInputMode.ENGLISH -> "Sym"
            else -> "符"
        }
        val symbolSwipe = if (latinInputMode == LatinInputMode.PINYIN) "。" else "."
        val symbolButton = keyboardKey(
            symbolLabel,
            1f,
            action = { if (onLetters) handleEnglishSymbolKey() else toggleSubPageWidth() },
            swipeUpAction = if (onLetters) ({ commitEnglishChar(symbolSwipe) }) else null,
            swipePreview = if (onLetters) symbolSwipe else null,
        ).apply {
            textSize = skin.keyType?.functionSp ?: if (symbolLabel == "符") 18f else 15f
            if (!onLetters) textSize = 14f
            // [LOCAL-ONLY] Polish: Sym one weight below the letters, like Space ("符" keeps its weight).
            typeface = if (palette.polish != null && symbolLabel == "Sym") KeyFont.regular(service) else letterTypeface
            contentDescription = if (onLetters) ui("符号键盘", "Symbols") else ui(if (fullNow) "全角，已开启" else "全角，已关闭", if (fullNow) "Full width, on" else "Full width, off")
            background = roundedButton(functionKeyColor, dp(5))
            if (!onLetters && fullNow) styleActionKey(this)
        }
        val symbolKey = FrameLayout(this).apply {
            layoutParams = symbolButton.layoutParams
            symbolButton.layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
            addView(symbolButton)
            addView(
                TextView(service).apply {
                    text = symbolSwipe
                    visibility = if (onLetters) View.VISIBLE else View.GONE
                    textSize = SWIPE_SYMBOL_HINT_TEXT_SIZE_SP
                    gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
                    setTextColor(hintColor)
                    setPadding(0, dp(SWIPE_SYMBOL_HINT_TOP_PADDING_DP), 0, 0)
                    isClickable = false
                    // Above the key's own elevation, or the raised key would cover it.
                    translationZ = dp(10).toFloat()
                },
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP),
            )
        }
        val returnButton = keyboardKey("↵", 1.5f, action = {
            if (latinInputMode != LatinInputMode.PINYIN) finalizeEnglishComposingWord()
            sendEnterKey()
        }).apply {
            contentDescription = ui("回车", "Return")
            // Same cherry red as the stroke panel's own right-side action
            // rail (Color.rgb(153, 26, 40)), per product request; fixed
            // white text regardless of theme since keyboardKey()'s own
            // default text color reads poorly against red in light theme.
            styleActionKey(this)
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
                    val firstRowTop = if (skin.shape == KeyShape.SHADOWED) dp(2) else dp(1)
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
    internal fun addEnglishSymbolActionRow(parent: LinearLayout, middleKeys: List<String>, swipes: List<String>? = null): Unit = with(service) {
        val row = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER }
        // [LOCAL-ONLY] Numbers page: "符" (pinyin) / "#+=" (EN) to symbols; symbols page: "123" back.
        val toggleLabel = when {
            englishLayer == EnglishLayer.SYMBOLS -> "123"
            latinInputMode == LatinInputMode.PINYIN -> "符"
            else -> "#+="
        }
        row.addView(keyboardKey(toggleLabel, 1.5f, action = { handleEnglishRow3ModeToggle() }).apply {
            background = roundedButton(functionKeyColor, dp(5))
        })
        middleKeys.forEachIndexed { i, key -> row.addView(buildEnglishCharKey(key, 1f, swipeSymbol = swipes?.getOrNull(i))) }
        row.addView(
            keyboardKey("⌫", 1.5f, action = { englishDeleteBackward() }, repeatOnLongPress = true, repeatAction = { englishDeleteBackward() }).apply {
                styleActionKey(this)
            },
        )
        parent.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    /**
     * [LOCAL-ONLY] Temporary full/half-width choice on the number and symbol
     * pages; null = the language default (pinyin full, EN half). Kept while
     * moving between those two pages, dropped on returning to letters or
     * switching language.
     */
    private var subPageWidthOverride: Boolean? = null

    internal fun subPageFullWidth(): Boolean = subPageWidthOverride ?: (latinInputMode == LatinInputMode.PINYIN)

    private fun toggleSubPageWidth(): Unit = with(service) {
        subPageWidthOverride = !subPageFullWidth()
        refreshInputView()
    }

    /** Bottom-row toggle: always jumps straight to/from Letters, regardless of which of Numbers/Symbols was showing (matches iOS's own "ABC" key). */
    internal fun handleEnglishBottomModeToggle(): Unit = with(service) {
        englishLayer = if (englishLayer == EnglishLayer.LETTERS) EnglishLayer.NUMBERS else EnglishLayer.LETTERS
        if (englishLayer == EnglishLayer.LETTERS) subPageWidthOverride = null
        shiftState = ShiftState.OFF
        autoShift = false
        finalizeEnglishComposingWord()
        updateAutoShift(refresh = false)
        refreshInputView()
    }

    /** [LOCAL-ONLY] Bottom-row symbol key: Letters/Numbers -> Symbols, Symbols -> Letters. */
    internal fun handleEnglishSymbolKey(): Unit = with(service) {
        englishLayer = if (englishLayer == EnglishLayer.SYMBOLS) EnglishLayer.LETTERS else EnglishLayer.SYMBOLS
        if (englishLayer == EnglishLayer.LETTERS) subPageWidthOverride = null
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

    // [LOCAL-ONLY] The bundled key font for the letter grid and bottom row (see KeyFont).
    private val letterTypeface: Typeface by lazy { KeyFont.letter(service) }

    internal fun buildEnglishCharKey(baseChar: String, weight: Float, swipeSymbol: String? = null): View = with(service) {
        fun charFor(view: View): String = englishCharFor(view)
        val letterView = TextView(this).apply {
            textSize = palette.latinType?.letterSp ?: KeyFont.LETTER_TEXT_SIZE_SP
            typeface = letterTypeface
            gravity = android.view.Gravity.CENTER
            setTextColor(palette.keyText)
            isClickable = false
            // [LOCAL-ONLY] Baseline set from the cap height, not the font's
            // line box: capitals (and the ascenders of b/d/h/k/l) sit centred,
            // a little low so they clear the swipe-symbol hint above. A plain
            // translationY, so layout is untouched.
            includeFontPadding = false
            val metrics = paint.fontMetrics
            val capBounds = android.graphics.Rect().also { paint.getTextBounds("H", 0, 1, it) }
            translationY = (metrics.ascent + metrics.descent) / 2f + capBounds.height() / 2f + dp(4)
        }
        return FrameLayout(this).apply {
            tag = baseChar
            if (swipeSymbol != null) englishSwipeSymbols[this] = swipeSymbol
            letterView.text = charFor(this)
            if (baseChar.length == 1 && baseChar[0].isLetter()) englishLetterKeys += this to letterView
            // [LOCAL-ONLY] Polish: symbol keys (not letters, not digits) a step smaller and
            // optically placed — ink centred across the key, brackets on the cap line.
            val polish = palette.polish
            if (polish != null && baseChar.none { it.isLetterOrDigit() && it.code < 0x2E80 }) {
                letterView.textSize = (palette.latinType?.letterSp ?: KeyFont.LETTER_TEXT_SIZE_SP) - polish.symbolShrinkSp
                OpticalSymbol.attach(letterView, baseChar, sidePaddingPx = dp(5), maxShiftPx = dp(8), baseTranslationY = { tv: TextView ->
                    val m = tv.paint.fontMetrics
                    val cap = android.graphics.Rect().also { tv.paint.getTextBounds("H", 0, 1, it) }
                    (m.ascent + m.descent) / 2f + cap.height() / 2f + dp(4)
                })
            }
            addView(letterView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            // [LOCAL-ONLY] Polish: F/J homing bar on the letter layer, inside the face's lower part.
            val homingLight = polish?.homingLight
            val homingShadow = polish?.homingShadow
            if (homingLight != null && homingShadow != null && englishLayer == EnglishLayer.LETTERS && baseChar.lowercase() in setOf("f", "j")) {
                val depthPx = dp(palette.keyDepthDp ?: skin.keyDepthDp)
                addView(object : View(service) {
                    private val bar = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                    override fun onDraw(canvas: android.graphics.Canvas) {
                        val line = resources.displayMetrics.density
                        val half = width * 0.11f
                        val cx = width / 2f
                        // Low in the face, clear of the j descender.
                        val y = height - depthPx - dp(3).toFloat()
                        bar.strokeCap = android.graphics.Paint.Cap.ROUND
                        bar.strokeWidth = line
                        bar.color = homingShadow
                        canvas.drawLine(cx - half, y + line, cx + half, y + line, bar)
                        bar.color = homingLight
                        canvas.drawLine(cx - half, y, cx + half, y, bar)
                    }
                }.apply {
                    isClickable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            }
            if (swipeSymbol != null) {
                addView(
                    TextView(service).apply {
                        text = swipeSymbol
                        textSize = SWIPE_SYMBOL_HINT_TEXT_SIZE_SP
                        // [LOCAL-ONLY] Two-character hints (？！, ！！, ……) one step smaller and tighter.
                        if (swipeSymbol.length >= 2) {
                            textSize = SWIPE_SYMBOL_HINT_TEXT_SIZE_SP - 2f
                            letterSpacing = -0.04f
                        }
                        typeface = letterTypeface
                        gravity = android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
                        // Muted/secondary, not the same bright/near-black
                        // tone as the letter — a small top-corner hint
                        // should read as secondary at a glance, not
                        // compete with the actual letter for attention.
                        // (Tried matching the swipe-preview bubble's red
                        // here — read as less legible at this size than
                        // the plain gray, so reverted.)
                        setTextColor(hintColor)
                        setPadding(0, dp(SWIPE_SYMBOL_HINT_TOP_PADDING_DP), 0, 0)
                        isClickable = false
                    },
                    FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP),
                )
            }
            background = roundedButton(palette.key, dp(5))
            elevation = dp(skin.keyElevationDp).toFloat()
            translationZ = dp(skin.keyRestZDp).toFloat()
            if (polishPress) attachPolishPress(this)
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
                        // [LOCAL-ONLY] Polish keys sink (pressed state) instead of scaling.
                        if (polishPress) view.isPressed = true
                        else view.animate().scaleX(0.97f).scaleY(0.97f).translationZ(dp(skin.keyPressZDp).toFloat()).alpha(0.90f).setDuration(65L).start()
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
                        if (polishPress) view.isPressed = false
                        else view.animate().scaleX(1f).scaleY(1f).translationZ(0f).alpha(1f).setDuration(90L).start()
                        commitEnglishChar(if (swipeSymbol != null && swipePreviewShown) swipeSymbol else charFor(view))
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        keyPreviewOverlay?.hide()
                        if (polishPress) view.isPressed = false
                        else view.animate().scaleX(1f).scaleY(1f).translationZ(0f).alpha(1f).setDuration(90L).start()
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
        // Outer wrapper around the bar, so hiding it (see
        // updateEnglishCandidates()) when suggestions are off is one call.
        val wrapper = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        englishCandidateBarContainer = wrapper
        val container = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        // [LOCAL-ONLY] No lines above or below the row and no gap under it; the height they and the shorter row
        // give up goes to the key rows below (they fill the rest of the panel).
        wrapper.addView(container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(CANDIDATE_ROW_HEIGHT_DP)))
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
        container.addView(quickPaste.wrapCandidateRow(scroll) { row.childCount == 0 }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        val expandButton = StrokeActionView(
            this,
            if (palette.polish != null) "chevron-down" else "triangle-down",
            iconColor = tone(Color.rgb(180, 180, 180), Color.rgb(130, 130, 135)),
        ).apply {
            contentDescription = ui("展开更多候选", "Show more candidates")
            // [LOCAL-ONLY] Hidden but keeps its slot, so nothing in the row moves when it appears.
            visibility = View.INVISIBLE
            setOnClickListener { showCandidateOverlay(this) }
        }
        englishExpandCandidatesButton = expandButton
        container.addView(expandButton, LinearLayout.LayoutParams(dp(28), ViewGroup.LayoutParams.MATCH_PARENT))
        // Same idea as the stroke candidate row's own listener: only shown
        // once the candidates actually overflow the visible scroll width.
        scroll.viewTreeObserver.addOnGlobalLayoutListener {
            expandButton.visibility = if (row.width > scroll.width) View.VISIBLE else View.INVISIBLE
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
        if (candidates.isEmpty()) englishExpandCandidatesButton?.visibility = View.INVISIBLE
    }

    // [LOCAL-ONLY] Moved from OpenLessImeService: state and logic this panel owns.

    /** Drops the half-typed word, pending auto space/period and Rime composition. */
    internal fun resetComposition() {
        clearEnglishAutoText()
        englishComposingWord.clear()
        invalidateEnglishCandidates()
        rimePinyinController.clear()
        rimePinyinController.resetAssociationContext()
    }

    /** Switching to another panel: also back to the letters layer with Shift off. */
    internal fun resetForModeSwitch() {
        englishLayer = OpenLessImeService.EnglishLayer.LETTERS
        subPageWidthOverride = null
        resetComposition()
        shiftState = OpenLessImeService.ShiftState.OFF
        autoShift = false
        updateAutoShift(refresh = false)
    }

    /**
     * A new editor (after the saved modes were restored): fresh composition,
     * learning and commit hook for this field; number and password fields
     * open the English panel for this field only.
     */
    internal fun onEditorStart(attribute: android.view.inputmethod.EditorInfo?): Unit = with(service) {
        resetForNewInputSession()
        rimePinyinController.setLearningAllowed(personalizedLearningAllowed())
        rimePinyinController.bindCommit { text ->
            if (ImeLearningPolicy.isPassword(currentInputEditorInfo?.inputType ?: 0)) false
            else if (currentInputConnection?.commitText(text, 1) == true) {
                // Typing an offered association out by hand counts as picking it.
                if (personalizedLearningAllowed() && OpenLessAndroidPreferences.strokeUsageEnabled(this)) {
                    strokeController.phraseRepository.recordTypedContinuation(
                        rimePinyinController.associationLearning.advance(rimePinyinController.associationContext(), text),
                    )
                    TextUsageFrequency.of(this).recordTyped(text)
                } else {
                    rimePinyinController.associationLearning.reset()
                }
                rimePinyinController.recordCommittedText(text)
                performKeyHaptic()
                true
            } else false
        }
        if (ImeLearningPolicy.isPassword(attribute?.inputType ?: 0) ||
            ImeEditorFieldPolicy.prefersNumeric(attribute?.inputType ?: 0)) {
            // [LOCAL-ONLY, from mainline] Number / phone / date fields open the
            // 123 page. Only for this field: nothing is saved, the next field
            // restores the last panel (restoreInputMode / resetForNewInputSession).
            if (ImeEditorFieldPolicy.prefersNumeric(attribute?.inputType ?: 0)) englishLayer = EnglishLayer.NUMBERS
            inputMode = InputMode.ENGLISH
            latinInputMode = LatinInputMode.ENGLISH
        }
        renderEnglishCandidates(emptyList())
    }

    /** A new editor: letters layer; only an automatic capital (from the old field's sentence start) is dropped. */
    internal fun resetForNewInputSession() {
        englishLayer = OpenLessImeService.EnglishLayer.LETTERS
        subPageWidthOverride = null
        if (autoShift) shiftState = OpenLessImeService.ShiftState.OFF
        autoShift = false
        resetComposition()
    }
    internal var englishLayer = EnglishLayer.LETTERS
    // Persisted across sessions the same way inputMode is (see
    // restoreLatinInputMode()/saveLatinInputMode()); switched by the 拼音/EN
    // key (see buildKeyboardView()'s latinToggleKey).
    internal var latinInputMode = LatinInputMode.ENGLISH
    internal val rimePinyinController by lazy {
        RimePinyinController(service) { service.strokeController.phraseRepository.continuationsBlocking(it) }
    }
    // The word currently being typed on the English keyboard — appended to
    // per letter, trimmed per backspace, cleared at every word boundary
    // (space/return/punctuation/candidate tap/mode or panel switch). Never
    // touches currentInputConnection itself: every letter is still
    // committed immediately, same as before this feature: this buffer only
    // tracks what to re-query/replace for candidates.
    internal val englishComposingWord = StringBuilder()
    private var englishCandidateRow: LinearLayout? = null
    // The row+divider bar as a whole (shown/hidden together when the
    // suggestions setting is toggled) and its overflow "▼" button — see
    // latinPanel.buildEnglishCandidateBar().
    private var englishCandidateBarContainer: View? = null
    private var englishExpandCandidatesButton: View? = null
    private var englishCandidateQueryEpoch = 0L
    // Lazy, not eager: the base dictionary/trie only gets built the first
    // time the English keyboard is actually opened (see
    // EnglishCandidateProvider.ensureLoaded()), so switching to English
    // never pays for it until that mode is first used, and other modes
    // never pay for it at all. Held as the raw Lazy (not just its .value)
    // so onDestroy() below can skip shutdown() when it was never touched.
    internal val englishCandidateProviderLazy = lazy { EnglishCandidateProvider(service) }
    private val englishCandidateProvider get() = englishCandidateProviderLazy.value
    internal var shiftState = ShiftState.OFF
    // SHIFT_ONCE that updateAutoShift() turned on for a sentence start, as
    // opposed to the user's own Shift tap — only this kind is turned back off
    // when the caret leaves the sentence start.
    private var autoShift = false
    private var englishAutoSpace: EnglishEditAnchor? = null
    private var lastEnglishSpace: EnglishEditAnchor? = null
    private var lastEnglishSpaceAt = 0L
    // LETTERS layer's swipe-up-bearing keys (latinPanel.buildEnglishCharKey()'s
    // wrapper -> its symbol — row1's digits, row2's @#$%&-+(), row3's
    // :;'.,!?), so a swipe-armed drag can retarget across a row the same
    // way a plain tap-drag already retargets across letters. Cleared and
    // repopulated once per LETTERS render (see latinPanel.addEnglishCharRow()'s own
    // row1 call, which always runs first — row2/row3 add straight into
    // that same fresh map), since a shift toggle etc. throws the whole
    // view tree away via refreshInputView() and would otherwise leave
    // stale View keys behind.
    private val englishSwipeSymbols = HashMap<View, String>()
    // The letter keys and Shift key of the English panel on screen, so a
    // Shift change can relabel them in place (applyShiftState()) instead of
    // rebuilding the whole keyboard. Entries from an older panel are simply
    // no longer attached to the window and get skipped.
    private val englishLetterKeys = ArrayList<Pair<View, TextView>>()
    internal var englishShiftKey: ShiftKeyView? = null
    // Binding behind each reusable candidate view in englishCandidateRow —
    // see latinPanel.populateLatinCandidateRow().
    private val latinCandidateSlots = java.util.WeakHashMap<View, LatinCandidateSlot>()
    internal fun restoreLatinInputMode(): Unit = with(service) {
        latinInputMode = when (getSharedPreferences("openless_ime_ui", MODE_PRIVATE).getString("latin_input_mode", "english")) {
            "pinyin" -> LatinInputMode.PINYIN
            else -> LatinInputMode.ENGLISH
        }
    }
    private fun saveLatinInputMode(mode: LatinInputMode): Unit = with(service) {
        getSharedPreferences("openless_ime_ui", MODE_PRIVATE).edit()
            .putString("latin_input_mode", mode.name.lowercase())
            .apply()
    }
    /**
     * The 拼音/EN key's action (see buildKeyboardView()'s latinToggleKey).
     * Per the lite-pinyin plan's 2026-09-25 revision: switching modes never
     * saves a half-typed pinyin encoding (matches englishComposingWord's own
     * "clear, don't carry over" behavior at every other boundary), and never
     * commits anything on its own — only a candidate tap or the English
     * path's own commitEnglishChar() ever calls commitText().
     */
    private fun toggleLatinInputMode(): Unit = with(service) {
        englishComposingWord.clear()
        invalidateEnglishCandidates()
        rimePinyinController.clear()
        latinInputMode = latinInputMode.toggled()
        saveLatinInputMode(latinInputMode)
        // [LOCAL-ONLY] Stays on the current page; its character set follows the new language.
        subPageWidthOverride = null
        clearEnglishAutoText()
        refreshLatinCandidateBar()
        performKeyHaptic()
        updateAutoShift(refresh = false)
        refreshInputView()
    }
    /**
     * Populates/hides the shared candidate bar for whichever of
     * English/Pinyin mode is current — used both on a cold panel build and
     * right after toggleLatinInputMode() switches modes. Pinyin's own bar
     * visibility isn't gated by englishSuggestionsEnabled() (a separate,
     * English-word-completion-specific preference); its candidates are core
     * to the mode, not an optional suggestion feature.
     */
    private fun refreshLatinCandidateBar(): Unit = with(service) {
        if (latinInputMode == LatinInputMode.PINYIN) {
            rimePinyinController.refresh { renderPinyinCandidates(it) }
            englishCandidateBarContainer?.visibility = View.VISIBLE
        } else {
            updateEnglishCandidates()
        }
    }
    private fun cycleEnglishShift(): Unit = with(service) {
        // Cycles lowercase -> capitalize-next -> caps-lock -> lowercase. A
        // capital turned on for a sentence start goes straight back off: the
        // user tapping Shift there wants lowercase, not caps lock.
        shiftState = when {
            autoShift && shiftState == ShiftState.SHIFT_ONCE -> ShiftState.OFF
            shiftState == ShiftState.OFF -> ShiftState.SHIFT_ONCE
            shiftState == ShiftState.SHIFT_ONCE -> ShiftState.CAPS_LOCK
            else -> ShiftState.OFF
        }
        autoShift = false
        applyShiftState()
    }
    /**
     * [LOCAL-ONLY] Sentence-start automatic capitals are off (not the user's
     * typing habit). Upstream turned a one-shot Shift on at a sentence start
     * (EnglishAutoText.isSentenceStart); all that is left is dropping such an
     * automatic Shift should one still be set. The user's own Shift and caps
     * lock are never touched. Pass refresh = false when the caller rebuilds
     * the input view anyway.
     */
    internal fun updateAutoShift(refresh: Boolean = true): Unit = with(service) {
        if (!autoShift) return
        shiftState = ShiftState.OFF
        autoShift = false
        if (refresh) applyShiftState()
    }
    private fun englishEditAnchor(connection: android.view.inputmethod.InputConnection): EnglishEditAnchor? = with(service) {
        val extracted = connection.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0) ?: return null
        if (extracted.selectionStart < 0 || extracted.selectionStart != extracted.selectionEnd) return null
        return EnglishEditAnchor(connection, extracted.startOffset + extracted.selectionStart)
    }
    internal fun clearEnglishAutoText(): Unit = with(service) {
        englishAutoSpace = null
        lastEnglishSpace = null
        lastEnglishSpaceAt = 0L
    }
    internal fun invalidateEnglishAutoTextSelection(start: Int, end: Int): Unit = with(service) {
        if (start != end || start < 0) {
            clearEnglishAutoText()
            return
        }
        if (englishAutoSpace?.offset != start) englishAutoSpace = null
        if (lastEnglishSpace?.offset != start) {
            lastEnglishSpace = null
            lastEnglishSpaceAt = 0L
        }
    }
    /** Space on the English/pinyin keyboard; in English mode a second quick tap after a word turns "word " into "word. ". */
    private fun commitEnglishSpace(): Unit = with(service) {
        val connection = currentInputConnection ?: return
        val now = android.os.SystemClock.uptimeMillis()
        val position = englishEditAnchor(connection)
        val elapsed = now - lastEnglishSpaceAt
        val quickSecondTap = lastEnglishSpace != null && lastEnglishSpace == position &&
            elapsed >= 0L && elapsed < DOUBLE_SPACE_WINDOW_MS
        clearEnglishAutoText()
        if (quickSecondTap &&
            latinInputMode == LatinInputMode.ENGLISH &&
            !ImeLearningPolicy.isPassword(currentInputEditorInfo?.inputType ?: 0) &&
            EnglishAutoText.doubleSpaceMakesFullStop(connection.getTextBeforeCursor(2, 0) ?: "")
        ) {
            if (connection.deleteSurroundingText(1, 0)) connection.commitText(". ", 1)
            return
        }
        if (connection.commitText(" ", 1)) {
            lastEnglishSpace = englishEditAnchor(connection)
            lastEnglishSpaceAt = now
        }
    }
    /** Backspace on the English keyboard: same field edit as everywhere else, plus keeping englishComposingWord (and therefore the candidate bar) in sync. In Pinyin mode, deletes from the (never-committed) encoding instead — falls back to the normal field edit only once the encoding is already empty (plan 3.3: "编码为空时 Backspace 恢复现有普通删除"). */
    private fun englishDeleteBackward(): Unit = with(service) {
        if (latinInputMode == LatinInputMode.PINYIN) {
            rimePinyinController.backspace({ renderPinyinCandidates(it) }, {
                rimePinyinController.resetAssociationContext()
                deleteBackward()
            })
            return
        }
        clearEnglishAutoText()
        deleteBackward()
        if (englishComposingWord.isNotEmpty()) {
            englishComposingWord.deleteCharAt(englishComposingWord.length - 1)
        }
        updateEnglishCandidates()
    }
    private var pinyinEncodingLabel: TextView? = null
    /**
     * A single ABC/123/#+= character-emitting key with an iOS-style press
     * preview: a bubble above the key showing the character that will
     * actually be committed (respecting shift for letters), with an arrow
     * pointing at the key (KeyPreviewBubbleView, plain Canvas drawing — no
     * new dependency). Dragging onto a horizontally adjacent sibling in the
     * same row re-targets the preview and the eventual commit to that key
     * instead (a "sloppy key", same idea as most predictive keyboards).
     *
     * @param swipeSymbol Any key that has one — top-row digits (q..p ->
     *   1..0), row2's ~@#!%&*() and row3's '/-_:;? — swiping up commits
     *   this symbol instead of the letter, same interaction as the stroke
     *   panel's own swipe-up keys (see keyboardKey()'s swipeUpAction/
     *   swipePreview). Shown as a small standalone hint pinned to the very
     *   top of the key, NOT a second line of the letter's own text (that
     *   was the first version of this — a single TextView with "symbol\n
     *   letter" and block-centered gravity, which visibly shoved the
     *   letter down off-center by about half the hint line's height).
     *   Two independent views layered in a FrameLayout instead: the letter
     *   stays exactly where it always was, completely unaffected by
     *   whether a swipe-up hint exists at all.
     *
     *   This is a dedicated builder, not a keyboardKey() variant, precisely
     *   so none of this touch handling can affect any other panel's keys.
     */
    /** What a char key types right now: its base character, uppercased for a letter while Shift is on. */
    private fun englishCharFor(view: View): String = with(service) {
        val base = view.tag as? String ?: return ""
        return if (shiftState != ShiftState.OFF && base.length == 1 && base[0].isLetter()) base.uppercase() else base
    }
    /**
     * Shows the current shiftState on the English panel: relabels the letter
     * keys and redraws Shift in place. Typing already reads shiftState at the
     * moment of the tap (englishCharFor), so only the labels were stale —
     * rebuilding the whole keyboard for that ran on every sentence start and
     * every capital. Falls back to a rebuild when that panel isn't on screen.
     */
    internal fun applyShiftState(): Unit = with(service) {
        val keys = englishLetterKeys.filter { it.first.isAttachedToWindow }
        val shiftKey = englishShiftKey?.takeIf { it.isAttachedToWindow }
        if (keys.isEmpty() || shiftKey == null) {
            refreshInputView()
            return
        }
        keys.forEach { (key, letter) ->
            val char = englishCharFor(key)
            letter.text = char
            key.contentDescription = char
        }
        shiftKey.state = shiftState
    }
    internal fun commitEnglishChar(char: String): Unit = with(service) {
        if (char.isEmpty()) return
        if (latinInputMode == LatinInputMode.PINYIN && !ImeLearningPolicy.isPassword(currentInputEditorInfo?.inputType ?: 0)) {
            if (char.length == 1 && char[0].isLetter()) {
                // Never calls commitText() — a letter only feeds the
                // encoding buffer in Pinyin mode; see
                // RimePinyinController's own doc comment.
                rimePinyinController.appendLetter(char[0]) { renderPinyinCandidates(it) }
                consumeShiftOnce()
                return
            }
            rimePinyinController.insertLiteral(char) { renderPinyinCandidates(it) }
            return
        }
        val connection = currentInputConnection ?: return
        val replaceAutoSpace = englishAutoSpace != null && englishAutoSpace == englishEditAnchor(connection) &&
            EnglishAutoText.swallowsAutoSpace(char) && connection.getTextBeforeCursor(1, 0)?.toString() == " "
        clearEnglishAutoText()
        if (replaceAutoSpace) {
            if (!connection.deleteSurroundingText(1, 0) || !connection.commitText("$char ", 1)) return
            englishAutoSpace = englishEditAnchor(connection)
            finalizeEnglishComposingWord()
            consumeShiftOnce()
            return
        }
        if (!connection.commitText(char, 1)) return
        if (personalizedLearningAllowed() && char.length == 1 && char[0].isLetter()) {
            englishComposingWord.append(char.lowercase())
            updateEnglishCandidates()
        } else {
            // Digits/punctuation end whatever word was being tracked, same
            // as space/return already do — "it's" typed via the symbols
            // page still finalizes cleanly, just with no candidate query
            // benefit for that particular boundary.
            finalizeEnglishComposingWord()
        }
        consumeShiftOnce()
    }
    /** A one-shot capital (the user's or updateAutoShift()'s) is spent by the character just typed. */
    private fun consumeShiftOnce(): Unit = with(service) {
        if (shiftState != ShiftState.SHIFT_ONCE) return
        shiftState = ShiftState.OFF
        autoShift = false
        applyShiftState()
    }
    /** Ends the current word: records it for user-frequency learning (if long enough to be a real word) and clears the tracking buffer. */
    private fun finalizeEnglishComposingWord(): Unit = with(service) {
        if (englishComposingWord.isNotEmpty()) {
            val word = englishComposingWord.toString()
            if (personalizedLearningAllowed() && englishSuggestionsEnabled() && word.length >= 2) {
                englishCandidateProvider.recordCommit(word)
            }
            englishComposingWord.clear()
        }
        updateEnglishCandidates()
    }
    internal fun englishSuggestionsEnabled(): Boolean = with(service) {
        getSharedPreferences("openless_ime_ui", MODE_PRIVATE).getBoolean("english_suggestions_enabled", true)
    }
    /**
     * Re-queries EnglishCandidateProvider for the current englishComposingWord
     * prefix (or clears the bar if suggestions are off / nothing is being
     * typed) — called after every letter, backspace, and word boundary.
     * englishCandidateQueryEpoch discards a stale async result that comes
     * back after a faster subsequent keystroke already moved the prefix on.
     */
    /** Any result still on its way is stale; a lookup not yet started is dropped. */
    private fun invalidateEnglishCandidates() {
        englishCandidateQueryEpoch++
        if (englishCandidateProviderLazy.isInitialized()) englishCandidateProvider.cancelPendingQuery()
    }

    internal fun updateEnglishCandidates(): Unit = with(service) {
        val epoch = ++englishCandidateQueryEpoch
        if (englishCandidateRow == null) {
            if (englishCandidateProviderLazy.isInitialized()) englishCandidateProvider.cancelPendingQuery()
            return
        }
        if (!personalizedLearningAllowed() || !englishSuggestionsEnabled()) {
            if (englishCandidateProviderLazy.isInitialized()) englishCandidateProvider.cancelPendingQuery()
            renderEnglishCandidates(emptyList())
            englishCandidateBarContainer?.visibility = View.GONE
            return
        }
        englishCandidateBarContainer?.visibility = View.VISIBLE
        val prefix = englishComposingWord.toString()
        if (prefix.isEmpty()) {
            if (englishCandidateProviderLazy.isInitialized()) englishCandidateProvider.cancelPendingQuery()
            renderEnglishCandidates(emptyList())
            return
        }
        englishCandidateProvider.queryTopN(prefix, ENGLISH_CANDIDATE_QUERY_LIMIT) { results ->
            if (epoch == englishCandidateQueryEpoch) renderEnglishCandidates(results)
        }
    }
    internal fun renderEnglishCandidates(words: List<String>): Unit = with(service) {
        // [LOCAL-ONLY] Shown in the case they will be committed in: the typed
        // prefix as typed (He -> Hello, HE -> HELLO, McD -> McDonald).
        val typedPrefix = currentInputConnection?.let { typedPrefixInField(it, englishComposingWord.toString()) } ?: ""
        val capsLock = shiftState == ShiftState.CAPS_LOCK
        latinPanel.populateLatinCandidateRow(
            words.map { word ->
                LatinCandidate(EnglishAutoText.candidateText(word, typedPrefix, capsLock), longPress = { forgetEnglishCandidate(word) }) { selectEnglishCandidate(word) }
            },
        )
    }

    /** The field's own text for the word being typed (its real case), or "" if it no longer matches. */
    private fun typedPrefixInField(connection: android.view.inputmethod.InputConnection, typed: String): String {
        for (length in typed.length downTo 1) {
            val actual = connection.getTextBeforeCursor(length, 0)?.toString()
            if (actual != null && actual.equals(typed.takeLast(length), ignoreCase = true)) return actual
        }
        return ""
    }
    /**
     * Tapping a candidate replaces the just-typed prefix with the full word
     * plus a trailing space. Verifies the actual field content matches
     * englishComposingWord (trying progressively shorter suffixes, same
     * defensive technique as invalidateDictationResultIfTextChanged())
     * before deleting, rather than trusting the buffer's length blindly —
     * without this, any drift between the two left the old prefix letters
     * sitting in front of the inserted word instead of being replaced by it.
     */
    private fun selectEnglishCandidate(word: String): Unit = with(service) {
        if (!personalizedLearningAllowed()) return
        val connection = currentInputConnection ?: return
        val typed = englishComposingWord.toString()
        var typedPrefix = ""
        for (length in typed.length downTo 1) {
            val actual = connection.getTextBeforeCursor(length, 0)?.toString()
            if (actual != null && actual.equals(typed.takeLast(length), ignoreCase = true)) {
                typedPrefix = actual
                connection.deleteSurroundingText(length, 0)
                break
            }
        }
        val candidate = EnglishAutoText.candidateText(word, typedPrefix, shiftState == ShiftState.CAPS_LOCK)
        clearEnglishAutoText()
        if (!connection.commitText("$candidate ", 1)) return
        englishAutoSpace = englishEditAnchor(connection)
        englishCandidateProvider.recordCommit(word)
        englishComposingWord.clear()
        updateEnglishCandidates()
        performKeyHaptic()
    }
    /**
     * Long-press on an English candidate — only does anything for a word
     * the user's own typing taught this keyboard (see
     * EnglishCandidateProvider.isCustomWord()); the bundled base dictionary
     * isn't user-removable, so a long-press on one of those is a no-op
     * (silent, not an error toast — a base-dictionary word appearing in the
     * candidate row is completely ordinary, not something to explain away).
     */
    internal fun forgetEnglishCandidate(word: String): Unit = with(service) {
        if (!englishCandidateProvider.isCustomWord(word)) return
        englishCandidateProvider.forgetCustomWord(word)
        performKeyHaptic()
        OpenLessNativeNotice.makeText(this, ui("已移除“$word”", "Removed \"$word\""), Toast.LENGTH_SHORT).show()
        updateEnglishCandidates()
    }
    /**
     * Renders RimePinyinController's own candidate callback into the same
     * candidateItemView()/englishCandidateRow the English candidates use
     * (plan 5.3's Option B — see docs/pinyin-lite/phase-0-audit.md section
     * 4) — a non-clickable encoding label ("guo") is prepended when there's
     * a non-empty encoding, per phase-0 audit section 5, adding no new row
     * or container so the fixed 300dp panel height is never touched.
     */
    internal fun renderPinyinCandidates(candidates: List<String>): Unit = with(service) {
        latinPanel.populateLatinCandidateRow(
            candidates.map { char -> LatinCandidate(char, longPress = null) { selectPinyinCandidate(char) } },
            leadingLabel = rimePinyinController.currentEncodingAsTyped().takeIf { it.isNotEmpty() },
        )
    }
    /** Candidate tap is the ONLY way a pinyin candidate reaches the field — see toggleLatinInputMode()'s doc comment on why Space deliberately never does this. */
    private fun selectPinyinCandidate(char: String): Unit = with(service) {
        if (ImeLearningPolicy.isPassword(currentInputEditorInfo?.inputType ?: 0)) return
        rimePinyinController.selectCandidate(char) { renderPinyinCandidates(it) }
    }
    /**
     * Post-commit "what word comes next" suggestions — reuses
     * StrokeInputController's own phraseRepository instance (same ~220k-
     * entry index, same user-frequency store Stroke mode already tunes) so
     * a word committed via Pinyin can suggest a continuation the same way
     * Stroke's own commits do, and vice versa. Gated by the same
     * strokeAssociationEnabled preference Stroke's own refreshAssociations()
     * checks — this is explicitly the same feature, not a parallel one.
     */
    private fun refreshPinyinAssociations(): Unit = with(service) {
        if (!personalizedLearningAllowed() || !OpenLessAndroidPreferences.strokeAssociationEnabled(this)) {
            renderPinyinAssociations(emptyList())
            return
        }
        rimePinyinController.queryAssociations(strokeController.phraseRepository) { results ->
            // isEmpty(): guards against the case where the user already
            // started typing a fresh encoding by the time this async result
            // lands — associationEpoch alone only protects against a STALE
            // association query, not against a completely different
            // encoding query having taken over the candidate row since.
            if (latinInputMode == LatinInputMode.PINYIN && rimePinyinController.isEmpty()) renderPinyinAssociations(results)
        }
    }
    /** Same row/candidateItemView() machinery as renderPinyinCandidates(), but no encoding label (there's no in-progress encoding here) and suffix-based commit (see selectPinyinAssociation()) instead of committing the whole label — mirrors StrokeInputController.refreshAssociations() exactly. */
    internal fun renderPinyinAssociations(candidates: List<StrokePhraseRepository.Candidate>): Unit = with(service) {
        latinPanel.populateLatinCandidateRow(
            candidates.map { candidate -> LatinCandidate(outputScript(candidate.text), longPress = null) { selectPinyinAssociation(candidate) } },
        )
    }
    /**
     * Only the part of the association candidate not already on screen gets
     * committed — matches StrokeInputController.commitAssociation() exactly
     * (same StrokePhraseRepository.Candidate type). candidate.matchedPrefix
     * is always populated by StrokePhraseRepository.find() before a
     * candidate is ever returned from searchAsync(), so it's trusted
     * directly here rather than re-deriving the query context.
     */
    private fun selectPinyinAssociation(candidate: StrokePhraseRepository.Candidate): Unit = with(service) {
        if (isSensitiveField(currentInputEditorInfo) || !candidate.text.startsWith(candidate.matchedPrefix)) return
        val suffix = candidate.text.removePrefix(candidate.matchedPrefix)
        val connection = currentInputConnection ?: return
        if (suffix.isNotEmpty() && !connection.commitText(outputScript(suffix), 1)) return
        if (personalizedLearningAllowed() && OpenLessAndroidPreferences.strokeUsageEnabled(this)) {
            strokeController.phraseRepository.recordUsage(candidate.matchedPrefix, candidate.text)
        }
        rimePinyinController.recordCommittedText(suffix)
        performKeyHaptic()
        refreshPinyinAssociations()
    }
}

// The space selectEnglishCandidate() appended, still right before the
// caret: sentence punctuation typed next takes its place ("word, ").
internal data class EnglishEditAnchor(val connection: android.view.inputmethod.InputConnection, val offset: Int)

/** What a reusable candidate view in englishCandidateRow does when tapped, swapped on every reuse. */
internal class LatinCandidateSlot(val hasLongPress: Boolean) {
    var action: () -> Unit = {}
    var longPress: () -> Unit = {}
}

internal class LatinCandidate(val label: String, val longPress: (() -> Unit)?, val action: () -> Unit)
