package com.openless.app

import java.text.BreakIterator

/** [LOCAL-ONLY] An editor selection in absolute UTF-16 offsets; [anchor] stays, [active] moves. */
internal data class ImeSelectionRange(val anchor: Int, val active: Int)

/** [LOCAL-ONLY] The clipboard panel's selection keys. */
internal enum class SelectionKey { LEFT, RIGHT, UP, DOWN, HOME, END }

/**
 * [LOCAL-ONLY] One step of the clipboard panel's selection mode, as a pure
 * function. Modelled on mainline's ImeSelectionPolicy, extended to all six
 * keys and to whole characters: the free end never stops inside an emoji, a
 * surrogate pair or a character with combining marks, so cut/copy never
 * splits one.
 *
 * Lines are '\n'-separated text lines, not the editor's visual wrapping.
 * Returns null when the editor's data is missing or inconsistent: the caller
 * then forgets its range instead of guessing from offset 0.
 */
internal object ClipboardSelection {
    fun move(
        text: CharSequence?,
        startOffset: Int,
        selectionStart: Int,
        selectionEnd: Int,
        previous: ImeSelectionRange?,
        key: SelectionKey,
    ): ImeSelectionRange? {
        if (text == null || startOffset < 0 || selectionStart < 0 || selectionEnd < 0) return null
        val length = text.length
        if (startOffset.toLong() + length > Int.MAX_VALUE) return null
        if (selectionStart > length || selectionEnd > length) return null
        val liveMin = startOffset + minOf(selectionStart, selectionEnd)
        val liveMax = startOffset + maxOf(selectionStart, selectionEnd)
        // Keep our own anchor only while the editor still shows our range;
        // after a tap elsewhere, start again from what the editor shows.
        val reusable = previous != null &&
            minOf(previous.anchor, previous.active) == liveMin && maxOf(previous.anchor, previous.active) == liveMax
        val base = if (reusable) previous!! else ImeSelectionRange(startOffset + selectionStart, startOffset + selectionEnd)

        val string = text.toString()
        val characters = BreakIterator.getCharacterInstance().apply { setText(string) }
        fun boundaryAtOrBefore(at: Int): Int {
            val clamped = at.coerceIn(0, length)
            return if (clamped == length || characters.isBoundary(clamped)) clamped else characters.preceding(clamped)
        }

        val at = boundaryAtOrBefore(base.active - startOffset)
        val lineStart = string.lastIndexOf('\n', at - 1) + 1
        val lineEnd = string.indexOf('\n', at).let { if (it < 0) length else it }
        val next = when (key) {
            SelectionKey.LEFT -> if (at == 0) 0 else characters.preceding(at)
            SelectionKey.RIGHT -> if (at == length) length else characters.following(at)
            SelectionKey.HOME -> lineStart
            SelectionKey.END -> lineEnd
            SelectionKey.UP -> if (lineStart == 0) 0 else {
                val previousStart = string.lastIndexOf('\n', lineStart - 2) + 1
                boundaryAtOrBefore(minOf(previousStart + (at - lineStart), lineStart - 1))
            }
            SelectionKey.DOWN -> if (lineEnd >= length) length else {
                val nextStart = lineEnd + 1
                val nextEnd = string.indexOf('\n', nextStart).let { if (it < 0) length else it }
                boundaryAtOrBefore(minOf(nextStart + (at - lineStart), nextEnd))
            }
        }
        val anchor = if (reusable) base.anchor else startOffset + boundaryAtOrBefore(base.anchor - startOffset)
        return ImeSelectionRange(anchor, startOffset + next)
    }

    fun keyFor(code: Int): SelectionKey? = when (code) {
        android.view.KeyEvent.KEYCODE_DPAD_LEFT -> SelectionKey.LEFT
        android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> SelectionKey.RIGHT
        android.view.KeyEvent.KEYCODE_DPAD_UP -> SelectionKey.UP
        android.view.KeyEvent.KEYCODE_DPAD_DOWN -> SelectionKey.DOWN
        android.view.KeyEvent.KEYCODE_MOVE_HOME -> SelectionKey.HOME
        android.view.KeyEvent.KEYCODE_MOVE_END -> SelectionKey.END
        else -> null
    }
}
