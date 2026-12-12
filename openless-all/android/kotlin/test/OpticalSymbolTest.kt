package com.openless.app
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpticalSymbolTest {
    @Test fun bracketsAndSlashesCentreOnTheCapLine() {
        listOf("（", "）", "【", "】", "《", "》", "[", "]", "{", "}", "(", ")", "／", "\\", "|", "「", "」").forEach {
            assertTrue(it, OpticalSymbol.isVerticallyCentred(it))
        }
    }

    @Test fun punctuationKeepsItsVerticalPlace() {
        listOf("。", "，", "、", ".", ",", "：", ";", "“", "”", "'", "_", "……", "——", "？！", "").forEach {
            assertFalse(it, OpticalSymbol.isVerticallyCentred(it))
        }
    }
}
