package com.openless.app

import com.openless.app.OpenLessImeService.Companion.CLIP_KEY_HALF_GAP_DP
import com.openless.app.OpenLessImeService.Companion.CLIP_KEY_ROW_DP
import com.openless.app.OpenLessImeService.Companion.CLIP_ROW_DP
import com.openless.app.OpenLessImeService.Companion.CLIP_TEXT_KEY_SP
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
 * [LOCAL-ONLY] Clipboard panel (B2 layout), its menus and the clipboard history browser. Moved out of OpenLessImeService unchanged; each
 * function body runs with the service as receiver.
 */
internal class ClipboardPanel(private val service: OpenLessImeService) {
    /**
     * Sends a cursor-movement key. Left/right while clipboardSelectionMode
     * is on extend the selection directly via InputConnection.setSelection()
     * instead of a synthetic Shift+Arrow KeyEvent — many host apps (e.g.
     * WeCom) use a custom edit widget that never wires KeyEvent-driven
     * selection extension up to Android's built-in ArrowKeyMovementMethod,
     * so the Shift+Arrow approach silently did nothing there. setSelection()
     * talks to the same InputConnection API the rest of this IME already
     * relies on for text manipulation, so it works regardless of how the
     * host widget itself handles key events.
     */
    internal fun sendClipboardCursorKey(code: Int): Unit = with(service) {
        val connection = currentInputConnection ?: return
        if (clipboardSelectionMode) {
            extendClipboardSelection(connection, code)
            return
        }
        val now = android.os.SystemClock.uptimeMillis()
        connection.sendKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, code, 0))
        connection.sendKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, code, 0))
    }

    /**
     * [LOCAL-ONLY] Selection mode: moves the selection's free end by [code]
     * (left/right one char, up/down one logical line keeping the column,
     * home/end to the line's start/end) and applies it with setSelection(),
     * for the same host-widget reason as above. Lines are '\n'-separated
     * text lines, not the editor's visual wrapping, which the IME can't see.
     */
    internal fun extendClipboardSelection(connection: android.view.inputmethod.InputConnection, code: Int): Unit = with(service) {
        val request = android.view.inputmethod.ExtractedTextRequest().apply { hintMaxChars = 100_000 }
        val extracted = connection.getExtractedText(request, 0) ?: return
        val text = extracted.text?.toString() ?: return
        val offset = extracted.startOffset
        if (clipboardSelectionAnchor < 0) {
            val start = extracted.selectionStart.coerceAtLeast(0) + offset
            clipboardSelectionAnchor = start
            clipboardSelectionActive = start
        }
        var at = (clipboardSelectionActive - offset).coerceIn(0, text.length)
        val lineStart = text.lastIndexOf('\n', at - 1) + 1
        val lineEnd = text.indexOf('\n', at).let { if (it < 0) text.length else it }
        at = when (code) {
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> (at - 1).coerceAtLeast(0)
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> (at + 1).coerceAtMost(text.length)
            android.view.KeyEvent.KEYCODE_MOVE_HOME -> lineStart
            android.view.KeyEvent.KEYCODE_MOVE_END -> lineEnd
            android.view.KeyEvent.KEYCODE_DPAD_UP -> if (lineStart == 0) 0 else {
                val previousStart = text.lastIndexOf('\n', lineStart - 2) + 1
                minOf(previousStart + (at - lineStart), lineStart - 1)
            }
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (lineEnd >= text.length) text.length else {
                val nextStart = lineEnd + 1
                val nextEnd = text.indexOf('\n', nextStart).let { if (it < 0) text.length else it }
                minOf(nextStart + (at - lineStart), nextEnd)
            }
            else -> at
        }
        clipboardSelectionActive = at + offset
        connection.setSelection(
            minOf(clipboardSelectionAnchor, clipboardSelectionActive),
            maxOf(clipboardSelectionAnchor, clipboardSelectionActive),
        )
    }

    /**
     * [LOCAL-ONLY] Clipboard panel (B2 layout): header; a 2x6 key block split
     * into a text-editing half (全选 复制 退格 / 剪切 粘贴 选择) and a
     * cursor half (行首 ↑ 行尾 / ← ↓ →), "选择" sitting right next to "←";
     * a one-line history toolbar; then a full-width scrolling history list.
     * Colors and key faces come from the skin (palette / roundedButton()).
     */
    internal fun buildClipboardView(): View = with(service) {
        val root = SwipeModeContainer(this) { direction -> swipeInputMode(direction) }.apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, keyboardPanelHeightPx())
            minimumHeight = keyboardPanelHeightPx()
            setPadding(dp(8), dp(OpenLessImeService.PANEL_HEADER_TOP_DP), dp(8), dp(4))
            setBackgroundColor(palette.panel)
        }
        root.addView(buildVoiceHeader(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        })

        val selecting = clipboardSelectionMode
        fun clipKey(icon: String, label: String?, action: () -> Unit, rotation: Float = 0f, repeat: Boolean = false, active: Boolean = false, tint: Int? = null) =
            keyboardKey(
                label.orEmpty(), 1f, action = action,
                repeatOnLongPress = repeat, repeatAction = if (repeat) action else null,
                clipIconCode = icon, graphicRotation = rotation,
                graphicIconColor = if (active) actionTextColor else tint ?: palette.keyText,
            ).apply {
                if (active) background = roundedButton(actionKeyColor, dp(5))
                contentDescription = label ?: icon
                attachPressScale(this)
            }
        // Editing keys are text-only (labels as in the previous panel): icons
        // for copy/cut/paste/select read poorly, and one text line keeps rows short.
        val mediumTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        fun textKey(label: String, action: () -> Unit, active: Boolean = false) =
            keyboardKey(label, 1f, action = action).apply {
                textSize = CLIP_TEXT_KEY_SP
                typeface = mediumTypeface
                setTextColor(if (active) actionTextColor else palette.keyText)
                if (active) background = roundedButton(actionKeyColor, dp(5))
                attachPressScale(this)
            }
        fun group(rows: List<List<View>>): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            rows.forEach { keys ->
                val row = LinearLayout(service)
                keys.forEach { key ->
                    row.addView(key, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        setMargins(dp(CLIP_KEY_HALF_GAP_DP), dp(CLIP_KEY_HALF_GAP_DP), dp(CLIP_KEY_HALF_GAP_DP), dp(CLIP_KEY_HALF_GAP_DP))
                    })
                }
                addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(CLIP_KEY_ROW_DP)))
            }
        }
        val connection = { currentInputConnection }
        val editing = group(listOf(
            listOf(
                textKey(ui("全选", "Select"), { connection()?.performContextMenuAction(android.R.id.selectAll) }),
                textKey(ui("复制", "Copy"), { connection()?.performContextMenuAction(android.R.id.copy) }),
                // Action key: the skin's accent face (Cherry red in Cherry Classic), icon only, as before.
                clipKey("backspace", null, { deleteBackward() }, repeat = true, active = true).apply {
                    contentDescription = ui("退格", "Delete")
                },
            ),
            listOf(
                textKey(ui("剪切", "Cut"), { connection()?.performContextMenuAction(android.R.id.cut) }),
                textKey(ui("粘贴", "Paste"), { connection()?.performContextMenuAction(android.R.id.paste) }),
                // Toggle: arrows/行首/行尾 extend the selection while on.
                textKey(ui("选择", "Range"), {
                    clipboardSelectionMode = !clipboardSelectionMode
                    clipboardSelectionAnchor = -1
                    clipboardSelectionActive = -1
                    refreshInputView()
                }, active = selecting),
            ),
        ))
        // While selecting, the cursor keys take the accent text color as a hint.
        val arrowTint = if (selecting) palette.accentText else palette.keyText
        fun cursorKey(icon: String, code: Int, rotation: Float = 0f) =
            clipKey(icon, null, { sendClipboardCursorKey(code) }, rotation = rotation, repeat = true, tint = arrowTint)
        // Home/End as text (the keyboard key names, same in both UI languages).
        fun lineEndKey(label: String, code: Int) =
            keyboardKey(label, 1f, action = { sendClipboardCursorKey(code) }).apply {
                textSize = CLIP_TEXT_KEY_SP - 2f
                typeface = mediumTypeface
                setTextColor(arrowTint)
                attachPressScale(this)
            }
        val cursor = group(listOf(
            listOf(
                lineEndKey("Home", android.view.KeyEvent.KEYCODE_MOVE_HOME),
                cursorKey("dir", android.view.KeyEvent.KEYCODE_DPAD_UP),
                lineEndKey("End", android.view.KeyEvent.KEYCODE_MOVE_END),
            ),
            listOf(
                cursorKey("dir", android.view.KeyEvent.KEYCODE_DPAD_LEFT, 270f),
                cursorKey("dir", android.view.KeyEvent.KEYCODE_DPAD_DOWN, 180f),
                cursorKey("dir", android.view.KeyEvent.KEYCODE_DPAD_RIGHT, 90f),
            ),
        ))
        val keyBlock = LinearLayout(this)
        // [LOCAL-ONLY] Group gap = 2 x key half gap (4dp) + 12dp = 16dp, so the
        // editing group and the cursor group read as two separate blocks.
        keyBlock.addView(editing, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        keyBlock.addView(cursor, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
        root.addView(keyBlock, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })

        // History tools as a vertical icon column left of the list (was a toolbar
        // row above it; the row's height now shows one more entry):
        // 历史记录 / 收藏 filter, history edit (old "历史编辑" key), more.
        val tools = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun toolIcon(icon: String, description: String, color: Int = panelTextColor) =
            ClipIconKeyView(this, icon, null, color, iconSizeDp = 18f).apply {
                contentDescription = description
                isClickable = true
            }
        fun filterIcon(icon: String, description: String, favoritesOnly: Boolean) =
            toolIcon(icon, description, if (clipboardFavoritesOnly == favoritesOnly) palette.accentText else palette.muted).apply {
                // [LOCAL-ONLY] Polish: a low-contrast backing behind the selected filter.
                palette.polish?.takeIf { clipboardFavoritesOnly == favoritesOnly }?.let {
                    background = android.graphics.drawable.InsetDrawable(
                        GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(it.sideSelected) },
                        dp(4), dp(3), dp(4), dp(3),
                    )
                }
                setOnClickListener {
                    if (clipboardFavoritesOnly != favoritesOnly) {
                        clipboardFavoritesOnly = favoritesOnly
                        refreshInputView()
                    }
                }
            }
        val toolParams = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) }
        tools.addView(filterIcon("clock", ui("历史记录", "History"), false), toolParams())
        tools.addView(filterIcon("star", ui("收藏", "Favorites"), true), toolParams())
        tools.addView(toolIcon("pencil", ui("历史编辑", "History edit")).apply {
            setOnClickListener {
                clipboardHistoryMode = true
                refreshInputView()
            }
            setOnLongClickListener {
                openDictationEditDraft(requireSelection = true)
                true
            }
        }, toolParams())
        tools.addView(toolIcon("dots-h", ui("更多", "More")).apply {
            setOnClickListener { anchor ->
                showClipMenu(anchor, listOf(
                    ui("编辑草稿", "Edit draft") to { openDictationEditDraft(requireSelection = true) },
                    ui("清空历史（保留收藏）", "Clear history (keep favorites)") to {
                        OpenLessClipboardHistory.clearNonFavorites(service)
                        refreshInputView()
                    },
                ))
            }
        }, toolParams())

        // Full-width single-column history list.
        val entries = OpenLessClipboardHistory.load(this).distinctBy { it.text }
            .let { all -> if (clipboardFavoritesOnly) all.filter { it.favorite } else all }
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (entries.isEmpty()) {
            list.addView(TextView(this).apply {
                text = if (clipboardFavoritesOnly) ui("暂无收藏", "No favorites yet") else ui("暂无粘贴板记录", "No clipboard history yet")
                textSize = 14f
                setTextColor(palette.muted)
                gravity = android.view.Gravity.CENTER
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(CLIP_ROW_DP)))
        }
        entries.forEach { entry ->
            val row = LinearLayout(this).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(palette.listItem ?: palette.key)
                }
                isClickable = true
                setOnClickListener {
                    currentInputConnection?.commitText(entry.text, 1)
                    OpenLessClipboardHistory.recordCopy(service, entry.text)
                    refreshInputView()
                }
            }
            val typeIcon = when {
                entry.favorite -> "pin"
                OpenLessClipboardHistory.categoryOf(entry.text) == OpenLessClipboardHistory.Category.LINK -> "link"
                else -> "doc"
            }
            row.addView(ClipIconKeyView(this, typeIcon, null, palette.muted, iconSizeDp = 15f),
                LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.MATCH_PARENT))
            row.addView(TextView(this).apply {
                text = entry.text.replace('\n', ' ')
                textSize = 15f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(palette.keyText)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            // [LOCAL-ONLY] Polish: a quieter "⋮" that brightens while pressed.
            row.addView(ClipIconKeyView(this, "dots-v", null, palette.polish?.clipMenuIcon ?: palette.keyText, iconSizeDp = 16f,
                pressedColor = palette.polish?.let { palette.keyText }).apply {
                contentDescription = ui("更多操作", "More actions")
                isClickable = true
                setOnClickListener { anchor -> showClipEntryMenu(anchor, entry) }
            }, LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.MATCH_PARENT))
            list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(CLIP_ROW_DP)).apply {
                bottomMargin = dp(4)
            })
        }
        val scroll = object : android.widget.ScrollView(this) {
            // Keep vertical drags for the list rather than the panel's swipe-to-dismiss.
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
                return super.onInterceptTouchEvent(ev)
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val historyArea = LinearLayout(this)
        historyArea.addView(tools, LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.MATCH_PARENT).apply { marginEnd = dp(4) })
        historyArea.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(historyArea, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(4)
            marginStart = dp(CLIP_KEY_HALF_GAP_DP)
            marginEnd = dp(CLIP_KEY_HALF_GAP_DP)
        })
        return root
    }

    /** [LOCAL-ONLY] Per-entry "⋮" menu: the same actions the history browser offers by swiping. */
    internal fun showClipEntryMenu(anchor: View, entry: ClipboardEntry): Unit = with(service) {
        val inDictionary = runCatching {
            val array = org.json.JSONArray(OpenLessNative.nativeVocabularyPhrases())
            (0 until array.length()).any { array.getString(it) == entry.text }
        }.getOrDefault(false)
        showClipMenu(anchor, listOf(
            (if (entry.favorite) ui("取消收藏", "Remove favorite") else ui("加入收藏", "Add to favorites")) to {
                OpenLessClipboardHistory.toggleFavorite(this, entry.text)
                refreshInputView()
            },
            (if (inDictionary) ui("移出词典", "Remove from dictionary") else ui("加入词典", "Add to dictionary")) to {
                if (inDictionary) OpenLessNative.nativeRemoveVocabularyWord(entry.text)
                else runNativeAction("加入词典") { OpenLessNative.nativeAddVocabularyWord(entry.text) }
                refreshInputView()
            },
            ui("删除", "Delete") to {
                OpenLessClipboardHistory.delete(this, entry.text)
                refreshInputView()
            },
        ))
    }

    /** [LOCAL-ONLY] A small popup list anchored to [anchor], drawn with the skin's colors. */
    internal fun showClipMenu(anchor: View, items: List<Pair<String, () -> Unit>>): Unit = with(service) {
        var popup: android.widget.PopupWindow? = null
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(palette.key)
                setStroke(dp(1), palette.divider)
            }
        }
        items.forEach { (label, action) ->
            content.addView(TextView(this).apply {
                text = label
                textSize = 15f
                setTextColor(palette.keyText)
                setPadding(dp(16), dp(10), dp(20), dp(10))
                setOnClickListener {
                    popup?.dismiss()
                    action()
                }
            })
        }
        popup = android.widget.PopupWindow(content, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            elevation = dp(8).toFloat()
            showAsDropDown(anchor, 0, 0, android.view.Gravity.END)
        }
    }

    /**
     * Clipboard history browser: category tabs (全部/最近/文本/数字/链接) over a
     * scrollable list of past clips. Tapping an entry commits it to the field
     * and bumps it back to the front of the history, then returns to the
     * direction-pad panel.
     */
    internal fun buildClipboardHistoryView(): View = with(service) {
        // Assigned once `scroll` itself is built, further down — captured
        // by reference here so SwipeModeContainer's verticalDismissAllowed
        // lambda reads whatever scroll position exists at actual touch
        // time (the lambda only ever runs from a real user gesture, well
        // after this whole view is fully constructed).
        var historyScroll: android.widget.ScrollView? = null
        // Rows handle their own left/right swipe (favorite / correction
        // rule); the panel-switch swipe would otherwise compete for the
        // exact same gesture. A downward drag only dismisses the keyboard
        // once the list below is already scrolled to its own top — per
        // user request, so scrolling up through history doesn't get
        // mistaken for "swipe down to hide" partway through.
        val root = SwipeModeContainer(
            this,
            horizontalSwipeEnabled = false,
            verticalDismissAllowed = { (historyScroll?.scrollY ?: 0) == 0 },
        ) { direction -> swipeInputMode(direction) }.apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, keyboardPanelHeightPx())
            minimumHeight = keyboardPanelHeightPx()
            setPadding(dp(16), dp(OpenLessImeService.PANEL_HEADER_TOP_DP), dp(16), dp(8))
            setBackgroundColor(palette.panel)
            clipChildren = false
            clipToPadding = false
        }
        root.addView(buildVoiceHeader(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38)))
        root.addView(buildDivider(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(6)
        })

        val tabsRow = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        val tabs = listOf(
            OpenLessClipboardHistory.Category.ALL to ui("全部", "All"),
            OpenLessClipboardHistory.Category.RECENT to ui("最近", "Recent"),
            OpenLessClipboardHistory.Category.TEXT to ui("文本", "Text"),
            OpenLessClipboardHistory.Category.NUMBER to ui("数字", "Number"),
            OpenLessClipboardHistory.Category.LINK to ui("链接", "Link"),
        )
        tabs.forEach { (category, label) ->
            val selected = category == clipboardHistoryCategory
            tabsRow.addView(TextView(this).apply {
                text = label
                textSize = 14f
                gravity = android.view.Gravity.CENTER
                setTextColor(if (selected) palette.accent else palette.muted)
                if (englishUi) {
                    typeface = Typeface.create("sans-serif-medium", if (selected) Typeface.BOLD else Typeface.NORMAL)
                } else {
                    setTypeface(typeface, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                }
                setOnClickListener {
                    clipboardHistoryCategory = category
                    refreshInputView()
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
        // Not a category filter like the five tabs above — an action:
        // deletes every non-favorited history entry outright (favorites are
        // kept). Never shows "selected" styling since it isn't one of
        // clipboardHistoryCategory's own values. No confirmation step per
        // the request as given; only this app's own local history is
        // affected, not anything external.
        tabsRow.addView(TextView(this).apply {
            text = ui("清空", "Clear")
            textSize = 14f
            gravity = android.view.Gravity.CENTER
            setTextColor(palette.muted)
            if (englishUi) {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            setOnClickListener {
                OpenLessClipboardHistory.clearNonFavorites(service)
                refreshInputView()
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        tabsRow.addView(flatCircleButton("✕", 26, ui("关闭粘贴板", "Close clipboard")) {
            clipboardHistoryMode = false
            refreshInputView()
        }, LinearLayout.LayoutParams(dp(30), dp(30)))
        root.addView(tabsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)).apply {
            topMargin = dp(8)
        })

        root.addView(buildDivider(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(6)
            bottomMargin = dp(6)
        })

        val listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val entries = OpenLessClipboardHistory.filter(OpenLessClipboardHistory.load(this), clipboardHistoryCategory)
        // The Dictionary lives in the Rust backend (CORE_BACKEND), which is
        // only registered once mobile_runtime::run()'s setup() has actually
        // executed — not guaranteed just because the IME is showing. Without
        // this, nativeVocabularyPhrases()/nativeAddVocabularyWord() below
        // silently no-op against an unregistered backend: the star-like icon
        // never appears and the swipe zone's "add" never takes, with no
        // visible error either place.
        ensureBackendReady()
        // Fetched once per panel build, not per row: a native round trip
        // per row would be wasted work when a single JSON snapshot already
        // answers "is this text already in the dictionary" for all of them.
        val vocabularyPhrases: Set<String> = try {
            val array = org.json.JSONArray(OpenLessNative.nativeVocabularyPhrases())
            (0 until array.length()).mapTo(mutableSetOf()) { array.getString(it) }
        } catch (error: Exception) {
            emptySet()
        }
        if (entries.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = ui("暂无粘贴板记录", "No clipboard history yet")
                textSize = 14f
                if (englishUi) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = android.view.Gravity.CENTER
                setTextColor(palette.muted)
                setPadding(0, dp(20), 0, 0)
            })
        } else {
            entries.forEachIndexed { index, entry ->
                // Two fixed-width zones behind the row, revealed left-to-right
                // as it's dragged right: favorite first, delete beyond it. A
                // third zone behind the row's end, revealed right-to-left as
                // it's dragged left, toggles a correction rule for this text.
                val entryWrapper = FrameLayout(this)
                val zoneWidth = dp(88)
                val revealRow = LinearLayout(this)
                val favoriteZone = TextView(this).apply {
                    textSize = 13f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    gravity = android.view.Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.rgb(181, 136, 32))
                    setPadding(dp(6), 0, dp(6), 0)
                }
                val deleteZone = TextView(this).apply {
                    text = ui("删除", "Delete")
                    textSize = 13f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    gravity = android.view.Gravity.CENTER
                    setTextColor(actionTextColor)
                    setBackgroundColor(palette.accent)
                    setPadding(dp(6), 0, dp(6), 0)
                }
                revealRow.addView(favoriteZone, LinearLayout.LayoutParams(zoneWidth, ViewGroup.LayoutParams.MATCH_PARENT))
                revealRow.addView(deleteZone, LinearLayout.LayoutParams(zoneWidth, ViewGroup.LayoutParams.MATCH_PARENT))
                entryWrapper.addView(revealRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
                val correctionZone = TextView(this).apply {
                    textSize = 13f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    gravity = android.view.Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.rgb(46, 108, 168))
                    setPadding(dp(6), 0, dp(6), 0)
                }
                entryWrapper.addView(
                    correctionZone,
                    FrameLayout.LayoutParams(zoneWidth, ViewGroup.LayoutParams.MATCH_PARENT, android.view.Gravity.END),
                )

                val row = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
                val star = TextView(this).apply {
                    text = if (entry.favorite) "★" else "☆"
                    textSize = 14f
                    setTextColor(
                        if (entry.favorite) palette.accent else palette.muted,
                    )
                }
                row.addView(star, LinearLayout.LayoutParams(dp(22), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
                row.addView(
                    TextView(this).apply {
                        text = entry.text
                        textSize = 14f
                        setTextColor(panelTextColor)
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                // After the weighted text view, not before it, so this lands
                // at the row's far right edge instead of crowding the star.
                if (vocabularyPhrases.contains(entry.text)) {
                    row.addView(
                        TextView(this).apply {
                            text = "✎"
                            textSize = 13f
                            setTextColor(Color.rgb(90, 156, 224))
                        },
                        LinearLayout.LayoutParams(dp(16), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(4) },
                    )
                }
                // Plain flat row — no keycap-style background/press effect —
                // but still opaque, so it fully hides the reveal zones until dragged.
                row.setPadding(dp(12), dp(10), dp(12), dp(10))
                row.setBackgroundColor(palette.panel)
                entryWrapper.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                var suppressRowClick = false
                row.setOnClickListener {
                    if (suppressRowClick) {
                        suppressRowClick = false
                        return@setOnClickListener
                    }
                    currentInputConnection?.commitText(entry.text, 1)
                    OpenLessClipboardHistory.recordCopy(service, entry.text)
                    clipboardHistoryMode = false
                    refreshInputView()
                }
                attachClipboardRowSwipe(
                    row = row,
                    zoneWidth = zoneWidth,
                    favoriteZone = favoriteZone,
                    correctionZone = correctionZone,
                    isFavorite = { entry.favorite },
                    hasCorrectionRule = { vocabularyPhrases.contains(entry.text) },
                    addLabel = ui("加入收藏", "Add"),
                    removeLabel = ui("取消收藏", "Remove"),
                    addCorrectionLabel = ui("加入词典", "Add to dictionary"),
                    removeCorrectionLabel = ui("移出词典", "Remove from dictionary"),
                    onSuppressClick = { suppressRowClick = true },
                    onToggleFavorite = {
                        OpenLessClipboardHistory.toggleFavorite(this, entry.text)
                        refreshInputView()
                    },
                    onDelete = {
                        OpenLessClipboardHistory.delete(this, entry.text)
                        refreshInputView()
                    },
                    onAddCorrection = {
                        runNativeAction("加入词典") { OpenLessNative.nativeAddVocabularyWord(entry.text) }
                        refreshInputView()
                    },
                    onRemoveCorrection = {
                        OpenLessNative.nativeRemoveVocabularyWord(entry.text)
                        refreshInputView()
                    },
                )
                listContainer.addView(entryWrapper, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                if (index < entries.lastIndex) {
                    listContainer.addView(buildDivider(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
                }
            }
        }
        val scroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(listContainer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        historyScroll = scroll
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    /**
     * Left/right swipe on one clipboard history row: the row itself tracks
     * the finger 1:1 via translationX, revealing fixed-width zones behind it
     * — favorite then delete to the right as it's dragged right, a single
     * correction-rule zone to the left as it's dragged left — each clamped
     * so the drag can't pull the row past its own side's zone width(s).
     * Releasing inside a zone commits that zone's action; releasing short
     * of it just springs the row back with no effect, on either side.
     *
     * Uses rawX/rawY, not the view-local x/y: once translationX starts
     * moving the row mid-gesture, view-local coordinates from the same
     * ongoing touch stream are reported relative to the view's shifting
     * transform and drift, while raw screen coordinates stay stable for the
     * whole gesture.
     *
     * onSuppressClick runs synchronously inside this same ACTION_UP handling
     * — not deferred — because the row's own click (paste + close panel)
     * gets evaluated by the View's default onTouchEvent immediately after
     * this listener returns, within the very same event. Deferring the
     * suppress flag (as a first cut of this did, bundled inside the action
     * callback) let that stale click fire first: it pasted the row's text,
     * reordered it to the front via recordCopy(), and closed back to the
     * main clipboard view — exactly the "jumps back / reorders" symptom.
     * onToggleFavorite/onDelete/onAddCorrection/onRemoveCorrection can still
     * be posted, since only *those* (which rebuild the whole panel) need to
     * avoid the panel flickering mid-gesture.
     *
     * The panel's own SwipeModeContainer has `horizontalSwipeEnabled = false`
     * for this sub-panel specifically, so there is no competing ancestor
     * gesture to race against here — recognizing the drag on ACTION_MOVE and
     * calling requestDisallowInterceptTouchEvent is enough to keep the
     * ScrollView from also treating it as a scroll attempt.
     */
    internal fun attachClipboardRowSwipe(
        row: View,
        zoneWidth: Int,
        favoriteZone: TextView,
        correctionZone: TextView,
        isFavorite: () -> Boolean,
        hasCorrectionRule: () -> Boolean,
        addLabel: String,
        removeLabel: String,
        addCorrectionLabel: String,
        removeCorrectionLabel: String,
        onSuppressClick: () -> Unit,
        onToggleFavorite: () -> Unit,
        onDelete: () -> Unit,
        onAddCorrection: () -> Unit,
        onRemoveCorrection: () -> Unit,
    ): Unit = with(service) {
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        val maxDragRight = zoneWidth * 2f
        val maxDragLeft = zoneWidth.toFloat()
        var startRawX = 0f
        var startRawY = 0f
        var horizontalDrag = false
        row.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    horizontalDrag = false
                    favoriteZone.text = if (isFavorite()) removeLabel else addLabel
                    correctionZone.text = if (hasCorrectionRule()) removeCorrectionLabel else addCorrectionLabel
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startRawX
                    val dy = event.rawY - startRawY
                    if (!horizontalDrag && kotlin.math.abs(dx) > touchSlop && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f) {
                        horizontalDrag = true
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (horizontalDrag) view.translationX = dx.coerceIn(-maxDragLeft, maxDragRight)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (horizontalDrag) {
                        val dx = event.rawX - startRawX
                        if (dx > 0f) {
                            val clamped = dx.coerceIn(0f, maxDragRight)
                            when {
                                clamped >= maxDragRight -> {
                                    onSuppressClick()
                                    view.post { onDelete() }
                                }
                                clamped >= zoneWidth -> {
                                    onSuppressClick()
                                    view.post { onToggleFavorite() }
                                }
                            }
                        } else if (dx < 0f) {
                            val clamped = dx.coerceIn(-maxDragLeft, 0f)
                            // Only past the full zone width — the label is
                            // fully revealed by then — does releasing commit
                            // anything; short of that just springs back.
                            if (clamped <= -zoneWidth) {
                                onSuppressClick()
                                if (hasCorrectionRule()) {
                                    view.post { onRemoveCorrection() }
                                } else {
                                    view.post { onAddCorrection() }
                                }
                            }
                        }
                        view.animate().translationX(0f).setDuration(150L).start()
                    }
                    horizontalDrag = false
                }
            }
            // Never consumed: a plain tap (no horizontal drag recognized)
            // still needs to fall through to the row's own click listener.
            false
        }
    }

    // [LOCAL-ONLY] Moved from OpenLessImeService: state and logic this panel owns.

    /** Ends a selection in progress; the next one starts from wherever the cursor is then. */
    internal fun resetSelection() {
        clipboardSelectionMode = false
        clipboardSelectionAnchor = -1
        clipboardSelectionActive = -1
    }

    /** Switching to another panel: also back to the main clipboard view, all categories. */
    internal fun resetForModeSwitch() {
        resetSelection()
        clipboardHistoryMode = false
        clipboardHistoryCategory = OpenLessClipboardHistory.Category.ALL
    }
    // Clipboard panel state: whether ← → ↑ ↓ extend the selection (like
    // holding Shift on a physical keyboard) instead of just moving the
    // cursor, whether the history browser sub-panel is showing instead of
    // the direction-pad grid, and which category tab is selected there.
    private var clipboardSelectionMode = false
    // The fixed end and the moving end of the in-progress selection, set the
    // first time an arrow key is pressed after the "选择" (Select) key turns
    // on; cleared
    // whenever selection mode turns off so the next selection starts fresh
    // from wherever the cursor happens to be then.
    private var clipboardSelectionAnchor = -1
    private var clipboardSelectionActive = -1
    internal var clipboardHistoryMode = false
    /** [LOCAL-ONLY] Clipboard panel list shows favorites only ("收藏" tab). */
    private var clipboardFavoritesOnly = false
    private var clipboardHistoryCategory = OpenLessClipboardHistory.Category.ALL
}
