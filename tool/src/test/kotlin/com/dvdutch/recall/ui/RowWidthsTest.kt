package com.dvdutch.recall.ui

import com.dvdutch.recall.api.ClozeNode
import com.dvdutch.recall.api.DetailsNode
import com.dvdutch.recall.api.ImageNode
import com.dvdutch.recall.api.RenderNode
import com.dvdutch.recall.api.RowCell
import com.dvdutch.recall.api.RowNode
import com.dvdutch.recall.api.RuleNode
import com.dvdutch.recall.api.TextNode
import com.dvdutch.recall.api.TextRun
import com.dvdutch.recall.api.UnsupportedNode
import com.dvdutch.recall.compiler.InlineFlow
import com.dvdutch.recall.compiler.compileHtml
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [rowCellWidths] and [ContentMeasure]: a row's columns share the width as a browser's flex row
 * does, so a column is never narrower than its widest word while another has room to give; and
 * [fitRow], which keeps the lines of text in a row, like a verb's three forms, looking alike.
 */
class RowWidthsTest {

    /** Words needing [min] px, [max] on one line. */
    private fun words(min: Int, max: Int = min) = ContentWidth(min.toFloat(), max.toFloat())

    private fun widths(available: Int, weights: List<Float?>, vararg content: ContentWidth): List<Int>? =
        rowCellWidths(available.toFloat(), weights, content.toList())?.map { Math.round(it) }

    // --- sharing the width ---------------------------------------------------

    @Test
    fun `columns whose words fit keep the shares the card gives them`() {
        assertEquals(listOf(300, 300, 300), widths(900, listOf(1f, 1f, 1f), words(100), words(250), words(0)))
        assertEquals(listOf(160, 640, 160), widths(960, listOf(.25f, 1f, .25f), words(40), words(500), words(110)))
    }

    @Test
    fun `a column too narrow for its widest word is given the room, and the others give it up`() {
        assertEquals(listOf(190, 260, 190), widths(640, listOf(1f, 1f, 1f), words(150), words(260), words(190)))
    }

    @Test
    fun `giving way never leaves another column too narrow`() {
        // 300 for the second leaves 170 each, too little for the third's 180.
        assertEquals(listOf(160, 300, 180), widths(640, listOf(1f, 1f, 1f), words(100), words(300), words(180)))
    }

    @Test
    fun `when the words can't all fit, every column gives up the same part`() {
        assertEquals(listOf(400, 320, 240), widths(960, listOf(1f, 1f, 1f), words(500), words(400), words(300)))
    }

    @Test
    fun `a row that no size of text would fit is left to its weights`() {
        // A web address in one cell: shrinking its neighbours' text to nothing wouldn't save it.
        assertNull(widths(960, listOf(.25f, 1f, .25f), words(40), words(2500), words(110)))
    }

    @Test
    fun `a corner with no weight is as wide as its content`() {
        assertEquals(listOf(40, 750, 170), widths(960, listOf(null, 1f, null), words(40), words(500), words(110, 170)))
    }

    @Test
    fun `a long corner wraps rather than squeeze the others out`() {
        val got = assertNotNull(widths(960, listOf(null, 1f, null), words(200, 2000), words(300), words(110, 170)))
        assertEquals(listOf(550, 300, 110), got)
    }

    @Test
    fun `an empty cell needs nothing`() {
        // The corners a card hides on its front.
        assertEquals(listOf(160, 640, 160), widths(960, listOf(.25f, 1f, .25f), words(0), words(600), words(0)))
        assertEquals(listOf(0, 960, 0), widths(960, listOf(null, 1f, null), words(0), words(600), words(0)))
        assertEquals(listOf(0, 0), widths(0, listOf(1f, 1f), words(0), words(0)))
    }

    @Test
    fun `a picture is never squeezed out by the words beside it`() {
        val picture = ContentWidth(min = 0f, max = 960f)
        assertEquals(listOf(460, 500), widths(960, listOf(1f, 1f), picture, words(500)))
        assertNull(widths(960, listOf(1f, 1f), picture, words(1000)))
    }

