package dev.herdr.mobile.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class KeyFileTest {
    private fun refusal(bytes: ByteArray) = assertFailsWith<IllegalStateException> { keyText("id", bytes) }.message

    @Test
    fun textIsReadAsItIs() {
        val key = "-----BEGIN OPENSSH PRIVATE KEY-----\r\nb3Bl\r\n-----END OPENSSH PRIVATE KEY-----\r\n"
        assertEquals(key, keyText("id", key.toByteArray()))
        assertEquals(key, keyText("id", "\uFEFF$key".toByteArray()))
        assertEquals("Comment: kéy", keyText("id", "Comment: kéy".toByteArray()))
    }

    @Test
    fun whatIsNotTextIsRefused() {
        val why = "id isn't a text file, so it's not an SSH private key"
        assertEquals(why, refusal(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())))
        assertEquals(why, refusal("key\u0000".toByteArray()))
        assertEquals("id is empty", refusal(ByteArray(0)))
        assertEquals("id is empty", refusal(" \r\n".toByteArray()))
    }

    @Test
    fun aFileOverTheLimitIsRefused() {
        assertEquals(KEY_FILE_LIMIT, keyText("id", ByteArray(KEY_FILE_LIMIT) { 'a'.code.toByte() }).length)
        assertEquals("id is too big to be an SSH private key", refusal(ByteArray(KEY_FILE_LIMIT + 1) { 'a'.code.toByte() }))
    }
}
