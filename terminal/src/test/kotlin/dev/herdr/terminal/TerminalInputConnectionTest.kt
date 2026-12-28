package dev.herdr.terminal

import android.view.KeyEvent
import android.view.View
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
class TerminalInputConnectionTest {
  /** A program at a prompt: [line] is what it has, a paste in ‹›, Enter as ⏎, a chord as ^x. */
  private class Prompt : ImeSink {
    val line = StringBuilder()
    var composing = ""
    var selection = Triple(0, -1, -1)
    var reports = 0
    var restarts = 0
    var clipboard = 0
    override var modifierLit = false

    override fun type(text: String): Boolean {
      if (modifierLit && text.length == 1) {
        modifierLit = false
        line.append("^$text")
        return false
      }
      line.append(text)
      return true
    }

    override fun key(event: KeyEvent): Boolean {
      if (event.action != KeyEvent.ACTION_DOWN) return true
      when (event.keyCode) {
        KeyEvent.KEYCODE_DEL -> line.setLength(line.offsetByCodePoints(line.length, -1))
        KeyEvent.KEYCODE_ENTER -> line.append('⏎')
        else -> line.append("<${event.keyCode}>")
      }
      return true
    }

    override fun paste(text: String) {
      line.append("‹$text›")
    }

    override fun pasteClipboard() {
      clipboard++
    }

    override fun showComposing(text: String) {
      composing = text
    }

    override fun selectionChanged(cursor: Int, composingStart: Int, composingEnd: Int) {
      selection = Triple(cursor, composingStart, composingEnd)
      reports++
    }

    override fun restartInput() {
      restarts++
    }
  }

  private val prompt = Prompt()
  private val ime = TerminalInputConnection(View(RuntimeEnvironment.getApplication()), prompt)
  private val line get() = prompt.line.toString()
  private val before get() = ime.getTextBeforeCursor(100, 0).toString()

  // ── Typing ──

  @Test
  fun lettersGoAsTheyAreTyped() {
    for (c in "ls -l") ime.commitText(c.toString(), 1)
    assertEquals("ls -l", line)
    assertEquals("ls -l", before)
  }

  @Test
  fun composedTextWaitsForItsCommit() {
    ime.setComposingText("に", 1)
    ime.setComposingText("にほ", 1)
    assertEquals("", line)
    assertEquals("にほ", prompt.composing)
    ime.commitText("日本", 1)
    assertEquals("日本", line)
    assertEquals("", prompt.composing)
    ime.finishComposingText()
    assertEquals("日本", line, "sent once")
  }

  // ── Swiping ──

  @Test
  fun swipedWordsAndTheirSpaces() {
    ime.setComposingText("git", 1)
    assertEquals(Triple(3, 0, 3), prompt.selection)
    ime.finishComposingText()
    assertEquals("git", before, "the keyboard sees it needs a space")
    ime.commitText(" ", 1)
    ime.setComposingText("status", 1)
    assertEquals(Triple(10, 4, 10), prompt.selection)
    ime.commitText("status", 1)
    ime.commitText(" ", 1)
    assertEquals("git status ", line)
    assertEquals(Triple(11, -1, -1), prompt.selection)
  }

  @Test
  fun aSwipedWordTakenBackWhileComposed() {
    ime.commitText("git ", 1)
    ime.setComposingText("stays", 1)
    ime.setComposingText("", 1)
    ime.finishComposingText()
    assertEquals("git ", line)
  }

  @Test
  fun aSwipedWordTakenBackOnceSent() {
    ime.commitText("git status", 1)
    ime.deleteSurroundingText(6, 0)
    assertEquals("git ", line)
    assertEquals("git ", before)
  }

  @Test
  fun aSentWordPickedAgainFromTheSuggestions() {
    ime.commitText("git stays", 1)
    ime.setComposingRegion(4, 9)
    assertEquals("git stays", line, "nothing changes until it does")
    assertEquals(Triple(9, 4, 9), prompt.selection)
    ime.commitText("status", 1)
    assertEquals("git status", line)
    assertEquals("git status", before)
  }

