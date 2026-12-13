package com.openless.app

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.openless.app.OpenLessImeService.InputMode

/**
 * [LOCAL-ONLY] The draft bar: a text box above the keyboard where a cloud-note
 * dictation is reviewed, or a dictation result / selection is edited before it
 * replaces the original in the host field. Moved out of OpenLessImeService
 * unchanged; each function body runs with the service as receiver, and the
 * draft's own state lives here.
 */
internal class ImeDraftBar(private val service: OpenLessImeService) {
    /** True while the bar is up (the draft box then owns currentInputConnection). */
    val isOpen: Boolean get() = draftEdit != null

    /**
     * The draft box's connection, created once per draft; null (never the host's)
     * if the box cannot give one. Only called while [isOpen].
     */
    fun inputConnection(): android.view.inputmethod.InputConnection? {
        val edit = draftEdit ?: return null
        draftConnection?.let { return it }
        val base = edit.onCreateInputConnection(EditorInfo()) ?: return null
        return DraftConnection(base, edit).also { draftConnection = it }
    }

    /** A new recording started: an in-flight cloud-note submit must no longer close or disable this draft. */
    fun onDictationStarted() {
        if (!draftSubmitting) return
        draftSubmitting = false
        showDraftMessage(service.ui("新的听写已开始", "New dictation started"), isError = false)
    }

    /** What Confirm does with the text in the draft bar. */
    internal enum class DraftPurpose {
        /** Post it to the Cloud notes webhook. */
        CLOUD_NOTE,
        /** Write it back into the host field, over the text it was opened with. */
        DICTATION_EDIT,
    }

    /**
     * Draft box of the draft bar; non-null exactly while the bar is up. The
     * same instance is re-parented into every rebuilt input view (a mode
     * switch rebuilds the whole panel), so the text, caret, selection and
     * scroll position survive without being copied around.
     */
    private var draftEdit: android.widget.EditText? = null
    private var draftConnection: android.view.inputmethod.InputConnection? = null
    private var draftPurpose = DraftPurpose.CLOUD_NOTE
    private var draftCloudDestination: Pair<String, String>? = null
    // DICTATION_EDIT: the host-field text being replaced, whether it is the
    // whole last dictation result or the host field's selection, and where it
    // started in the host field when the draft opened (null if the host
    // doesn't report absolute offsets).
    private var draftOriginalText: String? = null
    private var draftReplacesWholeResult = false
    private var draftOriginalHostStart: Int? = null
    private var draftRestoreDictationText: String? = null
    private var draftRestoreDictationUndone = false
    private var draftSubmitting = false
    private var draftMessage: String? = null
    private var draftMessageIsError = false
    // Bumped whenever a draft opens or closes; a submit result only applies to the draft that sent it.
    private var draftToken = 0L
    private var draftStatusView: TextView? = null
    private var draftCancelButton: TextView? = null
    private var draftConfirmButton: TextView? = null

    /** Composition and dictation-result state belongs to one text target; drop it when the target flips between the host field and the draft. */
    private fun resetEditingStateForTargetChange(): Unit = with(service) {
        latinPanel.resetComposition()
        strokeController.resetForModeSwitch()
        clipboardPanel.resetSelection()
        dictation.clearLastResult()
    }

