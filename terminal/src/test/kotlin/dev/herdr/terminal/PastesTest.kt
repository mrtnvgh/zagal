package dev.herdr.terminal

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PastesTest {
  @Test
  fun everyLineEndIsOne() {
    assertEquals("a\nb\nc\nd\n\ne", Pastes.normalize("a\r\nb\nc\rd\r\n\r\ne"))
    assertEquals("one line", Pastes.normalize("one line"))
  }

  @Test
  fun bracketedOrNot() {
    assertTrue(Pastes.isBracketed("\u001b[200~ls\npwd\u001b[201~".toByteArray()))
    assertFalse(Pastes.isBracketed("ls\rpwd".toByteArray()))
    assertFalse(Pastes.isBracketed("\u001b[2".toByteArray()))
  }
}
