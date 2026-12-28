// An option's preview, written in Markdown by an agent: headings, lists,
// tables, quotes, code, `code` and **bold**, drawn with Compose's own text.
// There's no HTML here: a tag is shown as it's written.

package dev.herdr.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp

internal sealed interface Block {
    data class Heading(val level: Int, val text: String) : Block
    data class Paragraph(val text: String) : Block

    /** `mark`: its bullet or number; `depth`: how far it's nested. */
    data class Item(val mark: String, val depth: Int, val text: String) : Block
    data class Quote(val text: String) : Block
    data class Code(val text: String) : Block

    /** Every row has as many cells as the header. */
    data class Table(val header: List<String>, val rows: List<List<String>>) : Block
    data object Rule : Block
}

internal enum class Mark { Code, Bold, Italic }

/** Words drawn one way. */
internal data class Run(val text: String, val marks: Set<Mark> = emptySet())

private val FENCE = Regex("""^ {0,3}(`{3,}|~{3,})[^`]*$""")
private val HEADING = Regex("""^ {0,3}(#{1,6})(?:\s+(.*?))?(?:\s+#+)?\s*$""")
private val RULE = Regex("""^ {0,3}(?:(?:-\s*){3,}|(?:\*\s*){3,}|(?:_\s*){3,})$""")
private val ITEM = Regex("""^(\s*)([-*+]|\d{1,9}[.)])\s+(.*)$""")
private val QUOTE = Regex("""^ {0,3}>\s?(.*)$""")
private val DIVIDER = Regex("""^\s*\|?\s*:?-+:?\s*(?:\|\s*:?-+:?\s*)*\|?\s*$""")

/** A table row's cells; `\|` and a bar in `` `code` `` are part of one. */
private fun cells(line: String): List<String> {
    val row = line.trim().removePrefix("|")
    val out = mutableListOf<String>()
    val cell = StringBuilder()
    var code = false
    var i = 0
    while (i < row.length) {
        val c = row[i]
        when {
            c == '\\' && row.getOrNull(i + 1) == '|' -> {
                cell.append('|')
                i++
            }
            c == '|' && !code -> {
                out += cell.toString().trim()
                cell.clear()
            }
            else -> {
                // Only a pair is code.
                if (c == '`' && (code || row.indexOf('`', i + 1) > 0)) code = !code
                cell.append(c)
            }
        }
        i++
    }
    if (cell.isNotBlank()) out += cell.toString().trim()
    return out
}

internal fun parseMarkdown(source: String): List<Block> {
    val lines = source.replace("\r\n", "\n").replace("\t", "    ").lines()
    val blocks = mutableListOf<Block>()
    val words = mutableListOf<String>()
    fun flush() {
        if (words.isNotEmpty()) blocks += Block.Paragraph(words.joinToString("\n") { it.trim() })
        words.clear()
    }
    var i = 0
    while (i < lines.size) {
        val line = lines[i++]
        val fence = FENCE.find(line)?.groupValues?.get(1)
        val heading = HEADING.find(line)
        val item = ITEM.find(line)
        val quote = QUOTE.find(line)
        when {
            fence != null -> {
                flush()
                val body = mutableListOf<String>()
                // One that's never closed runs to the end.
                while (i < lines.size) {
                    val next = lines[i++]
                    if (next.trim().let { it.length >= fence.length && it.all { c -> c == fence[0] } }) break
                    body += next
                }
                blocks += Block.Code(body.joinToString("\n"))
            }
            line.isBlank() -> flush()
            heading != null -> {
                flush()
                blocks += Block.Heading(heading.groupValues[1].length, heading.groupValues[2])
            }
            RULE.matches(line) -> {
                flush()
                blocks += Block.Rule
            }
            '|' in line && i < lines.size && '|' in lines[i] + line && DIVIDER.matches(lines[i]) && cells(line).size == cells(lines[i]).size -> {
                flush()
                val header = cells(line)
                i++
                val rows = mutableListOf<List<String>>()
                while (i < lines.size && '|' in lines[i]) {
                    val row = cells(lines[i++])
                    rows += List(header.size) { row.getOrElse(it) { "" } }
                }
                blocks += Block.Table(header, rows)
            }
            item != null -> {
                flush()
                val (indent, mark, text) = item.destructured
                blocks += Block.Item(if (mark[0].isDigit()) mark else "•", minOf(indent.length / 2, 4), text)
            }
            quote != null -> {
                flush()
                val last = blocks.lastOrNull()
                val text = quote.groupValues[1]
                if (last is Block.Quote && QUOTE.matches(lines.getOrElse(i - 2) { "" })) blocks[blocks.lastIndex] = Block.Quote("${last.text}\n$text")
                else blocks += Block.Quote(text)
            }
            // An item's words going on, indented under it.
            words.isEmpty() && line[0] == ' ' && blocks.lastOrNull() is Block.Item && lines[i - 2].isNotBlank() -> {
                val last = blocks.last() as Block.Item
                blocks[blocks.lastIndex] = last.copy(text = "${last.text}\n${line.trim()}")
            }
            else -> words += line
        }
    }
    flush()
    return blocks
}

