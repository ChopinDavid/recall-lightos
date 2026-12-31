package com.dvdutch.recall.ui

import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.text.TextRunShaper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.unit.em

/** The edges of a drawn glyph's ink, in em: across from where its letter starts, and up from the baseline. */
data class Ink(val left: Float, val right: Float, val top: Float, val bottom: Float)

/** Whether [accent] is drawn where it belongs: over its [letter], and clear of it. Pure and unit-tested. */
fun accentIsPlaced(letter: Ink, accent: Ink): Boolean =
    (accent.left + accent.right) / 2 in letter.left..letter.right && accent.bottom >= letter.top

/** The accents that go above a letter: U+0300 (grave), U+0301 (acute, the stress mark) to U+0314. */
private val ACCENTS_ABOVE = '\u0300'..'\u0314'

/** Any combining diacritical mark, above or below. */
private val COMBINING_MARKS = '\u0300'..'\u036F'

/** Where [text] has a letter with a single accent above it: the index of each such accent. Pure. */
fun accentIndices(text: String): List<Int> = text.indices.filter { i ->
    i > 0 && text[i] in ACCENTS_ABOVE && text[i - 1].isLetter() && text.getOrNull(i + 1)?.let { it in COMBINING_MARKS } != true
}

/** The word around the letter at [i]: the letters of its script on either side, with their marks. Pure. */
fun wordAround(text: String, i: Int): IntRange {
    val script = Character.UnicodeScript.of(text[i].code)
    fun belongs(j: Int) = j in text.indices &&
        (text[j] in COMBINING_MARKS || text[j].isLetter() && Character.UnicodeScript.of(text[j].code) == script)
    var first = i
    while (belongs(first - 1)) first--
    var last = i
    while (belongs(last + 1)) last++
    return first..last
}

/**
 * [text] with each word whose accents its font misplaces set in [font] instead.
 *
 * A letter with an accent but no character of its own, like a stressed Russian vowel (а + U+0301),
 * depends on the font to say where the accent goes. The LP3's font has no Cyrillic, so Russian falls
 * back to the font for Chinese, Japanese and Korean, which draws the accent over the next letter.
 *
 * [scaleFor] gives the size to set a word at in [font], as a multiple of its own, for a letter and
 * its accent in the styles applying there; null leaves the word as it is. Pure and unit-tested.
 */
fun placeAccents(
    text: AnnotatedString,
    font: FontFamily,
    scaleFor: (letterAndAccent: String, style: SpanStyle) -> Float?,
): AnnotatedString {
    val words = mutableListOf<Pair<IntRange, Float>>()
    for (i in accentIndices(text.text)) {
        if (words.lastOrNull()?.let { (word, _) -> i in word } == true) continue
        val style = text.spanStyles.filter { it.start < i && i <= it.end }.fold(SpanStyle()) { all, span -> all.merge(span.item) }
        val scale = scaleFor(text.text.substring(i - 1, i + 1), style) ?: continue
        words += wordAround(text.text, i - 1) to scale
    }
    if (words.isEmpty()) return text
    return buildAnnotatedString {
        append(text)
        for ((word, scale) in words) {
            addStyle(SpanStyle(fontFamily = font, fontSize = scale.em), word.first, word.last + 1)
            for (span in text.spanStyles.filter { it.item.fontStyle == FontStyle.Italic }) {
                val start = maxOf(span.start, word.first)
                val end = minOf(span.end, word.last + 1)
                if (start < end) addStyle(Slanted, start, end)
            }
        }
    }
}

/** Italics made by slanting the upright letters, as Android makes them for a font that has none. */
private val Slanted = SpanStyle(fontStyle = FontStyle.Normal, textGeometricTransform = TextGeometricTransform(skewX = -0.25f))

/**
 * A font Android comes with that places accents on Cyrillic letters. The letters look the same: the
 * Chinese, Japanese and Korean font has its Cyrillic from this one, drawn larger.
 *
 * That font has no bold, so Android thickens it, about as much as semi-bold: using that for bold
 * keeps a word like its neighbours. This one's italics have no Cyrillic, hence [Slanted].
 */
private val AccentedFont = FontFamily(
    listOf(FontWeight.Normal, FontWeight.SemiBold).map { Font(DeviceFontFamilyName("source-sans-pro"), it) },
)

/** What sets a text's accents right ([placeAccents]) for the phone's fonts, when it's drawn in [style]. */
@Composable
internal fun rememberAccentPlacer(style: TextStyle): (AnnotatedString) -> AnnotatedString {
    val resolver = LocalFontFamilyResolver.current
    return remember(resolver, style.fontFamily, style.fontWeight) { accentPlacer(resolver, style) }
}

/** [rememberAccentPlacer]'s, with the fonts [resolver] finds. `:tool-device-tests` tests it with a device's. */
fun accentPlacer(resolver: FontFamily.Resolver, style: TextStyle): (AnnotatedString) -> AnnotatedString {
    val scales = AccentScales { family, span ->
        resolver.resolve(
            family ?: span.fontFamily ?: style.fontFamily,
            span.fontWeight ?: style.fontWeight ?: FontWeight.Normal,
            span.fontStyle ?: FontStyle.Normal,
        ).value as? Typeface
    }
    return { text -> placeAccents(text, AccentedFont, scales::of) }
}

/**
 * Looks at how the phone's fonts draw accents, once per letter, accent and typeface. [typeface] finds
 * the one for a span in the given family, or in the span's own for null.
 */
private class AccentScales(private val typeface: (FontFamily?, SpanStyle) -> Typeface?) {
    private val known = HashMap<Pair<Typeface, String>, Float?>()

    /** The size [AccentedFont] draws [letterAndAccent] as large at, or null if there's no need for it, or no use. */
    fun of(letterAndAccent: String, style: SpanStyle): Float? {
        val face = typeface(null, style) ?: return null
        return known.getOrPut(face to letterAndAccent) {
            val drawn = face.ink(letterAndAccent)
            if (drawn.isPlaced()) return@getOrPut null
            val better = typeface(AccentedFont, style.copy(fontStyle = FontStyle.Normal))?.ink(letterAndAccent)?.takeIf { it.isPlaced() } ?: return@getOrPut null
            drawn.first().height / better.first().height
        }
    }

    private val Ink.height get() = top - bottom

    /** An accent that isn't drawn on its own is part of the letter's glyph, where the font wants it. */
    private fun List<Ink>.isPlaced() = size < 2 || accentIsPlaced(letter = this[0], accent = this[1])

    /** The ink of each glyph [text] is drawn with, in whichever fonts it falls back to. */
    private fun Typeface.ink(text: String): List<Ink> {
        val paint = Paint().also { it.typeface = this; it.textSize = MEASURE_SIZE }
        val glyphs = TextRunShaper.shapeTextRun(text, 0, text.length, 0, text.length, 0f, 0f, false, paint)
        return List(glyphs.glyphCount()) { i ->
            val box = RectF().also { glyphs.getFont(i).getGlyphBounds(glyphs.getGlyphId(i), paint, it) }
            box.offset(glyphs.getGlyphX(i), glyphs.getGlyphY(i))
            Ink(box.left / MEASURE_SIZE, box.right / MEASURE_SIZE, -box.top / MEASURE_SIZE, -box.bottom / MEASURE_SIZE)
        }
    }

    private companion object {
        /** Big enough that rounding the bounds to whole pixels doesn't matter. */
        const val MEASURE_SIZE = 1000f
    }
}
