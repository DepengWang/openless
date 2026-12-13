package com.openless.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextUsageFrequencyTest {
    private fun scores(vararg pairs: Pair<String, Double>): (String) -> Double {
        val map = mapOf(*pairs)
        return { map[it] ?: 0.0 }
    }

    @Test fun nothingUsedKeepsOrder() {
        val items = listOf("a", "b", "c", "d")
        assertEquals(items, liftByUsage(items) { 0.0 })
    }

    @Test fun oneUseMovesUpOnePlace() {
        assertEquals(listOf("a", "c", "b", "d"), liftByUsage(listOf("a", "b", "c", "d"), scoreOf = scores("c" to 79.0)))
    }

    @Test fun liftIsCapped() {
        val items = (1..10).map { "w$it" }
        // A heavy user of w10 still only gains MAX_LIFT places.
        val lifted = liftByUsage(items, scoreOf = scores("w10" to 10_000.0))
        assertEquals(items.size - 1 - MAX_LIFT, lifted.indexOf("w10"))
    }

    @Test fun fixedHeadNeverMoves() {
        val lifted = liftByUsage(listOf("first", "b", "c"), fixedHead = 1, scoreOf = scores("c" to 10_000.0))
        assertEquals(listOf("first", "c", "b"), lifted)
    }

    @Test fun equalLiftsKeepTheirOrder() {
        val lifted = liftByUsage(listOf("a", "b", "c", "d"), scoreOf = scores("c" to 79.0, "d" to 79.0))
        // Both move up one: c passes b, d passes nothing new and stays behind c.
        assertEquals(listOf("a", "c", "b", "d"), lifted)
    }

    @Test fun typedWordAddsWordAndCharacters() {
        assertEquals(listOf("你好", "你", "好"), typedUsageUnits("你好"))
        assertEquals(listOf("你"), typedUsageUnits("你"))
        // Mixed or punctuated text only adds its characters.
        assertEquals(listOf("你", "好"), typedUsageUnits("你好!"))
        assertEquals(emptyList<String>(), typedUsageUnits("hello"))
    }

    @Test fun dictationAddsDistinctCharactersOnly() {
        assertEquals(listOf("今", "天", "气", "很", "好"), dictatedUsageUnits("今天天气很好。"))
        val long = (0 until 200).map { '一' + it }.joinToString("")
        assertEquals(TextUsageFrequency.MAX_DICTATED_CHARS, dictatedUsageUnits(long).size)
    }

    @Test fun entryValidation() {
        assertTrue(TextUsageFrequency.isValidEntry("你好", "3,1700000000000"))
        assertFalse(TextUsageFrequency.isValidEntry("hello", "3,1700000000000"))
        assertFalse(TextUsageFrequency.isValidEntry("你好", "x"))
        assertFalse(TextUsageFrequency.isValidEntry("一二三四五六七八九", "1,1"))
    }

    @Test fun strokeRankingLiftsOnlyTheDictionaryTier() {
        val entries = listOf("的" to "p", "人" to "p", "仁" to "p", "八" to "p")
        val freq = mapOf("的" to 9L, "人" to 8L, "仁" to 2L, "八" to 1L)
        // A code-specific pick stays first; "八", used elsewhere, rises one place among the rest.
        assertEquals(
            listOf("仁", "的", "八", "人"),
            rankStrokeCandidates(entries, "p", listOf("仁" to 79.0), 36, usageScore = scores("八" to 79.0)) { freq[it] ?: 0L },
        )
        // Without usage the order is unchanged.
        assertEquals(
            listOf("仁", "的", "人", "八"),
            rankStrokeCandidates(entries, "p", listOf("仁" to 79.0), 36) { freq[it] ?: 0L },
        )
    }

    @Test fun usageCanLiftACharacterJustPastTheLimit() {
        val entries = listOf("的" to "p", "人" to "p", "仁" to "p")
        assertEquals(
            listOf("的", "仁"),
            rankStrokeCandidates(entries, "p", emptyList(), 2, usageScore = scores("仁" to 79.0)) { 0L },
        )
    }
}