private const val ESCAPABLE = "\\`*_{}[]()#+-.!|<>~"

/** Words with their code, bold and italics. A mark without its pair is a character like any other. */
internal fun parseInline(source: String, marks: Set<Mark> = emptySet()): List<Run> {
    val runs = mutableListOf<Run>()
    val plain = StringBuilder()
    fun flush() {
        if (plain.isNotEmpty()) runs += Run(plain.toString(), marks)
        plain.clear()
    }

    /** Where `mark`, opened just before `from`, closes: against a word, not inside one for `_`. */
    fun close(mark: String, from: Int): Int {
        if (source.getOrNull(from)?.isWhitespace() != false) return -1
        var at = source.indexOf(mark, from + 1)
        while (at > 0) {
            val after = source.getOrNull(at + mark.length)
            // `**` isn't two `*`.
            val whole = mark.length > 1 || (after != mark[0] && source[at - 1] != mark[0])
            if (whole && !source[at - 1].isWhitespace() && (mark[0] == '*' || after?.isLetterOrDigit() != true)) return at
            at = source.indexOf(mark, at + 1)
        }
        return -1
    }
    var i = 0
    while (i < source.length) {
        val c = source[i]
        if (c == '\\' && source.getOrNull(i + 1)?.let { it in ESCAPABLE } == true) {
            plain.append(source[i + 1])
            i += 2
            continue
        }
        if (c == '`') {
            val ticks = source.substring(i).takeWhile { it == '`' }
            var end = source.indexOf(ticks, i + ticks.length)
            // As many as opened it, no more.
            while (end > 0 && source.getOrNull(end + ticks.length) == '`') {
                end = source.indexOf(ticks, end + source.substring(end).takeWhile { it == '`' }.length)
            }
            if (end > 0) {
                flush()
                val code = source.substring(i + ticks.length, end)
                runs += Run(if (code.isNotBlank() && code.startsWith(" ") && code.endsWith(" ")) code.substring(1, code.length - 1) else code, marks + Mark.Code)
                i = end + ticks.length
            } else {
                plain.append(ticks)
                i += ticks.length
            }
            continue
        }
        val wordBefore = source.getOrNull(i - 1)?.isLetterOrDigit() == true
        if (c == '*' || c == '_' && !wordBefore) {
            val mark = if (source.getOrNull(i + 1) == c) "$c$c" else "$c"
            val end = close(mark, i + mark.length)
            if (end > 0) {
                flush()
                runs += parseInline(source.substring(i + mark.length, end), marks + if (mark.length == 2) Mark.Bold else Mark.Italic)
                i = end + mark.length
            } else {
                plain.append(mark)
                i += mark.length
            }
            continue
        }
        plain.append(c)
        i++
    }
    flush()
    return runs
}

