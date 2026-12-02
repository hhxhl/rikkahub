package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommunicationToolTest {
    @Test fun onlyOrdinaryPhoneNumbersAreAccepted() {
        assertEquals("+8613800138000", normalizeDialNumber("+86 138-0013-8000"))
        assertEquals("1234567", normalizeDialNumber("(123) 4567"))
        assertNull(normalizeDialNumber("*#06#"))
        assertNull(normalizeDialNumber("tel:123"))
        assertNull(normalizeDialNumber("张三"))
        assertNull(normalizeDialNumber(""))
    }
}
