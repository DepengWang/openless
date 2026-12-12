package com.openless.app
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubPageKeysTest {
    private val pages = listOf(true, false).flatMap { numbers -> listOf(true, false).map { full -> Triple(numbers, full, SubPageKeys.page(numbers, full)) } }

    @Test fun everyPageFillsTheExistingSlots() {
        pages.forEach { (numbers, full, page) ->
            assertEquals("rows numbers=$numbers full=$full", 3, page.rows.size)
            assertEquals(listOf(10, 10, 5), page.rows.map { it.keys.size })
            page.rows.forEach { row -> row.swipes?.let { assertEquals("swipes match keys in $row", row.keys.size, it.size) } }
            assertEquals("no empty key", 0, page.rows.flatMap { it.keys + (it.swipes ?: emptyList()) }.count { it.isEmpty() })
        }
    }

    @Test fun digitsAreAsciiOnBothSetsWithoutSwipe() {
        listOf(true, false).forEach { full ->
            val row = SubPageKeys.page(numbers = true, fullWidth = full).rows[0]
            assertEquals("1234567890".map { it.toString() }, row.keys)
            assertNull(row.swipes)
        }
    }

    @Test fun pinyinNumberPageKeepsHalfWidthDecimalPointAndFullStop() {
        val page = SubPageKeys.page(numbers = true, fullWidth = true)
        assertEquals(".", page.rows[1].keys.last())
        assertEquals("。", page.rows[2].keys.first())
    }

    @Test fun doubleMarksAreTwoCharacters() {
        val full = SubPageKeys.page(numbers = false, fullWidth = true).rows[1].keys
        assertEquals("\u2014\u2014", full[8])
        assertEquals("\u2026\u2026", full[9])
    }
}
