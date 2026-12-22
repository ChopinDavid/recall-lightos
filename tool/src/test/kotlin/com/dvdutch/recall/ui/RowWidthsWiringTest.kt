package com.dvdutch.recall.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * That a card's rows are drawn as [fitRow] fits them (its own tests are in [RowWidthsTest]).
 *
 * There is no Compose-test dependency in `:tool`, so like [SyncSetupNavWiringTest] these read the
 * renderer's source: coarse, but they fail loudly if a row goes back to its bare weights, which
 * broke the words of any column too narrow for them.
 */
class RowWidthsWiringTest {

    // Tests run with the module dir as the working directory.
    private val source = File("src/main/kotlin/com/dvdutch/recall/ui/NodeComposables.kt").readText()

    private fun body(function: String): String {
        val start = source.indexOf("fun $function(")
        assertTrue(start >= 0, "expected to find $function")
        return source.substring(start, source.indexOf("\n}\n", start))
    }

    @Test
    fun `a row measures its cells and shares out the width it has`() {
        val row = body("RenderRow")
        assertTrue("rememberFittedRow(node, constraints.maxWidth)" in row, "RenderRow must fit its cells to its width")
        assertTrue("row.cells.forEachIndexed" in row, "RenderRow must draw the cells as they were fitted")
        assertTrue("width = row.widths?.get(index)" in row, "RenderRow must give each cell its width")
        assertTrue("fitRow(node.cells, " in body("rememberFittedRow"), "the fit must come from the cells' content")
    }

    @Test
    fun `each cell is drawn at its width`() {
        val cell = body("RowScope.RenderRowCell")
        assertTrue("Modifier.weight(width" in cell, "a weighted cell must take the width worked out for it")
        assertTrue("Modifier.widthIn(max =" in cell && "width.toDp()" in cell, "a corner must not take more than its width")
    }
}