    @Test
    fun `whatever the row, its columns fill it and hold their words when they can`() {
        val random = Random(7)
        repeat(2000) {
            val available = random.nextInt(100, 1200)
            val cells = random.nextInt(2, 5)
            val weights = List(cells) { if (random.nextInt(3) == 0) null else random.nextInt(1, 5) / 4f }
            val content = List(cells) { random.nextInt(0, 400).let { min -> words(min, min + random.nextInt(0, 900)) } }
            val needed = content.map { it.min }.sum()
            val got = rowCellWidths(available.toFloat(), weights, content)
            val case = "$available px, $weights, $content -> $got"
            if (needed * MIN_WORD_FIT > available) {
                assertNull(got, case)
            } else if (got != null) {
                assertTrue(got.sum() <= available + 0.1f, "overflows: $case")
                if (weights.any { it != null }) assertEquals(available.toFloat(), got.sum(), 0.1f, "leaves room: $case")
                val share = minOf(1f, available / needed)
                got.zip(content) { width, c -> assertTrue(width >= c.min * share - 0.1f, "too narrow: $case") }
            }
        }
    }

    // --- what content needs --------------------------------------------------

    /** A made-up font: every letter is 10 px wide at full size. */
    private val measure = ContentMeasure(em = 20f, room = 1000f) { runs, scale ->
        val text = runs.joinToString("") { it.s }
        ContentWidth(min = text.split(' ').maxOf { it.length } * 10f * scale, max = text.length * 10f * scale)
    }

    private fun text(s: String, scale: Float = 1f) = TextNode(listOf(TextRun(s)), scale = scale)
    private fun cell(vararg nodes: RenderNode) = RowCell(nodes.toList(), weight = 1f)

    /** What [nodes] take in a cell with no neighbours. */
    private fun need(vararg nodes: RenderNode): ContentWidth = measure.cells(listOf(cell(*nodes))).single()

    @Test
    fun `text needs its widest word, at the size it is set`() {
        assertEquals(ContentWidth(50f, 90f), need(text("one three")))
        assertEquals(ContentWidth(25f, 45f), need(text("one three", scale = 0.5f)))
    }

    @Test
    fun `stacked lines need the widest of them`() {
        assertEquals(ContentWidth(80f, 110f), need(text("ab cd ef gh"), RuleNode(), text("whatever")))
    }

    @Test
    fun `neighbouring cells keep a gap between their words`() {
        // 0.3 of the 20 px text size, half of it on each side that has a neighbour.
        val widths = measure.cells(listOf(cell(text("one")), cell(text("two")), cell(text("three"))))
        assertEquals(listOf(30f + 3f, 30f + 6f, 50f + 3f), widths.map { it.min })
    }

    @Test
    fun `an empty cell needs no gap, and nor does the one beside it`() {
        // The corners of a header, hidden on the card's front.
        assertEquals(listOf(0f, 30f, 0f), measure.cells(listOf(cell(), cell(text("two")), cell())).map { it.min })
    }

    @Test
    fun `a row inside a column needs room for all of its cells`() {
        val row = RowNode(listOf(cell(text("three")), cell(text("seventeen"))))
        assertEquals(ContentWidth(50f + 6f + 90f, 50f + 6f + 90f), need(row))
    }

    @Test
    fun `a list item needs its marker column too`() {
        val marked = TextNode(listOf(TextRun("• ", marker = true), TextRun("three")), indent = 2)
        assertEquals(50f + 2 * LIST_INDENT_EM * 20f, need(marked).min)
    }

    @Test
    fun `a cloze needs its answer, or its hint while hidden`() {
        assertEquals(60f, need(ClozeNode(state = "revealed", text = "answer")).min)
        assertEquals(60f, need(ClozeNode(state = "hidden", hint = "hint")).min)
        assertEquals(50f, need(ClozeNode(state = "hidden")).min)
    }

    @Test
    fun `a collapsed section's body doesn't count until it is opened`() {
        val section = DetailsNode(summary = listOf(TextRun("more")), body = listOf(text("unquestionably")))
        val step = LIST_INDENT_EM * 20f
        assertEquals(40f + step, need(section).min)
        val open = ContentMeasure(em = 20f, room = 1000f, isOpen = { true }) { runs, _ ->
            (runs.sumOf { it.s.length } * 10f).let { ContentWidth(it, it) }
        }
        assertEquals(140f + step, open.cells(listOf(cell(section))).single().min)
    }

    @Test
    fun `a picture takes what it is given, and hidden or silent content nothing`() {
        assertEquals(0f, need(ImageNode("map.png")).min)
        assertEquals(1000f, need(ImageNode("map.png")).max)
        assertEquals(0f, need(UnsupportedNode("video")).min)
        assertEquals(1000f, need(UnsupportedNode("video")).max)
        assertEquals(ContentWidth(0f, 0f), need(UnsupportedNode("audio")))
        assertEquals(ContentWidth(0f, 0f), need())
    }

