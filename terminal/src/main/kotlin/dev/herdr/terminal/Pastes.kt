package dev.herdr.terminal

/** Pasted text on its way to a program. */
internal object Pastes {
  private val BRACKET = "\u001b[200~".toByteArray()

  /**
   * [text] with every line end a single `\n`: the encoder makes each `\r` or
   * `\n` an Enter of its own for a program without bracketed paste, so a
   * `\r\n` would be two.
   */
  fun normalize(text: String): String = text.replace("\r\n", "\n").replace('\r', '\n')

  /** Whether an encoded paste is bracketed: the program takes it as one piece, and runs nothing in it by itself. */
  fun isBracketed(encoded: ByteArray): Boolean =
    encoded.size >= BRACKET.size && BRACKET.indices.all { encoded[it] == BRACKET[it] }
}
