package com.dvdutch.recall.ui

import com.dvdutch.recall.api.ClozeNode
import com.dvdutch.recall.api.DetailsNode
import com.dvdutch.recall.api.ImageNode
import com.dvdutch.recall.api.OcclusionNode
import com.dvdutch.recall.api.RenderNode
import com.dvdutch.recall.api.RowCell
import com.dvdutch.recall.api.RowNode
import com.dvdutch.recall.api.RuleNode
import com.dvdutch.recall.api.TextNode
import com.dvdutch.recall.api.TextRun
import com.dvdutch.recall.api.UnsupportedNode

/**
 * How much width some card content takes, in px: at the least, with every word still whole
 * ([min], its widest word), and set on one line ([max]).
 */
internal data class ContentWidth(val min: Float, val max: Float)

private val NO_WIDTH = ContentWidth(0f, 0f)

/** The room a row leaves between the words of neighbouring cells, in em of the card base text. */
private const val CELL_GAP_EM = 0.25f

/**
 * Works out the [ContentWidth] of a row's cells, for [rowCellWidths]. [em] is the card base text
 * size and [room] the width of the row, in px. [measureText] sizes styled runs at a font scale;
 * the renderer does it in the card's own type. [isOpen] tells whether a collapsible section shows
 * its body.
 */
internal class ContentMeasure(
    private val em: Float,
    private val room: Float,
    private val isOpen: (DetailsNode) -> Boolean = { it.open },
    private val measureText: (runs: List<TextRun>, scale: Float) -> ContentWidth,
) {
    /** What each of a row's [cells] takes, half the gap to each neighbour included. */
    fun cells(cells: List<RowCell>): List<ContentWidth> = cells.mapIndexed { i, cell ->
        val content = column(cell.nodes)
        val neighbours = listOf(i - 1, i + 1).count { it in cells.indices }
        val gap = neighbours * CELL_GAP_EM / 2 * em
        ContentWidth(
            min = if (content.min > 0f) content.min + gap else 0f,
            max = if (content.max > 0f) content.max + gap else 0f,
        )
    }

    private fun column(nodes: List<RenderNode>): ContentWidth = nodes.map(::node).fold(NO_WIDTH, ::widest)

    private fun node(node: RenderNode): ContentWidth = when (node) {
        is TextNode -> text(node.runs, node.scale, steps = node.indent)
        is ClozeNode -> text(listOf(TextRun(node.text ?: "[${node.hint ?: "..."}]", b = true)))
        is RowNode -> cells(node.cells).fold(NO_WIDTH) { sum, it -> ContentWidth(sum.min + it.min, sum.max + it.max) }
        is DetailsNode -> {
            // The chevron takes a list step, which the body lines up past.
            val steps = node.indent + 1
            val summary = text(node.summary.orEmpty(), node.scale, steps)
            if (isOpen(node)) widest(summary, stepIn(column(node.body), steps)) else summary
        }
        is ImageNode, is OcclusionNode -> anyWidth
        is UnsupportedNode -> if (node.kind == AUDIO_NODE_KIND) NO_WIDTH else anyWidth
        is RuleNode -> NO_WIDTH
    }

    /** Content that takes whatever width it is given, like a picture. */
    private val anyWidth = ContentWidth(min = 0f, max = room)

    /** Text [steps] list steps in; its marker, if any, sits in the last of them. */
    private fun text(runs: List<TextRun>, scale: Float = 1f, steps: Int = 0): ContentWidth =
        stepIn(measureText(runs.filterNot { it.marker }, scale), steps)

    private fun stepIn(content: ContentWidth, steps: Int): ContentWidth {
        val indent = steps * LIST_INDENT_EM * em
        return ContentWidth(content.min + indent, content.max + indent)
    }

    private fun widest(a: ContentWidth, b: ContentWidth) = ContentWidth(maxOf(a.min, b.min), maxOf(a.max, b.max))
}

/**
 * The width of each cell of a row [available] px wide, shared out as a browser's flex row does it.
 * A cell with a weight (`flex: 1`) takes its share of the row, and one without is as wide as its
 * [content]; but none gets less than its widest word needs while another has room to give.
 *
 * When the widest words don't fit side by side even so, every cell gives up the same part, so
 * their text shrinks alike ([wordFitScale]). Null if that would take text below [MIN_WORD_FIT] (a
 * web address in one cell) or squeeze out a picture: the row is then best left to its weights.
 */
internal fun rowCellWidths(available: Float, weights: List<Float?>, content: List<ContentWidth>): List<Float>? {
    val needed = content.map { it.min }
    val fit = available / needed.sum()
    if (fit < 1f) {
        val hasPicture = content.any { it.min == 0f && it.max > 0f }
        return if (fit < MIN_WORD_FIT || hasPicture) null else needed.map { it * fit }
    }
    val (unweighted, weighted) = weights.indices.partition { weights[it] == null }
    val widths = FloatArray(content.size) { content[it].max }
    // Cells as wide as their content wrap it when the weighted ones' words need the room.
    val spare = available - weighted.map { needed[it] }.sum()
    if (unweighted.map { widths[it] }.sum() > spare) {
        shareOut(spare, unweighted, content.map { it.max }, needed, widths)
    }
    shareOut(available - unweighted.map { widths[it] }.sum(), weighted, weights.map { it ?: 0f }, needed, widths)
    return widths.toList()
}

/**
 * Splits [total] between [cells] in proportion to their [shares], into [widths]. A cell whose part
 * would be less than it [needed] gets just that, and the others split what is left.
 */
private fun shareOut(total: Float, cells: List<Int>, shares: List<Float>, needed: List<Float>, widths: FloatArray) {
    var left = total
    var open = cells
    while (open.isNotEmpty()) {
        val unit = left / open.map { shares[it] }.sum()
        val (short, enough) = open.partition { shares[it] * unit < needed[it] }
        if (short.isEmpty()) {
            for (i in open) widths[i] = shares[i] * unit
            return
        }
        for (i in short) {
            widths[i] = needed[i]
            left -= needed[i]
        }
        open = enough
    }
}