    // --- lines of text side by side ------------------------------------------

    private fun fit(available: Int, vararg cells: RowCell) = fitRow(cells.toList(), available.toFloat(), measure)
    private fun FittedRow.text(i: Int) = cells[i].nodes.single() as TextNode
    private fun FittedRow.texts() = cells.indices.map { i -> text(i).runs.joinToString("") { it.s } }

    @Test
    fun `short forms with room for them stay on one line`() {
        val row = fit(300, cell(text("I am")), cell(text("you are")), cell(text("they are")))
        assertEquals(listOf("I am", "you are", "they are"), row.texts())
        assertEquals(listOf(1f, 1f, 1f), row.cells.indices.map { row.text(it).scale })
    }

    @Test
    fun `when one form needs two lines, all of them take two`() {
        // "I go" would fit its third of the row; "they went" (90 px and its gap) wouldn't.
        val row = fit(270, cell(text("I go")), cell(text("you go")), cell(text("they went")))
        assertEquals(listOf("I\ngo", "you\ngo", "they\nwent"), row.texts())
    }

    @Test
    fun `a form that would touch its neighbour counts as not fitting`() {
        // 90 px of text in 90 px columns: on one line, but with nothing between them.
        assertEquals(listOf("I\ngo", "they\nwent", "they\nwent"), fit(270, cell(text("I go")), cell(text("they went")), cell(text("they went"))).texts())
        assertEquals(listOf("I go", "they went", "they went"), fit(300, cell(text("I go")), cell(text("they went")), cell(text("they went"))).texts())
    }

    @Test
    fun `only rows of two-word texts break alike`() {
        val phrase = fit(200, cell(text("a few words here")), cell(text("I go")))
        assertEquals(listOf("a few words here", "I go"), phrase.texts())
        val spoken = TextNode(listOf(TextRun("you went"), TextRun("", audioTrack = 0)))
        assertEquals(listOf("I go", "you went"), fit(120, cell(text("I go")), cell(spoken)).texts())
        val alone = fit(150, cell(text("I go")), cell(text("seventeen")))
        assertEquals(listOf("I go", "seventeen"), alone.texts())
    }

    @Test
    fun `a row with no width to share does no harm`() {
        assertEquals(listOf("I go", "you go"), fit(0, cell(text("I go")), cell(text("you go"))).texts())
        assertEquals(listOf(emptyList<RenderNode>(), emptyList()), fit(0, cell(), cell()).cells.map { it.nodes })
    }

    @Test
    fun `the break keeps the words' own styles`() {
        val styled = TextNode(listOf(TextRun("they "), TextRun("went", b = true)), scale = 0.5f)
        val row = fit(80, cell(styled), cell(text("I go")))
        assertEquals(listOf(TextRun("they\n"), TextRun("went", b = true)), row.text(0).runs)
        assertEquals(0.5f, row.text(0).scale)
    }

    @Test
    fun `texts that have to shrink all shrink alike, and keep their gap`() {
        // 50 + 90 + 40 px of words and 2 gaps of 6 in 144 px: 75% of all of it.
        val row = fit(144, cell(text("three")), cell(text("seventeen", scale = 0.5f), text("seventeen")), cell(text("four")))
        val widths = assertNotNull(row.widths)
        assertEquals(listOf(53f, 96f, 43f).map { it * 0.75f }, widths)
        // A shade under 75%, so that rounding in the font can't break a word again.
        assertEquals(listOf(0.735f, 0.735f), listOf(row.text(0).scale, row.text(2).scale))
        // A cell that is more than a piece of text looks after its own.
        assertEquals(listOf(0.5f, 1f), row.cells[1].nodes.map { (it as TextNode).scale })
    }

    @Test
    fun `a row left to its weights keeps its cells as they are`() {
        val cells = listOf(cell(text("one two")), cell(text("a".repeat(200))))
        val row = fitRow(cells, 300f, measure)
        assertNull(row.widths)
        assertEquals(cells, row.cells)
    }

    // --- the cards this is for -----------------------------------------------

