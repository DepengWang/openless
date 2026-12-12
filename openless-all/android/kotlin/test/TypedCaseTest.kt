package com.openless.app
import org.junit.Assert.assertEquals
import org.junit.Test

class TypedCaseTest {
    @Test fun keepsTypedCaseByLetterPosition() {
        assertEquals("NiHao", applyTypedCase("nihao", "NiHao"))
        assertEquals("Xi'An", applyTypedCase("xi'an", "XiAn"))
    }

    @Test fun shorterOrMismatchedTypedLettersLeaveTheRest() {
        assertEquals("Nihao", applyTypedCase("nihao", "N"))
        assertEquals("nihao", applyTypedCase("nihao", ""))
        assertEquals("nihao", applyTypedCase("nihao", "nZ"))
    }
}
