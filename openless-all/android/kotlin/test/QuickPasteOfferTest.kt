package com.openless.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickPasteOfferTest {
    @Test
    fun plainTextIsOfferedTrimmedWithShortPreview() {
        val offer = QuickPasteOffer.of("  第一行\n第二行，这是一段比较长的复制内容需要截断  ")!!
        assertEquals("第一行\n第二行，这是一段比较长的复制内容需要截断", offer.payload)
        assertEquals("第一行 第二行，这是一段比较长的复制…", offer.preview)
        assertFalse(offer.isCode)
    }

    @Test
    fun blankOrOverlongTextIsNotOffered() {
        assertNull(QuickPasteOffer.of("   "))
        assertNull(QuickPasteOffer.of("a".repeat(QuickPasteOffer.MAX_LENGTH + 1)))
    }

    @Test
    fun bareDigitsAreACode() {
        val offer = QuickPasteOffer.of("482915")!!
        assertTrue(offer.isCode)
        assertEquals("482915", offer.payload)
    }

    @Test
    fun codeIsPulledOutOfAnSmsWithACue() {
        assertEquals("739201", QuickPasteOffer.of("【某银行】您的验证码为739201，5分钟内有效。")!!.payload)
        assertEquals("5521", QuickPasteOffer.verificationCode("Your code is 5521. Don't share it."))
    }

    @Test
    fun digitsWithoutACueStayPlainText() {
        val offer = QuickPasteOffer.of("会议室 3021 明天见")!!
        assertFalse(offer.isCode)
        assertNull(QuickPasteOffer.verificationCode("订单号 1234567890123"))
    }
}