    /** The LP3's card text, near enough: 78.75 px (30sp), 42 px to a Cyrillic letter, on a 920 px line. */
    private val phone = ContentMeasure(em = 78.75f, room = LINE) { runs, scale ->
        val text = runs.joinToString("") { it.s }
        ContentWidth(min = text.split(' ').maxOf { it.length } * 42f * scale, max = text.length * 42f * scale)
    }

    /** A Russian Core 5000 verb card laid out on the phone: its header's columns, and its three forms. */
    private fun verbCard(ya: String, ty: String, oni: String): Pair<List<Float>, List<Form>> {
        val css = """
            .prettify-flashcard { font-size: 28px }
            .header-container { display: flex; justify-content: space-between }
            .left-text { flex: .25; font-size: 10px } .right-text { flex: .25; font-size: 10px }
            .center-text { flex: 1; text-align: center }
            .prettify-field--form { font-size: 14px }
            .form-container { display: flex; justify-content: space-between }
            .column { flex: 1; text-align: center } .left { text-align: left } .right { text-align: right }
        """.trimIndent()
        val html = """
            <div class="prettify-flashcard"><div class="header-container">
              <div class="left-text">120</div>
              <div class="center-text"><div class="prettify-field--front">глагол</div>
                <div class="prettify-field--form"><div class="form-container">
                  <span class="column left">я $ya</span>
                  <span class="column">ты $ty</span>
                  <span class="column right">они $oni</span>
                </div></div>
              </div>
              <div class="right-text">D 100</div>
            </div></div>
        """.trimIndent()
        val card = InlineFlow.apply(compileHtml(html, side = "back", css = css)).single() as RowNode
        val header = fitRow(card.cells, LINE, phone)
        val columns = assertNotNull(header.widths)
        val forms = header.cells[1].nodes.first { it is RowNode } as RowNode
        val row = fitRow(forms.cells, columns[1], phone)
        return columns to row.cells.zip(assertNotNull(row.widths)) { cell, width ->
            val text = cell.nodes.single() as TextNode
            Form(text.runs.joinToString("") { it.s }, text.scale, width)
        }
    }

    /** One of the three forms as drawn, in a column [width] px wide. */
    private data class Form(val text: String, val scale: Float, val width: Float) {
        val word: Float get() = text.split(' ', '\n').maxOf { it.length } * 42f * scale
    }

    @Test
    fun `the shortest verb forms sit on one line in three equal columns`() {
        val (columns, forms) = verbCard("ем", "ешь", "едят")
        columns.zip(listOf(LINE / 6, LINE * 2 / 3, LINE / 6)) { got, share -> assertEquals(share, got, 0.1f) }
        for (form in forms) assertEquals(LINE * 2 / 9, form.width, 0.1f)
        assertEquals(listOf("я ем", "ты ешь", "они едят"), forms.map { it.text })
    }

    @Test
    fun `a form that fits on one line still lines up with the two that don't`() {
        // Nearly half of the deck's verbs: "я говорю" fits its column, the other two don't.
        val (_, forms) = verbCard("говорю", "говоришь", "говорят")
        assertEquals(listOf("я\nговорю", "ты\nговоришь", "они\nговорят"), forms.map { it.text })
    }

    @Test
    fun `long verb forms keep whole, the corners giving way`() {
        // 12 letters need 252 px, where an equal third of the middle column has 204.
        val (columns, forms) = verbCard("открываюсь", "открываешься", "открываются")
        assertTrue(columns[1] > LINE * 2 / 3 + 50f, "the middle column grows: $columns")
        for (form in forms) assertTrue(form.scale == 0.5f && form.word < form.width, "$form")
        assertTrue(columns[0] >= 45f && columns[2] >= 45f, "the corners keep their labels whole: $columns")
    }

    @Test
    fun `the longest verb forms shrink a little, all alike, and don't touch`() {
        val (_, forms) = verbCard("останавливаюсь", "останавливаешься", "останавливаются")
        assertEquals(1, forms.map { it.scale }.distinct().size, "$forms")
        assertTrue(forms[0].scale / 0.5f in 0.75f..0.9f, "$forms")
        // Centred in their columns, the words are half of each column's spare width from its edge.
        val spare = forms.map { (it.width - it.word) / 2 }
        for ((a, b) in spare.zipWithNext()) assertTrue(a + b >= 15f, "only ${a + b} px between two of $forms")
    }

    private companion object {
        /** The width of a line of card text on the LP3, in px. */
        const val LINE = 920f
    }
}
