package com.dvdutch.recall.ui

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import com.dvdutch.recall.api.TextRun
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A word whose stress mark (U+0301) its font draws somewhere else than over its letter is set in a
 * font that draws it there. Measuring the marks and drawing the words need a phone's fonts.
 */
class AccentPlacementTest {

    /** Stands in for the font that has the accents right. */
    private val better = FontFamily.Serif

    /** The words of [text] that are set in [better], each with the size it's set at. */
    private fun setAnew(text: AnnotatedString) = text.spanStyles.filter { it.item.fontFamily == better }
        .map { text.text.substring(it.start, it.end) to it.item.fontSize }

    @Test
    fun `an accent over its letter is placed`() {
        // Source Sans Pro's own figures, for и and О.
        assertTrue(accentIsPlaced(letter = Ink(0.082f, 0.483f, 0.486f, 0f), accent = Ink(0.230f, 0.429f, 0.781f, 0.573f)))
        assertTrue(accentIsPlaced(letter = Ink(0.052f, 0.613f, 0.668f, -0.012f), accent = Ink(0.278f, 0.467f, 0.867f, 0.697f)))
    }

    @Test
    fun `an accent over the next letter is not`() {
        // Noto Sans CJK's, which the LP3 draws Russian in: the accent starts where и ends.
        val letter = Ink(0.092f, 0.539f, 0.543f, 0f)
        assertFalse(accentIsPlaced(letter, accent = Ink(0.747f, 1.115f, 0.751f, 0.395f)))
        assertFalse(accentIsPlaced(letter, accent = Ink(0.747f, 1.115f, 0.951f, 0.595f)), "however high it is")
    }

    @Test
    fun `an accent through its letter is not`() {
        assertFalse(accentIsPlaced(letter = Ink(0.082f, 0.483f, 0.486f, 0f), accent = Ink(0.230f, 0.429f, 0.581f, 0.373f)))
    }

    @Test
    fun `finds a single accent above a letter`() {
        assertEquals(listOf(2, 8), accentIndices("за\u0301мок е\u0301сть"))
        assertEquals(emptyList(), accentIndices("за\u043C\u043E\u043A caf\u00E9 \u0439"), "characters of their own have no separate accent")
        assertEquals(emptyList(), accentIndices("\u0301 \u0301a\u0323"), "no letter, or a mark below it")
        assertEquals(emptyList(), accentIndices("a\u0304\u0301"), "stacked accents are left to the font")
    }

    @Test
    fun `a word is its letters and their marks, in one script`() {
        fun word(text: String, i: Int) = text.substring(wordAround(text, i))
        assertEquals("зна\u0301ете", word("Вы зна\u0301ете?", 5))
        assertEquals("мини\u0301стр", word("премье\u0301р-мини\u0301стр", 12))
        assertEquals("а\u0301", word("(а\u0301)", 1))
        assertEquals("о\u0301кна", word("Windowsо\u0301кна", 7), "the Latin beside it stays in the phone's font")
    }

    @Test
    fun `only a word with a misplaced accent changes font, at the size it was`() {
        val text = runsToAnnotatedString(listOf(TextRun("Я не зна\u0301ю, cafe\u0301 и ко\u0301т")))
        val placed = placeAccents(text, better) { cluster, _ -> mapOf("а\u0301" to 1.1f, "о\u0301" to 1.2f)[cluster] }
        assertEquals(text.text, placed.text)
        assertEquals(listOf("зна\u0301ю" to 1.1f.em, "ко\u0301т" to 1.2f.em), setAnew(placed))
    }

    @Test
    fun `text whose accents are fine is not touched`() {
        val text = runsToAnnotatedString(listOf(TextRun("за\u0301мок", b = true), TextRun("", audioTrack = 0)))
        assertSame(text, placeAccents(text, better) { _, _ -> null })
    }

    @Test
    fun `an accent is looked at in the styles it is drawn in, and keeps them`() {
        val runs = listOf(TextRun("ма\u0301ло "), TextRun("о\u0301кна", b = true, underline = true), TextRun(" да\u0301"))
        val text = runsToAnnotatedString(runs)
        val seen = mutableListOf<Pair<String, FontWeight?>>()
        val placed = placeAccents(text, better) { cluster, style -> seen += cluster to style.fontWeight; 1.1f }
        assertEquals(listOf("а\u0301" to null, "о\u0301" to FontWeight.Bold, "а\u0301" to null), seen)
        assertEquals(text.spanStyles, placed.spanStyles.filter { it.item.fontFamily != better })
        assertEquals(3, setAnew(placed).size)
    }

    @Test
    fun `italics are slanted, as far as they go in the word`() {
        val text = runsToAnnotatedString(listOf(TextRun("ма"), TextRun("ло\u0301 да", i = true)))
        val slanted = placeAccents(text, better) { _, _ -> 1.1f }.spanStyles.filter { it.item.textGeometricTransform != null }
        assertEquals(listOf("ло\u0301"), slanted.map { text.text.substring(it.start, it.end) })
        assertEquals(FontStyle.Normal, slanted.single().item.fontStyle, "the font's own italics have no Cyrillic")
    }

    @Test
    fun `a sound beside a word set anew keeps its place`() {
        val text = runsToAnnotatedString(listOf(TextRun("за\u0301мок "), TextRun("", audioTrack = 0)))
        val placed = placeAccents(text, better) { _, _ -> 1.1f }
        assertEquals(text.getStringAnnotations(0, text.length), placed.getStringAnnotations(0, placed.length))
    }
}
