package dev.herdr.terminal

import android.text.Editable
import android.text.Selection
import android.text.SpannableStringBuilder
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection

/** Where a [TerminalInputConnection]'s input goes: the terminal view. */
internal interface ImeSink {
  /** A sticky modifier (CTRL, ALT) is lit for the next key. */
  val modifierLit: Boolean

  /** Text as typed; false when a lit modifier made a key chord of it instead. */
  fun type(text: String): Boolean

  fun key(event: KeyEvent): Boolean

  /** Text of several lines: a paste, whatever the keyboard calls it. */
  fun paste(text: String)

  /** The clipboard, asked for by the keyboard. */
  fun pasteClipboard()

  /** Text being composed, to show at the cursor; empty when none is. */
  fun showComposing(text: String)

  /** Where the cursor and the composed text (-1 to -1: none) are in [TerminalInputConnection.getEditable]. */
  fun selectionChanged(cursor: Int, composingStart: Int, composingEnd: Int)

  /** Has the keyboard start over, dropping what it's composing. */
  fun restartInput()
}

/**
 * What a keyboard types, for a program that only takes keys.
 *
 * Text being composed (CJK, a word being swiped) is held here and shown at the
 * cursor; the program gets it once it's committed, never half a word. What was
 * committed since the last key that wasn't text is remembered ([typed]), so
 * the keyboard can see what's before the cursor: that's how it knows to put a
 * space between two swiped words, and what to take back when a swiped word is
 * corrected. Corrections go to the program as backspaces and the new text.
 */