  @Test
  fun aSentWordLookedAtAndLeft() {
    ime.commitText("git status", 1)
    ime.setComposingRegion(4, 10)
    ime.finishComposingText()
    ime.commitText(" ", 1)
    assertEquals("git status ", line)
  }

  @Test
  fun aSentWordComposedFurther() {
    ime.commitText("stat", 1)
    ime.setComposingRegion(0, 4)
    ime.setComposingText("statu", 1)
    assertEquals("stat", line)
    assertEquals("u", prompt.composing)
    ime.setComposingText("sta", 1)
    assertEquals("sta", line)
    ime.commitText("status", 1)
    assertEquals("status", line)
  }

  @Test
  fun deletingBeforeAComposedWord() {
    ime.commitText("a b", 1)
    ime.setComposingRegion(2, 3)
    ime.deleteSurroundingText(1, 0)
    ime.finishComposingText()
    assertEquals("ab", line)
  }

  // ── Deleting ──

  @Test
  fun oneBackspaceACharacter() {
    ime.commitText("ok 🎉", 1)
    ime.deleteSurroundingText(2, 0)
    assertEquals("ok ", line)
    ime.commitText("🎉🎉", 1)
    ime.deleteSurroundingTextInCodePoints(1, 0)
    assertEquals("ok 🎉", line)
  }

  @Test
  fun deletingWhatWasThereBefore() {
    prompt.line.append("old")
    ime.commitText("a", 1)
    ime.deleteSurroundingText(3, 0)
    assertEquals("o", line)
  }

  @Test
  fun theBackspaceKeyIsKeptTrackOf() {
    ime.commitText("lss", 1)
    ime.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
    ime.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
    assertEquals("ls", line)
    assertEquals("ls", before)
  }

  // ── Several lines ──

  @Test
  fun severalLinesArePasted() {
    for (text in listOf("ls\nrm -rf x", "ls\rpwd", "ls\r\npwd\r\n", "ls\n", "\n\n")) {
      prompt.line.clear()
      ime.commitText(text, 1)
      assertEquals("‹$text›", line)
      assertEquals("", before)
    }
  }

  @Test
  fun severalLinesComposedArePastedToo() {
    ime.setComposingText("ls\npwd", 1)
    ime.finishComposingText()
    assertEquals("‹ls\npwd›", line)
  }

  @Test
  fun aLineEndAloneIsEnter() {
    for (text in listOf("\n", "\r", "\r\n")) ime.commitText(text, 1)
    assertEquals("⏎⏎⏎", line)
  }

  @Test
  fun theKeyboardsPasteButtonAsksForTheClipboard() {
    ime.performContextMenuAction(android.R.id.paste)
    assertEquals(1, prompt.clipboard)
  }

  // ── Keys among the text ──

  @Test
  fun enterSendsTheWordFirstAndStartsOver() {
    ime.setComposingText("ls", 1)
    ime.performEditorAction(0)
    assertEquals("ls⏎", line)
    assertEquals("", before)
    ime.setComposingText("pwd", 1)
    ime.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
    assertEquals("ls⏎pwd⏎", line)
  }

  @Test
  fun aKeyFromElsewhereComesAfterTheWord() {
    ime.setComposingText("sta", 1)
    ime.settle()
    assertEquals("sta", line)
    assertEquals(1, prompt.restarts)
    ime.settle()
    assertEquals(1, prompt.restarts, "nothing was being composed")
    ime.forget()
    assertEquals("", before)
    assertEquals("sta", line)
  }

  @Test
  fun aLitModifierMakesAChordOfAComposedLetterAtOnce() {
    prompt.modifierLit = true
    ime.setComposingText("c", 1)
    assertEquals("^c", line)
    assertEquals("", prompt.composing)
    assertEquals(1, prompt.restarts)
    ime.finishComposingText()
    assertEquals("^c", line)
  }

  @Test
  fun aBatchReportsOnceButReadsBackAtOnce() {
    ime.beginBatchEdit()
    ime.commitText("git", 1)
    assertEquals("git", before)
    ime.commitText(" ", 1)
    assertEquals(0, prompt.reports)
    ime.endBatchEdit()
    assertEquals(1, prompt.reports)
    assertEquals(Triple(4, -1, -1), prompt.selection)
  }
}
