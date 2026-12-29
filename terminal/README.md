# terminal

The terminal view: libghostty-vt drawn by an Android `View`.

- `ghostty/`: [ghostty](https://github.com/ghostty-org/ghostty) as a git
  submodule, pinned to v1.4.0, for its `ghostty-vt` Zig module.
- `native/`: the JNI bridge in Zig (`src/jni.zig`), with `ghostty-vt` compiled
  in. Gradle runs `zig build` (version in the root `mise.toml`) for arm64-v8a
  and x86_64, the only ABIs supported, into `libherdrterminal.so` (16 KB
  pages). `JNI_OnLoad` registers the natives, so the Zig functions keep short
  names and nothing else is exported.
- `src/main/kotlin`: the view, input and extra-keys bar.
- `vendor/fonts`: shipped as assets for what Android's fonts lack. Symbols
  Nerd Font Mono for Nerd glyphs; Noto Sans Symbols 2 (OFL), subset to the
  arrows, technical symbols (`⏵`), shapes, braille, dingbats and legacy
  computing blocks a TUI draws:
  `pyftsubset NotoSansSymbols2-Regular.ttf --unicodes=U+2190-21FF,U+2300-23FF,U+2460-24FF,U+25A0-25FF,U+2600-26FF,U+2700-27BF,U+27C0-27FF,U+2800-28FF,U+2900-297F,U+2B00-2BFF,U+1F780-1F7FF,U+1F800-1F8FF,U+1FB00-1FBFF --layout-features= --no-hinting --desubroutinize`.

The view and JNI code are a fork of
[expo-libghostty](https://github.com/arcboxlabs/expo-libghostty) 0.8.1 (MIT,
see `LICENSE`): its Android half, without the Expo/React Native wrapper, and
changed since for this app; its C++ JNI bridge became the Zig one. ghostty's
Zig API isn't stable yet, so moving the pin means checking `native/src/jni.zig`
against it.

## API

```kotlin
class TerminalView(context: Context) : LinearLayout {
    var onInput: ((ByteArray) -> Unit)?             // bytes for the PTY
    var onResize: ((cols: Int, rows: Int) -> Unit)? // for the program: once laid out, then each new size as it settles
    var onGridSize: (() -> Unit)?                   // the grid took a new gridSize, observed or not
    var onLink: ((String) -> Boolean)?              // tap, Ctrl+click or "Open link" (OSC 8 or http(s) text); true: opened
    var onImages: ((List<Uri>) -> Unit)?            // images pasted or from the keyboard, to send
    var onObserveTap: (() -> Unit)?                 // tapped while observeOnly
    var onZoom: ((Float) -> Unit)?                  // pinched to a new font size (dp), once let go
    var observeOnly: Boolean                        // watching: the grid resizes without onResize
    var layoutMoving: Boolean                       // set while the keyboard moves: sizes wait for its end
    var held: Boolean                               // draw only the background, still parsing
    val gridSize: Pair<Int, Int>?                   // as last laid out; the grid takes it once it settles
    val gridArea: Pair<Int, Int>                    // the room it has in pixels, less the key bar
    fun commitSize()                                // ...or now: right before attaching at it
    fun attachedAt(cols: Int, rows: Int)            // the program has this size: onResize only for another
    fun write(data: ByteArray)
    fun paste(text: String)                         // the host's own text, without asking
    fun finish()                                    // stop forwarding input
    fun destroy()                                   // free native state
    fun showKeyboard()
    fun hideKeyboard()
    fun setFontSize(dp: Float)                      // default 14, clamped 4–64
    fun setTypeface(typeface: Typeface?)            // null: system monospace
    fun setLigatures(enabled: Boolean)
    fun setTheme(theme: TerminalTheme?)
    fun setKeyColors(colors: KeyColors?)
    fun setKeyBar(mode: KeyBarMode)                 // ALWAYS (default), TYPING, OFF
    fun setClipboardWrite(allowed: Boolean)         // programs copying (OSC 52); default on
    fun takeHardwareKey(event: KeyEvent): Boolean   // a keyboard key while focus is elsewhere
    val cellPixels: Pair<Int, Int>                  // cell size in px, for display facts
}
data class TerminalTheme(background, foreground, cursorColor,
    selectionBackground, selectionForeground, palette: List<String?>?)
data class KeyColors(background, key, foreground, activeKey, activeForeground)
```

Colors are strings in ghostty syntax (`#rrggbb`, X11 names).

**The soft keyboard** is the host's to make room for: in an edge-to-edge window
it covers the view, which doesn't pad itself. Lay the view out above it (in
Compose, `Modifier.imePadding()`) and the key bar rides on it. Set
`layoutMoving` while it slides (`WindowInsets.ime` isn't at
`WindowInsets.imeAnimationTarget`).

**Sizes** settle before anything takes them: the grid and the program get the
last one, together, once nothing has moved for 150 ms (nor `layoutMoving`, nor a
pinch); the first layout, `commitSize()` and the end of `observeOnly` don't
wait. Until then the grid is drawn as it was, shifted so its last lines stay in
view. A size that comes back to where it was changes nothing, so a live stream
never has to be attached again for a resize.

**Threading:** main thread only. Every method must be called on it and every
callback fires on it. `write` parses before it returns, so grant credit for the
bytes then. Drawing happens on the next Choreographer frame. Call `destroy()`
when the view leaves for good.
