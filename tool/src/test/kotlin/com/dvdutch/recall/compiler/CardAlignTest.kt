package com.dvdutch.recall.compiler

import com.dvdutch.recall.api.BlockAlign
import com.dvdutch.recall.api.BlockAlign.CENTER
import com.dvdutch.recall.api.BlockAlign.END
import com.dvdutch.recall.api.BlockAlign.START
import com.dvdutch.recall.api.DetailsNode
import com.dvdutch.recall.api.TextNode
import com.dvdutch.recall.ui.typeAnswerAlign
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A note type's `.card` rule aligns the whole card, whether or not the template has an element
 * with that class: Anki puts the card inside one.
 */
class CardAlignTest {

    /** Anki's stock CSS for Basic, whose templates are bare text. */
    private val basic = """
        .card {
            font-family: arial;
            font-size: 20px;
            line-height: 1.5;
            text-align: center;
            color: black;
            background-color: white;
        }
    """

    private fun layout(html: String, css: String = basic) = InlineFlow.apply(compileHtml(html, "back", css))

    private fun aligns(html: String, css: String = basic): List<BlockAlign> =
        layout(html, css).filterIsInstance<TextNode>().map { it.align }

    @Test
    fun `a Basic card is centred on both sides of its rule`() {
        assertEquals(listOf(CENTER, CENTER), aligns("Capital of France?\n\n<hr id=answer>\n\nParis"))
    }

    @Test
    fun `the card's text takes whichever side its rule names`() {
        assertEquals(listOf(END), aligns("x", ".card { text-align: right }"))
        assertEquals(listOf(START), aligns("x", ".card { text-align: left }"))
        assertEquals(listOf(START), aligns("x", ".card { color: black }"))
        assertEquals(listOf(START), aligns("x", ".other { text-align: center }"))
    }

    @Test
    fun `an alignment set in the card wins, and ends with its element`() {
        assertEquals(
            listOf(CENTER, START, CENTER, END, CENTER),
            aligns("a<div style='text-align: left'>b</div>c<div class='r'>d</div>e", "$basic .r { text-align: right }"),
        )
    }

    @Test
    fun `a line that is only a cloze is centred too`() {
        assertEquals(listOf(CENTER), aligns("<span class=\"cloze\">[...]</span>"))
        assertEquals(listOf(CENTER), aligns("<span class=\"cloze\">Rome</span> is the capital"))
        assertEquals(listOf(START, CENTER), aligns("<div style='text-align: left'><span class=\"cloze\">a</span></div><span class=\"cloze\">b</span>"))
    }

    @Test
    fun `a list on the card still starts beside its markers`() {
        assertEquals(listOf(CENTER, START, START, CENTER), aligns("word<ul><li>short</li><li>a longer item</li></ul>after"))
    }

    @Test
    fun `a collapsible section is centred with the card`() {
        val details = layout("<details><summary>Hint</summary>text</details>").single() as DetailsNode
        assertEquals(CENTER, details.align)
        assertEquals(CENTER, (details.body.single() as TextNode).align)
    }

    @Test
    fun `the typed answer lines up with the question above it`() {
        assertEquals(CENTER, typeAnswerAlign(layout("Capital of Germany?<hr id=answer>")))
        assertEquals(START, typeAnswerAlign(layout("Capital of Germany?<hr id=answer>", css = "")))
        assertEquals(START, typeAnswerAlign(emptyList()))
    }
}
