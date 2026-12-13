package com.openless.app

import org.junit.Assert.assertEquals
import org.junit.Test

class PromoteByContextTest {
    @Test
    fun continuingRowsMoveUpButTheFirstStays() {
        // After "今天", "天气" usually follows: 气-style rows that start it move up.
        val rows = listOf("天", "添", "田", "甜", "填")
        assertEquals(listOf("天", "田", "添", "甜", "填"), promoteByContext(rows, listOf("田野", "天气")))
    }

    @Test
    fun betterContinuationWinsAndOthersKeepOrder() {
        val rows = listOf("是", "事", "时", "市", "使")
        assertEquals(listOf("是", "时", "事", "市", "使"), promoteByContext(rows, listOf("时候", "事情")))
    }

    @Test
    fun wordsMatchWholeOrLeadingPart() {
        val rows = listOf("天启", "天气", "添起")
        assertEquals(listOf("天启", "天气", "添起"), promoteByContext(rows, listOf("天气预报")))
        assertEquals(listOf("添起", "天气", "天启"), promoteByContext(listOf("添起", "天启", "天气"), listOf("天气预报")))
    }

    @Test
    fun noContextOrShortListLeavesOrder() {
        val rows = listOf("a", "b", "c")
        assertEquals(rows, promoteByContext(rows, emptyList()))
        assertEquals(listOf("x", "y"), promoteByContext(listOf("x", "y"), listOf("y")))
    }

    @Test
    fun onlyTheWindowIsReordered() {
        val rows = listOf("一", "二", "三", "四")
        assertEquals(listOf("一", "三", "二", "四"), promoteByContext(rows, listOf("三", "四"), window = 3))
    }
}