@Composable
private fun inline(text: String): AnnotatedString {
    val chip = MaterialTheme.colorScheme.surfaceContainerHighest
    return remember(text, chip) {
        buildAnnotatedString {
            for (run in parseInline(text)) {
                val code = Mark.Code in run.marks
                withStyle(
                    SpanStyle(
                        fontWeight = if (Mark.Bold in run.marks) FontWeight.SemiBold else null,
                        fontStyle = if (Mark.Italic in run.marks) FontStyle.Italic else null,
                        fontFamily = if (code) GeistMono else null,
                        background = if (code) chip else Color.Unspecified,
                    ),
                ) { append(run.text) }
            }
        }
    }
}

@Composable
fun Markdown(source: String, modifier: Modifier = Modifier) {
    val blocks = remember(source) { parseMarkdown(source) }
    val type = MaterialTheme.typography
    val scheme = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (block in blocks) when (block) {
            is Block.Heading -> Text(
                inline(block.text),
                style = when (block.level) {
                    1 -> type.titleMedium
                    2 -> type.titleSmall
                    else -> type.labelLarge
                },
                fontWeight = FontWeight.SemiBold,
            )
            is Block.Paragraph -> Text(inline(block.text), style = type.bodyMedium)
            is Block.Item -> Row(Modifier.padding(start = 14.dp * block.depth), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(block.mark, Modifier.widthIn(min = 12.dp), style = type.bodyMedium, color = scheme.onSurfaceVariant)
                Text(inline(block.text), Modifier.weight(1f), style = type.bodyMedium)
            }
            is Block.Quote -> {
                val rule = scheme.outline
                Text(
                    inline(block.text),
                    Modifier.drawBehind { drawRect(rule, size = Size(3.dp.toPx(), size.height)) }.padding(start = 12.dp),
                    style = type.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
            is Block.Code -> Text(
                block.text,
                Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(scheme.surfaceContainerLowest)
                    .horizontalScroll(rememberScrollState()).padding(10.dp),
                style = type.bodySmall.copy(fontFamily = GeistMono),
                softWrap = false,
            )
            is Block.Table -> Grid(block)
            Block.Rule -> HorizontalDivider()
        }
    }
}

/** A table: each column as wide as its widest cell, up to a limit; all of it scrolls sideways. */
@Composable
private fun Grid(table: Block.Table) {
    val columns = table.header.size
    val rows = listOf(table.header) + table.rows
    val rule = MaterialTheme.colorScheme.outlineVariant
    val style: TextStyle = MaterialTheme.typography.bodySmall
    Layout(
        content = {
            rows.forEachIndexed { r, row ->
                for (cell in row) {
                    Text(
                        inline(cell),
                        Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                        style = style,
                        fontWeight = if (r == 0) FontWeight.SemiBold else null,
                    )
                }
            }
            repeat(rows.size - 1) { HorizontalDivider(color = rule) }
        },
        modifier = Modifier.horizontalScroll(rememberScrollState()),
    ) { measurables, _ ->
        val most = 260.dp.roundToPx()
        val cells = measurables.take(rows.size * columns)
        val widths = IntArray(columns) { c ->
            rows.indices.maxOf { r -> cells[r * columns + c].maxIntrinsicWidth(Constraints.Infinity) }.coerceAtMost(most)
        }
        val placed = cells.mapIndexed { i, m -> m.measure(Constraints.fixedWidth(widths[i % columns])) }
        val heights = IntArray(rows.size) { r -> (0 until columns).maxOf { placed[r * columns + it].height } }
        val width = widths.sum()
        val rules = measurables.drop(cells.size).map { it.measure(Constraints.fixedWidth(width)) }
        layout(width, heights.sum()) {
            var y = 0
            for (r in rows.indices) {
                var x = 0
                for (c in 0 until columns) {
                    placed[r * columns + c].place(x, y)
                    x += widths[c]
                }
                y += heights[r]
                rules.getOrNull(r)?.place(0, y)
            }
        }
    }
}