internal class TerminalInputConnection(
  view: View,
  private val sink: ImeSink,
) : BaseInputConnection(view, false) {
  /** Sent to the program, and still right before its cursor as far as is known. */
  private val typed = StringBuilder()

  /** Composed, not sent yet: after [typed]. */
  private var composing = ""

  /** How much of [typed]'s end the keyboard took up again to change: composed too, though it's been sent. */
  private var reopened = 0

  private val editable = SpannableStringBuilder()
  private var batches = 0
  private var changed = false

  override fun getEditable(): Editable = editable

  override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean = edit {
    replaceComposing(text.toString())
    sendComposing()
  }

  override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean = edit {
    // CTRL then a letter is a chord at once: nothing would commit the letter.
    val chord = text.length == 1 && composing.isEmpty() && reopened == 0 && sink.modifierLit
    replaceComposing(text.toString())
    if (chord) {
      sendComposing()
      sink.restartInput()
    }
  }

  override fun finishComposingText(): Boolean = edit { sendComposing() }

  /** The keyboard takes up a word again, to correct it. Only one that ends at the cursor can be. */
  override fun setComposingRegion(start: Int, end: Int): Boolean = edit {
    sendComposing()
    val from = minOf(start, end).coerceAtLeast(0)
    if (maxOf(start, end) == typed.length && from < typed.length) reopened = typed.length - from
  }

  override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = edit {
    takeBackReopened()
    // One backspace a character, however many UTF-16 units it is; one each
    // for what was there before this connection knew.
    val known = beforeLength.coerceIn(0, typed.length)
    backspace(typed.codePointCount(typed.length - known, typed.length) + (beforeLength - known).coerceAtLeast(0))
  }

  override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean = edit {
    takeBackReopened()
    backspace(beforeLength)
  }

  override fun performEditorAction(actionCode: Int): Boolean = edit {
    sendComposing()
    enter()
  }

  /** The keyboard's own paste button (its editing panel). */
  override fun performContextMenuAction(id: Int): Boolean {
    if (id != android.R.id.paste && id != android.R.id.pasteAsPlainText) return super.performContextMenuAction(id)
    return edit {
      sendComposing()
      sink.pasteClipboard()
    }
  }

  override fun sendKeyEvent(event: KeyEvent): Boolean {
    var taken = false
    edit {
      if (event.action == KeyEvent.ACTION_DOWN && !KeyEvent.isModifierKey(event.keyCode)) {
        sendComposing()
        val erases = event.keyCode == KeyEvent.KEYCODE_DEL && event.hasNoModifiers() && !sink.modifierLit
        if (erases) dropLast() else typed.clear()
      }
      taken = sink.key(event)
    }
    return taken || super.sendKeyEvent(event)
  }

  override fun beginBatchEdit(): Boolean {
    batches++
    return true
  }

  override fun endBatchEdit(): Boolean {
    if (batches > 0) batches--
    if (batches == 0) report()
    return batches > 0
  }

  /**
   * Sends what's being composed ahead of a key from elsewhere (the key bar, a
   * hardware keyboard), which would otherwise overtake it, or of a sticky
   * modifier, which is for what's typed after it.
   */
  fun settle() {
    if (composing.isEmpty() && reopened == 0) return
    edit { sendComposing() }
    sink.restartInput()
  }

  /** Something other than this connection's text reached the program: what's before its cursor is anyone's guess. */
  fun forget() {
    if (typed.isEmpty()) return
    edit {
      typed.clear()
      reopened = 0
    }
  }

  private inline fun edit(block: () -> Unit): Boolean {
    block()
    // At once, even in a batch: the keyboard may read it back before the batch ends.
    editable.replace(0, editable.length, typed.toString() + composing)
    Selection.setSelection(editable, editable.length)
    sink.showComposing(composing)
    changed = true
    if (batches == 0) report()
    return true
  }

  /** The text composed is now [text]; what of it was sent already and differs is taken back. */
  private fun replaceComposing(text: String) {
    if (reopened > 0) {
      val from = typed.length - reopened
      var same = 0
      while (same < reopened && same < text.length && typed[from + same] == text[same]) same++
      // Never half of a surrogate pair.
      if (same > 0 && text[same - 1].isHighSurrogate()) same--
      backspace(typed.codePointCount(from + same, typed.length))
      reopened = same
      composing = text.substring(same)
    } else {
      composing = text
    }
  }

  private fun sendComposing() {
    val text = composing
    composing = ""
    reopened = 0
    if (text.isEmpty()) return
    when {
      // Some keyboards commit Enter as text.
      text == "\n" || text == "\r" || text == "\r\n" -> enter()
      text.any { it == '\n' || it == '\r' } -> {
        typed.clear()
        sink.paste(text)
      }
      sink.type(text) -> {
        typed.append(text)
        if (typed.length > MAX_TYPED) typed.delete(0, typed.length - MAX_TYPED / 2)
        if (typed.first().isLowSurrogate()) typed.deleteCharAt(0)
      }
      else -> typed.clear()
    }
  }

  /** Unsends the reopened word, so it's all in [composing] and the text before it is the program's last. */
  private fun takeBackReopened() {
    if (reopened == 0) return
    val word = typed.substring(typed.length - reopened)
    reopened = 0
    backspace(word.codePointCount(0, word.length))
    composing = word + composing
  }

  private fun backspace(count: Int) = repeat(count) {
    dropLast()
    tap(KeyEvent.KEYCODE_DEL)
  }

  private fun dropLast() {
    if (typed.isNotEmpty()) typed.setLength(typed.offsetByCodePoints(typed.length, -1))
  }

  private fun enter() {
    typed.clear()
    tap(KeyEvent.KEYCODE_ENTER)
  }

  private fun tap(keyCode: Int) {
    sink.key(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
    sink.key(KeyEvent(KeyEvent.ACTION_UP, keyCode))
  }

  private fun report() {
    if (!changed) return
    changed = false
    val composed = reopened + composing.length
    sink.selectionChanged(
      cursor = editable.length,
      composingStart = if (composed > 0) editable.length - composed else -1,
      composingEnd = if (composed > 0) editable.length else -1,
    )
  }

  private companion object {
    /** The most of the line remembered (UTF-16 units); keyboards look a word or two back. */
    const val MAX_TYPED = 1024
  }
}
