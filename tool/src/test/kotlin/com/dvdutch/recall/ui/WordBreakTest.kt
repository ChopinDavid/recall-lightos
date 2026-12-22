package com.dvdutch.recall.ui

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [midWordBreaks] and [wordRangesAround]: how the card renderer tells a word broken between two
 * letters (it was wider than the line) from an ordinary line break, and finds the whole word to
 * fit the line to.
 */
class WordBreakTest {

    private val long = "достопримечательность" // 21 letters, one word

    @Test
    fun `a line broken at a space is not mid-word`() {
        assertEquals(emptyList(), midWordBreaks("hello world", lineEnds = listOf(6)))
    }

    @Test
    fun `a word broken between two letters is`() {
        assertEquals(listOf(12), midWordBreaks(long, lineEnds = listOf(12)))
    }

    @Test
    fun `a line break in the text is not mid-word`() {
        assertEquals(emptyList(), midWordBreaks("one\ntwo", lineEnds = listOf(4)))
    }

    @Test
    fun `only the mid-word line ends are reported`() {
        assertEquals(listOf(17), midWordBreaks("один $long", lineEnds = listOf(5, 17)))
    }

    @Test
    fun `breaks at an inline glyph's edges don't count`() {
        // "слово" then the audio glyph's alternate text; layout may break before the glyph.
        val text = "слово\u25B6\uFE0E"
        assertEquals(listOf(5), midWordBreaks(text, lineEnds = listOf(5)))
        assertEquals(emptyList(), midWordBreaks(text, lineEnds = listOf(5), placeholderEdges = setOf(5, 7)))
    }

    @Test
    fun `the start and end of the text are not breaks`() {
        assertEquals(emptyList(), midWordBreaks(long, lineEnds = listOf(0, long.length)))
        assertEquals(emptyList(), midWordBreaks("", lineEnds = listOf(0)))
    }

    @Test
    fun `the broken word is found whole, without the space after it`() {
        val text = "один $long два"
        val ranges = wordRangesAround(text, breaks = listOf(17))
        assertEquals(listOf(5 until 26), ranges)
        assertEquals(long, text.substring(ranges.single().first, ranges.single().last + 1))
    }

    @Test
    fun `a word broken twice is one word`() {
        val text = "очень $long"
        assertEquals(listOf(6 until text.length), wordRangesAround(text, breaks = listOf(12, 20)))
    }
}
