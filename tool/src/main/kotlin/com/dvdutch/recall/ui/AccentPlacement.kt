package com.dvdutch.recall.ui

import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.BaselineShift

/** The top and bottom of some drawn text's ink, in em above the baseline. */
data class Ink(val top: Float, val bottom: Float)

/** The ink of a letter, of an accent on its own, and of the two drawn together, all in one font. */
data class AccentInk(val letter: Ink, val accent: Ink, val together: Ink)

/** The space left under an accent that is moved, in em: what text shapers leave by default. */
private const val ACCENT_GAP_EM = 1f / 16f

/**
 * How far to raise an accent above where its font draws it, in em, or 0 when the font already
 * sets it clear of the letter.
 *
 * A letter with an accent but no character of its own, like a stressed Russian vowel (а + U+0301),
 * depends on the font to say where the accent goes. A font that has the accent and no place for it
 * on that letter draws it at one fixed height, through the letter. Pure and unit-tested.
 */
fun accentLiftEm(ink: AccentInk): Float {
    val height = ink.accent.top - ink.accent.bottom
    if (height <= 0f) return 0f
    // Where the accent's lower edge ends up on this letter: under the ink's top if it's what
    // sticks out, else it's inside the letter, where the font draws it for any letter.
    val lowerEdge = if (ink.together.top > ink.letter.top) ink.together.top - height else ink.accent.bottom
    if (lowerEdge >= ink.letter.top) return 0f
    // Once it has a style of its own, the font draws it as it would alone: raise it from there.
    return (ink.letter.top + ACCENT_GAP_EM - ink.accent.bottom).coerceAtLeast(0f)
}

/** The accents that go above a letter: U+0300 (grave), U+0301 (acute, the stress mark) to U+0314. */
private val ACCENTS_ABOVE = '\u0300'..'\u0314'

/** Any combining diacritical mark, above or below. */
private val COMBINING_MARKS = '\u0300'..'\u036F'

/** Where [text] has a letter with a single accent above it: the index of each such accent. Pure. */
fun accentIndices(text: String): List<Int> = text.indices.filter { i ->
    i > 0 && text[i] in ACCENTS_ABOVE && text[i - 1].isLetter() && text.getOrNull(i + 1)?.let { it in COMBINING_MARKS } != true
}

/**
 * [text] with each accent its font would draw into the letter raised clear of it. [shiftFor] gives
 * the baseline shift for a letter and its accent in the styles applying there, 0 for none. An
 * accent the font places itself is left as it is. Pure and unit-tested.
 */
fun raiseAccents(text: AnnotatedString, shiftFor: (letterAndAccent: String, style: SpanStyle) -> Float): AnnotatedString {
    val shifts = accentIndices(text.text).mapNotNull { i ->
        val style = text.spanStyles.filter { it.start <= i && i < it.end }.fold(SpanStyle()) { all, span -> all.merge(span.item) }
        shiftFor(text.text.substring(i - 1, i + 1), style).takeIf { it > 0f }?.let { i to it }
    }
    if (shifts.isEmpty()) return text
    return buildAnnotatedString {
        append(text)
        for ((i, shift) in shifts) addStyle(SpanStyle(baselineShift = BaselineShift(shift)), i, i + 1)
    }
}

/** [text] with its accents placed for the fonts [style] draws it in (see [raiseAccents]). */
@Composable
internal fun accentsPlaced(text: AnnotatedString, style: TextStyle): AnnotatedString {
    val resolver = LocalFontFamilyResolver.current
    val shifts = remember(resolver, style.fontFamily) { AccentShifts { family, weight, fontStyle ->
        resolver.resolve(family ?: style.fontFamily, weight ?: style.fontWeight ?: FontWeight.Normal, fontStyle ?: FontStyle.Normal).value as? Typeface
    } }
    return remember(text, shifts) { raiseAccents(text, shifts::of) }
}

/** Measures accents in the phone's fonts, once per letter, accent and typeface. */
private class AccentShifts(private val typeface: (FontFamily?, FontWeight?, FontStyle?) -> Typeface?) {
    private val known = HashMap<Pair<Typeface, String>, Float>()

    /** The [BaselineShift] multiplier that raises [letterAndAccent]'s accent as far as it needs. */
    fun of(letterAndAccent: String, style: SpanStyle): Float {
        val face = typeface(style.fontFamily, style.fontWeight, style.fontStyle) ?: return 0f
        return known.getOrPut(face to letterAndAccent) {
            val paint = Paint().apply { typeface = face; textSize = MEASURE_SIZE }
            val lift = accentLiftEm(
                AccentInk(paint.ink(letterAndAccent.take(1)), paint.ink(letterAndAccent.drop(1)), paint.ink(letterAndAccent)),
            )
            // Compose's baseline shift is a share of the font's ascent.
            lift * MEASURE_SIZE / -paint.ascent()
        }
    }

    private fun Paint.ink(text: String): Ink {
        val bounds = Rect().also { getTextBounds(text, 0, text.length, it) }
        return Ink(top = -bounds.top / MEASURE_SIZE, bottom = -bounds.bottom / MEASURE_SIZE)
    }

    private companion object {
        /** Big enough that rounding the bounds to whole pixels doesn't matter. */
        const val MEASURE_SIZE = 1000f
    }
}
