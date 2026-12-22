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
import com.dvdutch.recall.compiler.compileHtml
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [rowCellWidths] and [ContentMeasure]: a row's columns share the width as a browser's flex row
 * does, so a column is never narrower than its widest word while another has room to give.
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
        // A quarter of the 20 px text size, half of it on each side that has a neighbour.
        val widths = measure.cells(listOf(cell(text("one")), cell(text("two")), cell(text("three"))))
        assertEquals(listOf(30f + 2.5f, 30f + 5f, 50f + 2.5f), widths.map { it.min })
        // An empty cell needs no room, not even for a gap.
        assertEquals(ContentWidth(0f, 0f), measure.cells(listOf(cell(), cell(text("two")))).first())
    }

    @Test
    fun `a row inside a column needs room for all of its cells`() {
        val row = RowNode(listOf(cell(text("three")), cell(text("seventeen"))))
        assertEquals(ContentWidth(50f + 5f + 90f, 50f + 5f + 90f), need(row))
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

    // --- the cards this is for -----------------------------------------------

    /** The LP3's card text, near enough: 78.75 px (30sp), 42 px to a Cyrillic letter, on a 920 px line. */
    private val phone = ContentMeasure(em = 78.75f, room = LINE) { runs, scale ->
        val text = runs.joinToString("") { it.s }.trim()
        ContentWidth(min = text.split(' ').maxOf { it.length } * 42f * scale, max = text.length * 42f * scale)
    }

    /** The header and nested verb-form rows of a Russian Core 5000 verb card, laid out on the phone. */
    private fun verbCard(ya: String, ty: String, oni: String): Pair<List<Float>, List<Pair<Float, Float>>> {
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
        val header = compileHtml(html, side = "back", css = css).single() as RowNode
        fun widths(row: RowNode, available: Float) =
            assertNotNull(rowCellWidths(available, row.cells.map { it.weight }, phone.cells(row.cells)))
        val columns = widths(header, LINE)
        val forms = header.cells[1].nodes.first { it is RowNode } as RowNode
        return columns to widths(forms, columns[1]).zip(listOf(ya, ty, oni).map { it.length * 21f })
    }

    @Test
    fun `short verb forms sit in three equal columns`() {
        val (columns, forms) = verbCard("знаю", "знаешь", "знают")
        columns.zip(listOf(LINE / 6, LINE * 2 / 3, LINE / 6)) { got, share -> assertEquals(share, got, 0.1f) }
        for ((width, _) in forms) assertEquals(LINE * 2 / 9, width, 0.1f)
    }

    @Test
    fun `long verb forms keep whole, the corners giving way`() {
        // 14 letters need 294 px, where an equal third of the middle column has 204.
        val (columns, forms) = verbCard("открываюсь", "разговариваешь", "открываются")
        assertTrue(columns[1] > LINE * 2 / 3 + 50f, "the middle column grows: $columns")
        for ((width, word) in forms) assertTrue(width >= word, "$word px of word in $width px: $forms")
    }

    @Test
    fun `the longest verb forms shrink a little, all alike`() {
        val (_, forms) = verbCard("останавливаюсь", "останавливаешься", "останавливаются")
        val fits = forms.map { (width, word) -> width / word }
        for (fit in fits) assertTrue(fit in 0.85f..1f, "$fits")
        assertTrue(fits.max() - fits.min() < 0.03f, "$fits")
    }

    private companion object {
        /** The width of a line of card text on the LP3, in px. */
        const val LINE = 920f
    }
}
