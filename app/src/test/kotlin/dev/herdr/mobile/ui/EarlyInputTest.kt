package dev.herdr.mobile.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class EarlyInputTest {
    private fun EarlyInput.type(text: String) = write(text.toByteArray())

    private val EarlyInput.text get() = String(toByteArray())

    @Test
    fun whatIsTypedIsKeptInOrderUpToItsBound() {
        val early = EarlyInput(max = 5)
        early.type("ab")
        early.type("cde")
        assertEquals("abcde", early.text)
        early.type("f")
        assertEquals("abcde", early.text)
    }

    @Test
    fun aPasteTooBigIsLeftOutWholeWithWhatFollows() {
        val early = EarlyInput()
        early.type("ls")
        early.write(ByteArray(EARLY_MAX))
        early.type("\r")
        assertEquals("ls", early.text)
    }
}
