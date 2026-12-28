package dev.herdr.ssh

import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.security.KeyStoreException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Seals by reversing; [broken] is a Keystore that fails until it's reset or comes back. */
private class FakeVault : Vault {
    var broken: Exception? = null
    var resets = 0

    override fun seal(plain: ByteArray): String {
        broken?.let { throw it }
        return String(plain).reversed()
    }

    override fun open(sealed: String): ByteArray {
        broken?.let { throw it }
        return sealed.reversed().toByteArray()
    }

    override fun reset() {
        resets++
        broken = null
    }
}

@RunWith(RobolectricTestRunner::class)
class PhoneKeyTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val vault = FakeVault()
    private var made = 0
    private val file by lazy { File(folder.root, "ssh-key") }

    /** The key as a fresh start of the app has it. */
    private fun key() = PhoneKey(file, vault) {
        made++
        "private-$made".toByteArray() to "ssh-ed25519 public-$made zagal"
    }

    @Test
    fun madeOnceThenKept() = runBlocking {
        assertEquals("ssh-ed25519 public-1 zagal", key().publicKey())
        val again = key()
        assertEquals("ssh-ed25519 public-1 zagal", again.publicKey())
        assertContentEquals("private-1".toByteArray(), again.privateBytes())
        assertEquals(1, made)
        assertFalse("private-1" in file.readText(), "saved sealed")
    }

    @Test
    fun aKeystoreFailureNeverReplacesTheKey() = runBlocking {
        key().publicKey()
        val saved = file.readText()
        val why = KeyStoreException("Keystore busy")
        vault.broken = why
        val key = key()
        assertSame(why, assertFailsWith<KeyUnreadableException> { key.publicKey() }.cause)
        assertFailsWith<KeyUnreadableException> { key.privateKey() }
        assertEquals(saved, file.readText())
        assertEquals(1, made)
        assertEquals(0, vault.resets)
        // It was only for now: the same key works again.
        vault.broken = null
        assertEquals("ssh-ed25519 public-1 zagal", key.publicKey())
        assertEquals("private-1", key.privateKey())
    }

    @Test
    fun aFailureAfterTheKeyWasLoadedSaysSoToo() = runBlocking {
        val key = key()
        key.publicKey()
        vault.broken = KeyStoreException("Keystore busy")
        assertFailsWith<KeyUnreadableException> { key.privateBytes() }
        assertEquals(1, made)
    }

    @Test
    fun aDamagedFileIsNotAFreshInstall() = runBlocking {
        for (text in listOf("", "ssh-ed25519 public-0 zagal")) {
            file.writeText(text)
            assertFailsWith<KeyUnreadableException> { key().publicKey() }
            assertEquals(text, file.readText())
        }
        assertEquals(0, made)
    }

    @Test
    fun aFreshInstallWithoutAKeystoreMakesNoKey() = runBlocking {
        vault.broken = KeyStoreException("no Keystore")
        assertFailsWith<KeyStoreException> { key().publicKey() }
        assertFalse(file.exists())
        assertEquals(0, vault.resets)
    }

    @Test
    fun regeneratingReplacesAKeyThatCannotBeOpened() = runBlocking {
        val old = key().publicKey()
        vault.broken = KeyStoreException("Keystore key gone")
        val key = key()
        assertFailsWith<KeyUnreadableException> { key.publicKey() }
        val new = key.regenerate()
        assertNotEquals(old, new)
        assertEquals(1, vault.resets)
        assertEquals(new, key.publicKey())
        assertEquals(new, key.public.value)
        assertEquals(new, key().publicKey())
    }

    @Test
    fun regeneratingKeepsAKeystoreKeyThatWorks() = runBlocking {
        val key = key()
        key.publicKey()
        key.regenerate()
        assertEquals(0, vault.resets)
        assertTrue("public-2" in key.publicKey())
    }
}
