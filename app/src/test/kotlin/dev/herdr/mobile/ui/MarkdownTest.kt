package dev.herdr.mobile.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class MarkdownTest {
    @Test
    fun blocksAreReadAsWritten() {
        val source = """
            # Plan **A**
            Two lines
            of words.

            - one
              goes on
              - nested
            2. two
            ---
            > a quote
            > goes on

            ```kotlin
            val x = 1

            # not a heading | nor | a table
            ```
            | Name | Cost |
            |:-----|-----:|
            | a `x|y` | 1 \| 2 |
            | b |
        """.trimIndent()
        assertEquals(
            listOf(
                Block.Heading(1, "Plan **A**"),
                Block.Paragraph("Two lines\nof words."),
                Block.Item("•", 0, "one\ngoes on"),
                Block.Item("•", 1, "nested"),
                Block.Item("2.", 0, "two"),
                Block.Rule,
                Block.Quote("a quote\ngoes on"),
                Block.Code("val x = 1\n\n# not a heading | nor | a table"),
                Block.Table(listOf("Name", "Cost"), listOf(listOf("a `x|y`", "1 | 2"), listOf("b", ""))),
            ),
            parseMarkdown(source),
        )
    }

    @Test
    fun whatIsLeftOpenOrOnlyLooksLikeMarkdownIsText() {
        assertEquals(listOf(Block.Code("a\nb")), parseMarkdown("```\na\nb"))
        assertEquals(listOf(Block.Paragraph("#hash\na | b")), parseMarkdown("#hash\na | b"))
        assertEquals(emptyList(), parseMarkdown("\n \n"))
        // HTML is never more than its characters.
        val html = "<script>alert(1)</script> <b>x</b>"
        assertEquals(listOf(Block.Paragraph(html)), parseMarkdown(html))
        assertEquals(listOf(Run(html)), parseInline(html))
    }

    @Test
    fun wordsKeepTheirMarks() {
        assertEquals(
            listOf(Run("Use "), Run("a * b", setOf(Mark.Code)), Run(" and "), Run("very ", setOf(Mark.Bold)), Run("x", setOf(Mark.Bold, Mark.Code)), Run(".")),
            parseInline("Use `a * b` and **very `x`**."),
        )
        assertEquals(listOf(Run("so", setOf(Mark.Italic)), Run(" snake_case_name 2 * 3 * 4 **open `tick *x*")), parseInline("*so* snake_case_name 2 * 3 * 4 **open `tick \\*x\\*"))
        assertEquals(listOf(Run("a ` b", setOf(Mark.Code))), parseInline("`` a ` b ``"))
    }
}
