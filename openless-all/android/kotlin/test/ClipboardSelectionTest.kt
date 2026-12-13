package com.openless.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClipboardSelectionTest {
    private fun move(text: String?, sel: Int, key: SelectionKey, offset: Int = 0, previous: ImeSelectionRange? = null, selEnd: Int = sel) =
        ClipboardSelection.move(text, offset, sel, selEnd, previous, key)

    @Test fun emojiIsOneStep() {
        val text = "a😀b" // a, 😀 (two UTF-16 units), b
        assertEquals(ImeSelectionRange(1, 3), move(text, 1, SelectionKey.RIGHT))
        assertEquals(ImeSelectionRange(3, 1), move(text, 3, SelectionKey.LEFT))
    }

    @Test fun neverStopsInsideASurrogatePair() {
        val text = "a😀b"
        // An editor caret inside the pair snaps back to its start first.
        assertEquals(ImeSelectionRange(1, 3), move(text, 2, SelectionKey.RIGHT))
    }

    @Test fun combiningMarkStaysWithItsLetter() {
        assertEquals(ImeSelectionRange(0, 2), move("éx", 0, SelectionKey.RIGHT))
    }

    @Test fun keepsOwnAnchorWhileEditorShowsOurRange() {
        val previous = ImeSelectionRange(1, 3)
        assertEquals(ImeSelectionRange(1, 4), move("abcdef", 1, SelectionKey.RIGHT, previous = previous, selEnd = 3))
    }

    @Test fun restartsFromEditorSelectionAfterATapElsewhere() {
        val previous = ImeSelectionRange(1, 3)
        assertEquals(ImeSelectionRange(5, 6), move("abcdefg", 5, SelectionKey.RIGHT, previous = previous))
    }

    @Test fun extendsAnExistingEditorSelection() {
        assertEquals(ImeSelectionRange(1, 4), move("abcdef", 1, SelectionKey.RIGHT, selEnd = 3))
    }

    @Test fun linesKeepTheColumn() {
        val text = "abc\nde"
        assertEquals(ImeSelectionRange(5, 1), move(text, 5, SelectionKey.UP))
        assertEquals(ImeSelectionRange(1, 5), move(text, 1, SelectionKey.DOWN))
        assertEquals(ImeSelectionRange(5, 4), move(text, 5, SelectionKey.HOME))
        assertEquals(ImeSelectionRange(1, 3), move(text, 1, SelectionKey.END))
    }

    @Test fun edgesStayPut() {
        assertEquals(ImeSelectionRange(0, 0), move("ab", 0, SelectionKey.LEFT))
        assertEquals(ImeSelectionRange(2, 2), move("ab", 2, SelectionKey.RIGHT))
    }

    @Test fun absoluteOffsetsWhenTextIsPartial() {
        assertEquals(ImeSelectionRange(11, 12), move("xy", 1, SelectionKey.RIGHT, offset = 10))
    }

    @Test fun missingOrInconsistentDataIsRefused() {
        assertNull(move(null, 0, SelectionKey.RIGHT))
        assertNull(move("ab", -1, SelectionKey.RIGHT))
        assertNull(move("ab", 0, SelectionKey.RIGHT, offset = -1))
        assertNull(move("ab", 5, SelectionKey.RIGHT))
    }
}
