package dev.herdr.ssh

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStoreException
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Seals by reversing, on one line as the real one does; [broken] is a Keystore that fails until it's reset or comes back. */
internal class FakeVault : Vault {
    var broken: Exception? = null
    var resets = 0

    override fun seal(plain: ByteArray): String {
        broken?.let { throw it }
        return Base64.getEncoder().encodeToString(plain).reversed()
    }

    override fun open(sealed: String): ByteArray {
        broken?.let { throw it }
        return Base64.getDecoder().decode(sealed.reversed())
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

    // ---- Importing

    /** A key of [type] as a file has it, encrypted when there's a [passphrase], and its public blob as in a public key line. */
    private fun keyFile(type: Int, size: Int = 0, passphrase: String? = null, pem: Boolean = false): Pair<String, String> {
        Ssh.generateKey("sets JSch up")
        val pair = if (size == 0) KeyPair.genKeyPair(JSch(), type) else KeyPair.genKeyPair(JSch(), type, size)
        val out = ByteArrayOutputStream()
        if (pem) pair.writePrivateKey(out, passphrase?.toByteArray()) else pair.writeOpenSSHv1PrivateKey(out, passphrase?.toByteArray())
        return out.toString("UTF-8") to Base64.getEncoder().encodeToString(pair.publicKeyBlob)
    }

    private fun parse(text: String, passphrase: String? = null) = Ssh.parseKey(text.toByteArray(), passphrase?.toByteArray(), "zagal@test")

    /** Parsed, it's the key it was: its public line, and a private half JSch logs in with as it is. */
    private fun assertRoundTrip(typeName: String, file: Pair<String, String>, passphrase: String? = null) {
        val (text, blob) = file
        val (private, public) = parse(text, passphrase)
        assertEquals("$typeName $blob zagal@test", public)
        assertTrue(fingerprintOf(public).startsWith("SHA256:"))
        assertTrue(String(private).startsWith("-----BEGIN OPENSSH PRIVATE KEY-----"))
        JSch().apply { addIdentity("zagal", private.copyOf(), null, null) }.identityRepository.identities.single().let {
            assertFalse(it.isEncrypted)
            assertEquals(blob, Base64.getEncoder().encodeToString(it.publicKeyBlob))
            // It signs, and the public half it came with agrees.
            val verifier = KeyPair.load(JSch(), private.copyOf(), null).verifier
            verifier.update("hello".toByteArray())
            assertTrue(verifier.verify(it.getSignature("hello".toByteArray())))
        }
    }

    @Test
    fun parsesEveryKeyType() {
        assertRoundTrip("ssh-ed25519", keyFile(KeyPair.ED25519))
        assertRoundTrip("ssh-ed448", keyFile(KeyPair.ED448))
        assertRoundTrip("ssh-rsa", keyFile(KeyPair.RSA, 2048))
        for (bits in listOf(256, 384, 521)) assertRoundTrip("ecdsa-sha2-nistp$bits", keyFile(KeyPair.ECDSA, bits))
    }

    @Test
    fun parsesEveryKeyTypeEncrypted() {
        val pass = "correct hórse"
        assertRoundTrip("ssh-ed25519", keyFile(KeyPair.ED25519, passphrase = pass), pass)
        assertRoundTrip("ssh-ed448", keyFile(KeyPair.ED448, passphrase = pass), pass)
        assertRoundTrip("ssh-rsa", keyFile(KeyPair.RSA, 2048, pass), pass)
        assertRoundTrip("ecdsa-sha2-nistp256", keyFile(KeyPair.ECDSA, 256, pass), pass)
    }

    @Test
    fun parsesPemAndPkcs8() {
        val pass = "correct horse"
        assertRoundTrip("ssh-rsa", keyFile(KeyPair.RSA, 2048, pem = true))
        assertRoundTrip("ssh-rsa", keyFile(KeyPair.RSA, 2048, pass, pem = true), pass)
        assertRoundTrip("ecdsa-sha2-nistp256", keyFile(KeyPair.ECDSA, 256, pem = true))
        assertRoundTrip("ecdsa-sha2-nistp256", keyFile(KeyPair.ECDSA, 256, pass, pem = true), pass)

        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pkcs8 = "-----BEGIN PRIVATE KEY-----\n${Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(rsa.private.encoded)}\n-----END PRIVATE KEY-----\n"
        assertTrue(parse(pkcs8).second.startsWith("ssh-rsa "))
    }

    @Test
    fun aPassphraseForAKeyWithoutOneIsIgnored() {
        val (text, blob) = keyFile(KeyPair.ED25519)
        assertEquals("ssh-ed25519 $blob zagal@test", parse(text, "not needed").second)
    }

    @Test
    fun lineEndsAndBlanksAroundAKeyDoNotMatter() {
        val file = keyFile(KeyPair.ED25519)
        val text = file.first.trim()
        for (pasted in listOf(text, "\n\n  $text \n\n", text.replace("\n", "\r\n") + "\r\n", text.replace("\n", "\r"))) {
            assertRoundTrip("ssh-ed25519", pasted to file.second)
        }
    }

    @Test
    fun whatIsGivenToParseIsTheCallersToWipe() {
        val (text, _) = keyFile(KeyPair.ED25519, passphrase = "secret")
        val bytes = text.toByteArray()
        val pass = "secret".toByteArray()
        Ssh.parseKey(bytes, pass, "zagal")
        assertContentEquals(text.toByteArray(), bytes)
        assertContentEquals("secret".toByteArray(), pass)
    }

    @Test
    fun aPublicKeyIsToldApart() {
        val lines = listOf(
            Ssh.generateKey("me@laptop").second,
            "ssh-rsa AAAAB3NzaC1yc2E= me",
            "ecdsa-sha2-nistp256 AAAAE2VjZHNh me",
            "sk-ssh-ed25519@openssh.com AAAAGnNr me",
            "ssh-dss AAAAB3NzaC1kc3M= me",
            "ssh-ed448 AAAACXNzaC1l me",
        )
        for (line in lines) {
            assertEquals(
                "That looks like a public key. Paste or pick the private key file instead.",
                assertFailsWith<InvalidKeyException> { parse("  $line\r\n") }.message,
            )
        }
    }

    @Test
    fun whatIsNoKeyIsRefused() {
        val (good, _) = keyFile(KeyPair.ED25519)
        for (text in listOf("", "  \r\n\t\n", "hello", "\u0000\u0001\u0002", "-----BEGIN OPENSSH PRIVATE KEY-----", good.take(good.length / 2))) {
            assertFailsWith<InvalidKeyException>(text) { parse(text) }
        }
        val big = assertFailsWith<InvalidKeyException> { parse(good + "\n".repeat(64 * 1024)) }
        assertTrue("too big" in big.message!!)
    }

    @Test
    fun anEncryptedKeyNeedsItsPassphrase() {
        for (text in listOf(
            keyFile(KeyPair.ED25519, passphrase = "secret").first,
            keyFile(KeyPair.RSA, 2048, "secret").first,
            keyFile(KeyPair.RSA, 2048, "secret", pem = true).first,
        )) {
            assertFailsWith<KeyPassphraseRequiredException> { parse(text) }
            assertFailsWith<KeyPassphraseRequiredException> { parse(text, "") }
            assertEquals("Wrong passphrase for this key.", assertFailsWith<InvalidKeyException> { parse(text, "Secret") }.message)
        }
    }

    @Test
    fun importingReplacesTheKeyAndSealsIt() = runBlocking {
        val key = key()
        key.publicKey()
        val (text, blob) = keyFile(KeyPair.ED25519, passphrase = "secret")
        val public = key.importKey(text, "secret")
        assertEquals("ssh-ed25519 $blob zagal", public)
        assertEquals(public, key.publicKey())
        assertEquals(public, key.public.value)
        assertEquals(0, vault.resets)
        // Sealed on disk, no longer encrypted by its passphrase, and there after a restart.
        assertFalse("PRIVATE KEY" in file.readText(), "saved sealed")
        assertFalse(File(folder.root, "ssh-key.new").exists())
        val again = key()
        assertEquals(public, again.publicKey())
        assertEquals(public, parse(again.privateKey()).second.replace("zagal@test", "zagal"))
        assertEquals(1, made)
    }

    @Test
    fun importingOnAFreshInstallMakesNoKey() = runBlocking {
        val (text, blob) = keyFile(KeyPair.ED25519)
        assertEquals("ssh-ed25519 $blob zagal", key().importKey(text))
        assertEquals("ssh-ed25519 $blob zagal", key().publicKey())
        assertEquals(0, made)
    }

    @Test
    fun aKeyThatCannotBeImportedLeavesTheOneThereWas() = runBlocking {
        val key = key()
        val old = key.publicKey()
        val saved = file.readText()
        val (encrypted, _) = keyFile(KeyPair.ED25519, passphrase = "secret")
        // Nor is a Keystore that fails just then let go of.
        for (failing in listOf(null, KeyStoreException("Keystore busy"))) {
            vault.broken = failing
            assertFailsWith<InvalidKeyException> { key.importKey("garbage") }
            assertFailsWith<InvalidKeyException> { key.importKey(encrypted, "wrong") }
            assertFailsWith<KeyPassphraseRequiredException> { key.importKey(encrypted) }
        }
        vault.broken = null
        assertEquals(saved, file.readText())
        assertEquals(0, vault.resets)
        assertEquals(old, key.public.value)
        assertEquals("private-1", key.privateKey())
        assertEquals("private-1", key().privateKey())
    }

    @Test
    fun importingReplacesAKeyThatCannotBeOpened() = runBlocking {
        key().publicKey()
        vault.broken = KeyStoreException("Keystore key gone")
        val key = key()
        assertFailsWith<KeyUnreadableException> { key.publicKey() }
        val (text, blob) = keyFile(KeyPair.ED25519)
        val public = key.importKey(text)
        assertEquals("ssh-ed25519 $blob zagal", public)
        assertEquals(1, vault.resets)
        assertEquals(public, key.publicKey())
        assertEquals(public, key().publicKey())
        assertEquals(1, made)
    }

    @Test
    fun whatIsHandedToTheParserAndTheVaultIsWiped() = runBlocking {
        val secrets = mutableListOf<ByteArray>()
        val key = PhoneKey(file, vault, parse = { bytes, pass ->
            val private = "private-0".toByteArray()
            secrets += listOf(bytes, pass!!, private)
            private to "ssh-ed25519 public-0 zagal"
        }) { error("not asked for") }
        key.importKey("text", "secret")
        assertEquals("private-0", key.privateKey())
        assertEquals(3, secrets.size)
        assertTrue(secrets.all { s -> s.all { it == 0.toByte() } })
    }
}
