package com.dvdutch.recall.ui

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.withStyle
import com.dvdutch.recall.api.TextRun
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * A stress mark (U+0301) on a Cyrillic letter is raised when the font would draw it through the
 * letter, and left alone when the font places it. The measuring itself needs a phone's fonts.
 */
class AccentPlacementTest {

    // Roboto's own figures: the tops of а and А, and the accent as drawn when nothing places it.
    private val small = Ink(top = 0.538f, bottom = -0.01f)
    private val capital = Ink(top = 0.711f, bottom = 0f)
    private val accent = Ink(top = 0.750f, bottom = 0.606f)
    private val lowAccent = Ink(top = 0.603f, bottom = 0.460f)

    /** The space between [letter] and the accent once it's raised by [accentLiftEm]. */
    private fun gapAfterLift(letter: Ink, accent: Ink, together: Ink) =
        accent.bottom + accentLiftEm(AccentInk(letter, accent, together)) - letter.top

    @Test
    fun `an accent the font sets above the letter stays where it is`() {
        assertEquals(0f, accentLiftEm(AccentInk(small, accent, together = Ink(0.750f, -0.01f))))
        // A capital's is placed higher than the accent is drawn on its own.
        assertEquals(0f, accentLiftEm(AccentInk(capital, accent, together = Ink(0.925f, 0f))))
        // However close: Roboto leaves hardly any space above a round capital.
        assertEquals(0f, accentLiftEm(AccentInk(Ink(0.721f, -0.01f), accent, together = Ink(0.880f, -0.01f))))
    }

    @Test
    fun `an accent sticking out of the letter is raised clear of it`() {
        assertEquals(1f / 16f, gapAfterLift(small, lowAccent, together = Ink(0.603f, -0.01f)), 0.001f)
    }

    @Test
    fun `an accent lost inside a capital is raised clear of it`() {
        assertEquals(1f / 16f, gapAfterLift(capital, lowAccent, together = capital), 0.001f)
        assertEquals(1f / 16f, gapAfterLift(capital, accent, together = Ink(0.750f, 0f)), 0.001f)
    }

    @Test
    fun `a font that draws nothing for the accent changes nothing`() {
        assertEquals(0f, accentLiftEm(AccentInk(small, Ink(0f, 0f), together = small)))
    }

    @Test
    fun `finds a single accent above a letter`() {
        assertEquals(listOf(2, 8), accentIndices("за\u0301мок е\u0301сть"))
        assertEquals(emptyList(), accentIndices("за\u043C\u043E\u043A caf\u00E9 \u0439"), "characters of their own have no separate accent")
        assertEquals(emptyList(), accentIndices("\u0301 \u0301a\u0323"), "no letter, or a mark below it")
        assertEquals(emptyList(), accentIndices("a\u0304\u0301"), "stacked accents are left to the font")
    }

    @Test
    fun `only the accents that need it are raised, each by its own shift`() {
        val text = runsToAnnotatedString(listOf(TextRun("А\u0301 а\u0301 e\u0301")))
        val raised = raiseAccents(text) { cluster, _ -> mapOf("А\u0301" to 0.3f, "а\u0301" to 0.1f)[cluster] ?: 0f }
        assertEquals(text.text, raised.text)
        assertEquals(
            listOf(Triple(1, 2, BaselineShift(0.3f)), Triple(4, 5, BaselineShift(0.1f))),
            raised.spanStyles.map { Triple(it.start, it.end, it.item.baselineShift) },
        )
    }

    @Test
    fun `text whose accents are fine is not touched`() {
        val text = runsToAnnotatedString(listOf(TextRun("за\u0301мок", b = true), TextRun("", audioTrack = 0)))
        assertSame(text, raiseAccents(text) { _, _ -> 0f })
    }

    @Test
    fun `an accent is measured in the styles it is drawn in, and keeps them`() {
        val text = buildAnnotatedString {
            append("а\u0301")
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append("о\u0301") }
            }
        }
        val measured = mutableListOf<Pair<String, SpanStyle>>()
        val raised = raiseAccents(text) { cluster, style -> measured += cluster to style; 0.1f }
        assertEquals(
            listOf("а\u0301" to SpanStyle(), "о\u0301" to SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)),
            measured,
        )
        assertEquals(text.spanStyles, raised.spanStyles.filter { it.item.baselineShift == null })
    }

    @Test
    fun `a sound beside a raised accent keeps its place`() {
        val runs = listOf(TextRun("за\u0301мок "), TextRun("", audioTrack = 0))
        val text = runsToAnnotatedString(runs)
        val raised = raiseAccents(text) { _, _ -> 0.1f }
        assertEquals(text.getStringAnnotations(0, text.length), raised.getStringAnnotations(0, raised.length))
    }
}
