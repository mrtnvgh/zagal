// An SSH private key's file, picked to import: small, and text. Whether it's
// a key is the :ssh module's to say.

package dev.herdr.mobile.session

import android.content.ContentResolver
import android.net.Uri
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** The most a key file can be; what's over isn't read. */
internal const val KEY_FILE_LIMIT = 64 shl 10

/** A picked file: its name, to show, and its text. */
class KeyFile(val name: String, val text: String)

/** Reads the key file at `uri` (blocking: call off the main thread). */
fun readKeyFile(resolver: ContentResolver, uri: Uri, now: Long = System.currentTimeMillis()): KeyFile {
    val name = fileName(about(resolver, uri).first, now)
    val bytes = resolver.openInputStream(uri)?.use { it.readAtMost(KEY_FILE_LIMIT + 1) } ?: error("Couldn't read $name")
    return try {
        KeyFile(name, keyText(name, bytes))
    } finally {
        bytes.fill(0)
    }
}

/** `bytes` as text; refused when they're too many or something else (an image, a keystore). */
internal fun keyText(name: String, bytes: ByteArray): String {
    if (bytes.size > KEY_FILE_LIMIT) error("$name is too big to be an SSH private key")
    val text = try {
        // Its decoder throws at what isn't UTF-8, where String() would make it up.
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }
    if (text == null || '\u0000' in text) error("$name isn't a text file, so it's not an SSH private key")
    if (text.isBlank()) error("$name is empty")
    // Some Windows editors put a byte order mark first.
    return text.removePrefix("\uFEFF")
}
