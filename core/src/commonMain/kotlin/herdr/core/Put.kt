// Files for a terminal's program, as herdr-app pastes an image into a
// terminal on another machine (`terminal.paste_image`): `terminal.put`
// copies it beside the terminal, on its machine, and its path is pasted.

package herdr.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.io.encoding.Base64

/** The most one `terminal.put` takes (herdr-core `put::MAX_BYTES`). */
const val PUT_LIMIT = 8 shl 20

/**
 * A file's name with nothing a terminal would act on: no line breaks (a pasted
 * one runs the line), NULs, escapes or other control characters.
 */
fun safeName(name: String): String = clean(name).trim().ifEmpty { "file" }

private fun clean(s: String) = s.filterNot(Char::isISOControl)

/**
 * Writes `bytes` beside `terminal` (its core's address), on its machine,
 * under `name` ([safeName]; `.png` stays `.png`): where it landed, as that
 * machine sees it. Types nothing: paste [pasted] yourself.
 */
suspend fun put(client: Client, terminal: String, name: String, bytes: ByteArray): String {
    if (!client.has("terminal.put")) error("this core can't take files: update herdr-core")
    val file = safeName(name)
    if (bytes.size > PUT_LIMIT) error("$file is over ${PUT_LIMIT shr 20} MB")
    val r = client.call("terminal.put", buildJsonObject {
        put("terminal", terminal)
        put("name", file)
        put("data", Base64.encode(bytes))
    }, timeoutMs = 120_000) as? JsonObject ?: error("terminal.put: no reply")
    return r.string("path") ?: error("terminal.put: no path")
}

/**
 * Paths as a terminal pastes dropped files: each escaped for a shell,
 * space-separated, a space after the last so typing goes on after them.
 * A Windows path (`C:\…`) is quoted instead, when it needs it. Control
 * characters are dropped: none can be escaped, and a line break would run
 * what follows it.
 */
fun pasted(paths: List<String>): String = paths.joinToString(" ", postfix = " ") { path ->
    val p = clean(path)
    if (Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(p)) {
        // Inside double quotes PowerShell still reads `$(…)` and takes curly quotes for its own.
        if (p.none { it in WINDOWS_SPECIAL }) p
        else p.filterNot { it == '"' }.escaped(WINDOWS_ESCAPED, '`').let { "\"$it\"" }
    } else {
        p.escaped(SHELL_SPECIAL, '\\')
    }
}

private fun String.escaped(special: String, with: Char) = buildString {
    for (c in this@escaped) {
        if (c in special) append(with)
        append(c)
    }
}

private const val SHELL_SPECIAL = " \\\"'`\$&;|*?!#~<>()[]{}"
private const val WINDOWS_ESCAPED = "`\$\u201C\u201D\u201E"
private const val WINDOWS_SPECIAL = " \"'&()^;,|<>@#%{}\u2018\u2019\u201A\u201B" + WINDOWS_ESCAPED