    /** Puts the draft bar up with [text] in the box, caret at the end. */
    private fun openDraft(purpose: DraftPurpose, text: String): Unit = with(service) {
        resetEditingStateForTargetChange()
        draftToken++
        draftPurpose = purpose
        draftSubmitting = false
        draftMessage = null
        draftMessageIsError = false
        draftConnection = null
        draftEdit = object : android.widget.EditText(this) {
            override fun onSelectionChanged(selStart: Int, selEnd: Int) {
                super.onSelectionChanged(selStart, selEnd)
                latinPanel.invalidateEnglishAutoTextSelection(selStart, selEnd)
            }
        }.apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setSingleLine(false)
            minLines = 2
            maxLines = 4
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            textSize = 16f
            isVerticalScrollBarEnabled = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            // This window never takes input focus; the keys below are the only keyboard.
            showSoftInputOnFocus = false
            // No floating selection/insertion toolbar from the IME window.
            // A tap still places the caret, and the clipboard panel still
            // selects, copies and pastes through the draft connection.
            isLongClickable = false
            setOnLongClickListener { true }
            val noActionMode = object : android.view.ActionMode.Callback {
                override fun onCreateActionMode(mode: android.view.ActionMode?, menu: android.view.Menu?) = false
                override fun onPrepareActionMode(mode: android.view.ActionMode?, menu: android.view.Menu?) = false
                override fun onActionItemClicked(mode: android.view.ActionMode?, item: android.view.MenuItem?) = false
                override fun onDestroyActionMode(mode: android.view.ActionMode?) = Unit
            }
            customSelectionActionModeCallback = noActionMode
            customInsertionActionModeCallback = noActionMode
            setText(text)
            setSelection(this.text.length)
        }
        refreshInputView()
    }

    /** A Cloud notes dictation ended by a swipe up lands here instead of being sent: the text goes into the draft box and waits for Confirm. */
    internal fun openCloudNoteDraft(text: String, destination: Pair<String, String>?): Unit = with(service) {
        dictation.settle()
        if (text.isBlank()) {
            setState(VoicePhase.ERROR, "没有识别到文字")
            return
        }
        val existing = draftEdit
        if (existing != null) {
            // Dictated while a draft is still open: the text joins that draft at the caret.
            val editable = existing.text
            val start = existing.selectionStart.coerceAtLeast(0)
            val end = existing.selectionEnd.coerceAtLeast(0)
            editable.replace(minOf(start, end), maxOf(start, end), text)
            if (draftPurpose == DraftPurpose.CLOUD_NOTE) draftCloudDestination = destination
            showDraftMessage(null, isError = false)
        } else {
            openDraft(DraftPurpose.CLOUD_NOTE, text)
            draftCloudDestination = destination
        }
        if (draftPurpose == DraftPurpose.CLOUD_NOTE) {
            setState(VoicePhase.DONE, ui("请确认云笔记草稿", "Review the cloud note draft"))
        } else {
            setState(VoicePhase.DONE, "已上屏")
        }
    }

    /** Confirm button: hands the edited draft to whatever it was opened for, once. */
    private fun confirmDraft(): Unit = with(service) {
        val edit = draftEdit ?: return
        if (draftSubmitting) return
        if (dictation.recording || dictation.processing) {
            showDraftMessage(ui("请先结束当前听写", "Finish the current dictation first"), isError = true)
            return
        }
        currentInputConnection?.finishComposingText()
        val text = edit.text.toString()
        if (text.isBlank()) {
            showDraftMessage(ui("内容为空，无法确认", "Nothing to confirm"), isError = true)
            return
        }
        when (draftPurpose) {
            DraftPurpose.CLOUD_NOTE -> submitCloudNoteDraft(text)
            DraftPurpose.DICTATION_EDIT -> applyDictationEditDraft(text)
        }
    }

    /** The bar stays up until the request finishes, so a failed submit keeps the text. */
    private fun submitCloudNoteDraft(text: String): Unit = with(service) {
        draftSubmitting = true
        showDraftMessage(displayStatus("正在提交云笔记"), isError = false)
        val token = draftToken
        val submissionRequestId = dictation.imeRequestId
        submitCloudNoteText(text, draftCloudDestination, submissionRequestId) { success, message ->
            if (token != draftToken || submissionRequestId != dictation.imeRequestId) return@submitCloudNoteText
            draftSubmitting = false
            if (success) {
                val unchanged = draftEdit?.text?.toString() == text
                if (dictation.recording || dictation.processing || !unchanged) {
                    showDraftMessage(displayStatus(message), isError = false)
                } else {
                    closeDraft()
                    // The status line only exists on the voice panel.
                    if (inputMode != InputMode.VOICE) OpenLessNativeNotice.makeText(this, displayStatus(message), Toast.LENGTH_SHORT).show()
                }
            } else {
                showDraftMessage(
                    if (englishUi && message.startsWith("云笔记提交失败")) "Cloud notes submit failed" else displayStatus(message),
                    isError = true,
                )
            }
        }
    }

    /** Absolute offset of the host field's caret (selection start), or null if the host doesn't report one. */
    private fun hostCaretOffset(host: android.view.inputmethod.InputConnection): Int? = with(service) {
        val extracted = host.getExtractedText(android.view.inputmethod.ExtractedTextRequest(), 0) ?: return null
        if (extracted.selectionStart < 0 || extracted.selectionEnd < 0) return null
        return extracted.startOffset + minOf(extracted.selectionStart, extracted.selectionEnd)
    }

    /**
     * Swaps [original] for [text] in the host field, wherever the host's
     * caret is by now; see [ImeDraftReplacement] for how the original is
     * found. False — with the host field untouched — if it is no longer there.
     */
    private fun replaceInHost(
        host: android.view.inputmethod.InputConnection,
        original: String,
        text: String,
        hintStart: Int?,
    ): Boolean {
        val selected = host.getSelectedText(0)?.toString().orEmpty()
        val reach = OpenLessImeService.HOST_SEARCH_REACH + original.length
        val before = host.getTextBeforeCursor(reach, 0)?.toString() ?: return false
        val after = host.getTextAfterCursor(reach, 0)?.toString().orEmpty()
        val plan = ImeDraftReplacement.plan(original, before, selected, after, hostCaretOffset(host), hintStart)
            ?: return false
        host.beginBatchEdit()
        // commitText() replaces the selection it is given.
        val replaced = when (plan) {
            ImeDraftReplacement.ReplaceSelection -> host.commitText(text, 1)
            is ImeDraftReplacement.SelectRange -> host.setSelection(plan.start, plan.end) && host.commitText(text, 1)
            is ImeDraftReplacement.DeleteAroundCaret ->
                host.deleteSurroundingText(plan.before, plan.after) && host.commitText(text, 1)
        }
        host.endBatchEdit()
        return replaced
    }

    /** Replaces the original text in the host field with the edited draft; if the original is gone from the host field, nothing is touched. */
    private fun applyDictationEditDraft(text: String): Unit = with(service) {
        val original = draftOriginalText
        val host = hostInputConnection()
        if (original == null || host == null) {
            showDraftMessage(displayStatus("输入连接已失效"), isError = true)
            return
        }
        val replacesWhole = draftReplacesWholeResult
        if (!replaceInHost(host, original, text, draftOriginalHostStart)) {
            showDraftMessage(ui("找不到原文，无法替换", "The original text is gone"), isError = true)
            return
        }
        closeDraft()
        // A sub-span correction leaves the surrounding text's exact new
        // length untracked, so the coarse "undo the whole utterance" no
        // longer has a clean span to act on; a whole-result replacement is
        // still one contiguous span, so undo/redo keeps working against it.
        dictation.setLastResult(if (replacesWhole) text else null, sessionEpoch, undone = false)
        setState(VoicePhase.DONE, "已上屏")
        updateDictationResultControls()
    }

    /** Cancel button / Back: drops the draft; nothing is sent and the host field stays as it was. */
    internal fun discardDraft(): Unit = with(service) {
        if (draftEdit == null || draftSubmitting) return
        val purpose = draftPurpose
        val restoreText = draftRestoreDictationText
        val restoreUndone = draftRestoreDictationUndone
        if (dictation.recording || dictation.processing) cancelDictation()
        closeDraft()
        if (purpose == DraftPurpose.CLOUD_NOTE) {
            setState(VoicePhase.DONE, ui("已丢弃云笔记草稿", "Cloud note draft discarded"))
            return
        }
        // Cancelling draft dictation advances the epoch, not the host text target.
        dictation.setLastResult(restoreText, sessionEpoch, restoreUndone)
        setState(VoicePhase.IDLE, "点击开始说话")
        updateDictationResultControls()
    }

    /** The host field is going away: a recording made for the draft goes with it. */
    internal fun onEditorFinish(): Unit = with(service) {
        if (isOpen && (dictation.recording || dictation.processing)) cancelDictation()
        closeDraft()
    }

    /** Takes the bar down and hands the keys back to the host field. Never submits or writes anything. */
    internal fun closeDraft(): Unit = with(service) {
        if (draftEdit == null) return
        draftToken++
        draftEdit = null
        draftConnection = null
        draftPurpose = DraftPurpose.CLOUD_NOTE
        draftCloudDestination = null
        draftOriginalText = null
        draftReplacesWholeResult = false
        draftOriginalHostStart = null
        draftRestoreDictationText = null
        draftRestoreDictationUndone = false
        draftSubmitting = false
        draftMessage = null
        draftMessageIsError = false
        draftStatusView = null
        draftCancelButton = null
        draftConfirmButton = null
        resetEditingStateForTargetChange()
        refreshInputView()
    }

    private fun showDraftMessage(message: String?, isError: Boolean): Unit = with(service) {
        draftMessage = message
        draftMessageIsError = isError
        updateDraftControls()
    }

    private fun updateDraftControls(): Unit = with(service) {
        draftStatusView?.apply {
            text = draftMessage ?: when (draftPurpose) {
                DraftPurpose.CLOUD_NOTE -> ui("云笔记草稿", "Cloud note draft")
                DraftPurpose.DICTATION_EDIT -> ui("编辑后替换原文", "Edit, then replace")
            }
            setTextColor(
                if (draftMessage != null && draftMessageIsError) OpenLessImeService.LINK_COLOR_CLOUD_NOTE
                else tone(Color.rgb(190, 190, 190), Color.rgb(110, 110, 115)),
            )
        }
        val enabled = !draftSubmitting
        listOf(draftCancelButton, draftConfirmButton).forEach { button ->
            button?.isEnabled = enabled
            button?.alpha = if (enabled) 1f else 0.45f
        }
    }

    /**
     * Stacks the draft bar (draft box, then Cancel / status / Confirm) on top
     * of the regular input view while a draft is open. The keyboard panel
     * below keeps its own height, header and mode toggle, so every input
     * mode stays fully usable for editing the draft; the IME just grows
     * taller by the height of the bar.
     */
    internal fun wrapWithDraftBar(keyboard: View): View = with(service) {
        val edit = draftEdit ?: return keyboard
        (edit.parent as? ViewGroup)?.removeView(edit)
        val panelColor = palette.panel
        edit.setTextColor(tone(Color.WHITE, Color.rgb(28, 28, 30)))
        edit.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(tone(Color.rgb(34, 34, 34), Color.WHITE))
            setStroke(dp(1), palette.divider)
        }
        edit.setPadding(dp(12), dp(8), dp(12), dp(8))

        fun barButton(label: String, fill: Int, textColor: Int, action: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 15f
            gravity = android.view.Gravity.CENTER
            setTextColor(textColor)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(fill)
            }
            isClickable = true
            setOnClickListener {
                performKeyHaptic()
                action()
            }
        }
        val cancel = barButton(
            ui("取消", "Cancel"),
            surfaceColor(Color.rgb(60, 60, 60), Color.rgb(225, 225, 228)),
            tone(Color.WHITE, Color.rgb(40, 40, 44)),
        ) { discardDraft() }
        val confirmFill = if (draftPurpose == DraftPurpose.CLOUD_NOTE) OpenLessImeService.LINK_COLOR_CLOUD_NOTE else strokeEncodeAccentColor
        val confirm = barButton(ui("确认", "Confirm"), confirmFill, Color.WHITE) { confirmDraft() }
        val statusView = TextView(this).apply {
            textSize = 13f
            gravity = android.view.Gravity.CENTER
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        draftCancelButton = cancel
        draftConfirmButton = confirm
        draftStatusView = statusView
        updateDraftControls()

        val buttons = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        buttons.addView(cancel, LinearLayout.LayoutParams(dp(84), dp(36)))
        buttons.addView(statusView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(8)
            marginEnd = dp(8)
        })
        buttons.addView(confirm, LinearLayout.LayoutParams(dp(84), dp(36)))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(8))
            setBackgroundColor(panelColor)
            // Swallow stray touches in the bar's padding so they can't reach the app underneath.
            isClickable = true
        }
        bar.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        bar.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        val host = DraftHost(this, keyboard).apply { orientation = LinearLayout.VERTICAL }
        host.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        host.addView(buildDivider(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        host.addView(keyboard)
        // View focus (not window focus) is what makes the caret draw and follow the text.
        edit.post { edit.requestFocus() }
        return host
    }

    /**
     * ✎ on the voice panel, and the long-press on the clipboard panel's
     * History key: puts the text to fix into the draft bar, where every
     * input mode can edit it; Confirm writes it back over the original.
     * The text is whatever is selected in the host field, or — unless
     * [requireSelection] — the whole last dictation result.
     */
    internal fun openDictationEditDraft(requireSelection: Boolean): Unit = with(service) {
        if (draftEdit != null || dictation.recording || dictation.processing) return
        val connection = currentInputConnection ?: return
        val selected = connection.getSelectedText(0)?.toString()?.takeIf { it.isNotEmpty() }
        val resultIntact = sessionEpoch == dictation.lastDictationEpoch && !dictation.dictationTextUndone
        val original = when {
            selected != null -> selected
            requireSelection -> {
                OpenLessNativeNotice.makeText(this, ui("请先选中字词", "Please select word"), Toast.LENGTH_SHORT).show()
                return
            }
            else -> dictation.lastDictationText?.takeIf { resultIntact } ?: return
        }
        // Cancel puts the undo/redo/edit controls back exactly as they were.
        val restoreText = dictation.lastDictationText?.takeIf { sessionEpoch == dictation.lastDictationEpoch }
        val restoreUndone = restoreText != null && dictation.dictationTextUndone
        val caret = hostCaretOffset(connection)
        val originalStart = when {
            caret == null -> null
            selected != null -> caret
            connection.getTextBeforeCursor(original.length, 0)?.toString() == original -> caret - original.length
            else -> null
        }
        openDraft(DraftPurpose.DICTATION_EDIT, original)
        draftOriginalText = original
        draftReplacesWholeResult = selected == null
        draftOriginalHostStart = originalStart
        draftRestoreDictationText = restoreText
        draftRestoreDictationUndone = restoreUndone
    }

    /** Input view while a draft is open: the draft bar stacked above the regular [keyboard] view. */
    internal class DraftHost(
        context: android.content.Context,
        val keyboard: View,
    ) : LinearLayout(context)

    /**
     * The draft box's own InputConnection, with key events turned into text
     * edits. The IME window never has window focus, and the framework drops
     * key events dispatched to an unfocused window — so Return, Backspace and
     * the cursor keys sent through sendKeyEvent() would silently do nothing.
     */
    private class DraftConnection(
        target: android.view.inputmethod.InputConnection,
        private val edit: android.widget.EditText,
    ) : android.view.inputmethod.InputConnectionWrapper(target, true) {
        override fun sendKeyEvent(event: android.view.KeyEvent): Boolean {
            if (event.action != android.view.KeyEvent.ACTION_DOWN) return true
            val text = edit.text
            val start = minOf(edit.selectionStart, edit.selectionEnd).coerceAtLeast(0)
            val end = maxOf(edit.selectionStart, edit.selectionEnd).coerceAtLeast(0)
            val layout = edit.layout
            when (event.keyCode) {
                android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> commitText("\n", 1)
                android.view.KeyEvent.KEYCODE_DEL ->
                    if (start != end) commitText("", 1) else deleteSurroundingTextInCodePoints(1, 0)
                android.view.KeyEvent.KEYCODE_FORWARD_DEL ->
                    if (start != end) commitText("", 1) else deleteSurroundingTextInCodePoints(0, 1)
                android.view.KeyEvent.KEYCODE_DPAD_LEFT ->
                    if (layout != null) android.text.Selection.moveLeft(text, layout) else edit.setSelection((start - 1).coerceAtLeast(0))
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT ->
                    if (layout != null) android.text.Selection.moveRight(text, layout) else edit.setSelection((end + 1).coerceAtMost(text.length))
                android.view.KeyEvent.KEYCODE_DPAD_UP -> if (layout != null) android.text.Selection.moveUp(text, layout)
                android.view.KeyEvent.KEYCODE_DPAD_DOWN -> if (layout != null) android.text.Selection.moveDown(text, layout)
                android.view.KeyEvent.KEYCODE_MOVE_HOME -> if (layout != null) android.text.Selection.moveToLeftEdge(text, layout)
                android.view.KeyEvent.KEYCODE_MOVE_END -> if (layout != null) android.text.Selection.moveToRightEdge(text, layout)
                else -> {
                    val codePoint = event.unicodeChar
                    if (codePoint != 0 && !Character.isISOControl(codePoint)) commitText(String(Character.toChars(codePoint)), 1)
                }
            }
            return true
        }

        // A multi-line draft has no editor action; the action key is a line break.
        override fun performEditorAction(actionCode: Int): Boolean = commitText("\n", 1)
    }
}
