// The phone's SSH key, one per device: an ed25519 one made here, or one you
// already had, imported. The private half is kept sealed (AES-GCM, with a key
// the Android Keystore holds and never hands out) in no_backup/, which Android
// leaves out of every backup and transfer. It's opened for each login, given
// to JSch and wiped; the only other way out is [PhoneKey.privateKey] for
// showing it, which the app gates behind the device's lock.
//
// A saved key is only ever replaced by [PhoneKey.regenerate] or
// [PhoneKey.importKey]: one that can't be opened (the Keystore failing, for
// now or for good) is an error, never a reason to make another, which no host
// would take.

package dev.herdr.ssh

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.KeyStoreException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** `SHA256:…`, as `ssh-keygen -l` prints it, for a public key line. */
fun fingerprintOf(publicKey: String): String =
    fingerprint(Base64.decode(publicKey.trim().split(Regex("""\s+""")).getOrElse(1) { "" }, Base64.DEFAULT))

/**
 * There is a saved key, but it can't be opened: the Keystore refused, or what's
 * saved is damaged. It's left as it is, so a later try may work; if none does,
 * [PhoneKey.regenerate] or [PhoneKey.importKey] replaces it, once the person
 * agrees to have another key on every host.
 */
class KeyUnreadableException(cause: Throwable) : Exception(
    "This phone's SSH key is saved but can't be opened (${cause.message ?: cause.javaClass.simpleName}). " +
        "Try again; if it keeps failing, import a key your hosts already trust, or make a new one and install it on each host.",
    cause,
)

/** This install's key. */
class PhoneKey internal constructor(
    private val file: File,
    private val vault: Vault,
    /** A private key and its passphrase, as [generate] gives a new one. */
    private val parse: (ByteArray, ByteArray?) -> Pair<ByteArray, String> = { bytes, pass -> Ssh.parseKey(bytes, pass, "zagal") },
    private val generate: () -> Pair<ByteArray, String>,
) {
    /** [comment] names it in authorized_keys. */
    constructor(context: Context, comment: String) :
        this(
            File(context.noBackupFilesDir, "ssh-key"),
            KeystoreVault,
            parse = { bytes, pass -> Ssh.parseKey(bytes, pass, comment) },
            generate = { Ssh.generateKey(comment) },
        )

    private val lock = Mutex()

    /** What's on disk, and all that's kept in memory. */
    private class Saved(val public: String, val sealed: String)

    private var saved: Saved? = null

    private val _public = MutableStateFlow<String?>(null)

    /** The public half (`ssh-ed25519 AAAA… comment`) once loaded, and again each time it changes. */
    val public: StateFlow<String?> = _public.asStateFlow()

    /** The public half, made on first use. Throws [KeyUnreadableException] when there's a key that can't be opened. */
    suspend fun publicKey(): String = load().public

    /** The private half for logins (JSch only). Wipe it once handed over. Throws as [publicKey] does. */
    internal suspend fun privateBytes(): ByteArray {
        val sealed = load().sealed
        return withContext(Dispatchers.IO) { readable { vault.open(sealed) } }
    }

    /** The private half as text (OpenSSH format), to show. Ask for the device's lock first. */
    suspend fun privateKey(): String {
        val bytes = privateBytes()
        return String(bytes, Charsets.UTF_8).also { bytes.fill(0) }
    }

    /**
     * A new ed25519 key in place of this one, readable or not; returns its public
     * half. Hosts that trusted the old one won't take this, so only when the
     * person asked for it.
     */
    suspend fun regenerate(): String = lock.withLock {
        withContext(Dispatchers.IO) { make(replacing = true) }.also(::keep).public
    }

    /**
     * [privateKey] (the text of its file, with its [passphrase] if it's
     * encrypted) in place of this one, readable or not; returns its public half.
     * Throws [KeyPassphraseRequiredException] or [InvalidKeyException] when it
     * can't be used, and then the key there was is untouched.
     */
    suspend fun importKey(privateKey: String, passphrase: String? = null): String = lock.withLock {
        withContext(Dispatchers.IO) {
            val privateBytes = privateKey.toByteArray()
            val passBytes = passphrase?.toByteArray()
            // Before anything saved is touched.
            val (private, public) = try {
                parse(privateBytes, passBytes)
            } finally {
                privateBytes.fill(0)
                passBytes?.fill(0)
            }
            // In here, not after: cancelled on the way out, what's kept in memory is still what's on disk.
            val key = save(private, public, replacing = true).also(::keep)
            Log.i("Zagal", "public key: ${key.public}")
            key.public
        }
    }

    private suspend fun load(): Saved = lock.withLock {
        saved ?: withContext(Dispatchers.IO) { read() ?: make(replacing = false) }.also {
            // The public half isn't secret; it's in the log for setup scripts.
            Log.i("Zagal", "public key: ${it.public}")
            keep(it)
        }
    }

    private fun keep(key: Saved) {
        saved = key
        _public.value = key.public
    }

    /** The saved key, opened once to know it can be; null only when none was ever saved. */
    private fun read(): Saved? {
        if (!file.exists()) return null
        return readable {
            val lines = file.readLines()
            check(lines.size >= 2) { "the saved key is damaged" }
            Saved(lines[0], lines[1]).also { vault.open(it.sealed).fill(0) }
        }
    }

    private inline fun <T> readable(block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            throw KeyUnreadableException(e)
        }

    private fun make(replacing: Boolean): Saved {
        val (private, public) = generate()
        return save(private, public, replacing)
    }

    // Sealed and saved, and [private] wiped: a new file, then renamed over the
    // old, so it's never half written. A Keystore key that no longer seals goes
    // only when replacing: what it sealed goes with it.
    private fun save(private: ByteArray, public: String, replacing: Boolean): Saved {
        val key = try {
            val sealed = try {
                vault.seal(private)
            } catch (e: Exception) {
                if (!replacing) throw e
                vault.reset()
                vault.seal(private)
            }
            Saved(public, sealed)
        } finally {
            private.fill(0)
        }
        val next = File(file.parentFile, "${file.name}.new")
        FileOutputStream(next).use {
            it.write("${key.public}\n${key.sealed}\n".toByteArray())
            // On disk before the rename is: a power cut mustn't leave an empty key.
            it.fd.sync()
        }
        if (!next.renameTo(file)) error("couldn't save the SSH key")
        return key
    }
}

/** What seals the private half. */
internal interface Vault {
    fun seal(plain: ByteArray): String

    /** Throws when it can't: never an empty or made-up result. */
    fun open(sealed: String): ByteArray

    /** Lets go of the sealing key, and with it everything sealed so far. */
    fun reset()
}

/** AES-GCM with a key held by the Android Keystore. */
private object KeystoreVault : Vault {
    private const val ALIAS = "herdr.ssh"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun saved(): SecretKey? = store().getKey(ALIAS, null) as? SecretKey

    private fun make(): SecretKey {
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return gen.generateKey()
    }

    override fun seal(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, saved() ?: make())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(plain), Base64.NO_WRAP)
    }

    override fun open(sealed: String): ByteArray {
        val bytes = Base64.decode(sealed, Base64.NO_WRAP)
        // Opening never makes a key: a new one couldn't open anything.
        val key = saved() ?: throw KeyStoreException("the Keystore no longer has its key")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }

    override fun reset() = store().deleteEntry(ALIAS)
}
