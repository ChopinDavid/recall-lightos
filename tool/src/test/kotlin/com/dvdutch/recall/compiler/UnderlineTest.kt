package com.dvdutch.recall.compiler

import com.dvdutch.recall.api.TextNode
import com.dvdutch.recall.api.TextRun
import kotlin.test.Test
import kotlin.test.assertEquals

/** `<u>` and `<ins>` underline their text, like a browser (Anki's editor writes `<u>`). */
class UnderlineTest {

    private fun runs(html: String, side: String = "front") =
        (InlineFlow.apply(compileHtml(html, side)).single() as TextNode).runs

    @Test
    fun `u underlines its text`() {
        assertEquals(
            listOf(TextRun("an "), TextRun("underlined", underline = true), TextRun(" word")),
            runs("an <u>underlined</u> word"),
        )
    }

    @Test
    fun `ins underlines like u`() {
        assertEquals(listOf(TextRun("added", underline = true)), runs("<ins>added</ins>"))
    }

    @Test
    fun `underline combines with bold and italic`() {
        assertEquals(
            listOf(TextRun("both", b = true, i = true, underline = true)),
            runs("<b><i><u>both</u></i></b>"),
        )
    }

    @Test
    fun `an underlined cloze answer keeps its underline`() {
        assertEquals(
            listOf(TextRun("ACE inhibitors cause a "), TextRun("cough", b = true, underline = true)),
            runs("""ACE inhibitors cause a <span class="cloze"><u>cough</u></span>""", "back"),
        )
    }
}
