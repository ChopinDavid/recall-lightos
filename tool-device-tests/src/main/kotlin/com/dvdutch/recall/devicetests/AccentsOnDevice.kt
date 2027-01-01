package com.dvdutch.recall.devicetests

import android.app.Instrumentation
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.os.Bundle
import android.util.Log
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextPainter
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import com.dvdutch.recall.api.TextRun
import com.dvdutch.recall.ui.accentPlacer
import com.dvdutch.recall.ui.runsToAnnotatedString
import java.io.File
import kotlin.math.abs

/**
 * Draws stressed Russian words with a device's own fonts and looks at where each stress mark lands.
 * `AccentPlacementTest` covers the rules with figures typed in; this covers the measuring, and that
 * the word drawn from it comes out right. `scripts/recall-check.sh` runs it on the emulator.
 */
class AccentsOnDevice : Instrumentation() {

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val tests = listOf<Pair<String, () -> Unit>>(
            "the LP3's fonts alone put a stress mark beside its letter" to ::fontsAloneMisplaceAccents,
            "every stress mark is drawn over its letter" to ::accentsAreOverTheirLetters,
            "a word set in another font stays the size it was" to ::wordsKeepTheirSize,
            "text in a font that places its accents is left alone" to ::goodFontsAreLeftAlone,
        )
        var failures = 0
        tests.forEachIndexed { i, (name, test) ->
            fun report(code: Int, line: String, stack: String? = null) = sendStatus(
                code,
                Bundle().apply {
                    putString("class", "AccentsOnDevice")
                    putString("test", name)
                    putInt("numtests", tests.size)
                    putInt("current", i + 1)
                    putString("stream", line)
                    putString("stack", stack)
                },
            )
            report(STARTED, "$name: ")
            try {
                test()
                report(PASSED, "ok\n")
            } catch (error: Throwable) {
                failures++
                report(FAILED, "FAILED\n${error.message ?: error}\n", Log.getStackTraceString(error))
            }
        }
        finish(RESULT_OK, Bundle().apply { putString("stream", "Tests run: ${tests.size}, Failures: $failures\n") })
    }

    /** Without this, the test below would pass without testing anything. */
    private fun fontsAloneMisplaceAccents() {
        val problem = accentIsOverLetter(render(listOf(TextRun("кино\u0301")), place = false))
        check(problem?.startsWith(BESIDE) == true) { "This device's fonts no longer show it: ${problem ?: "the mark is over its letter"}" }
    }

    private fun accentsAreOverTheirLetters() {
        val styles = mapOf<String, (String) -> TextRun>(
            "regular" to { TextRun(it) },
            "bold" to { TextRun(it, b = true) },
            "italic" to { TextRun(it, i = true) },
            "bold italic" to { TextRun(it, b = true, i = true) },
            "small" to { TextRun(it, small = true) },
        )
        val problems = styles.flatMap { (name, run) ->
            "аеиоуыэюяАЕИОУЫЭЮЯ".mapNotNull { vowel ->
                accentIsOverLetter(render(listOf(run("л$vowel\u0301")), place = true))?.let { "$name $vowel: $it" }
            }
        }
        check(problems.isEmpty()) { problems.joinToString("\n", prefix = "${problems.size} misplaced:\n") }
    }

    private fun wordsKeepTheirSize() {
        val word = listOf(TextRun("слово\u0301"))
        fun heightAndWidth(place: Boolean) = ink(render(word, place).plain).let { ink ->
            listOf(ink.maxOf { it.second } - ink.minOf { it.second }, ink.maxOf { it.first } - ink.minOf { it.first })
        }
        val was = heightAndWidth(place = false)
        val isNow = heightAndWidth(place = true)
        check(was.zip(isNow).all { (a, b) -> abs(a - b) <= a * 0.02 }) { "Its letters were $was px high and wide, and are $isNow" }
    }

    private fun goodFontsAreLeftAlone() {
        val text = runsToAnnotatedString(listOf(TextRun("кино\u0301")))
        val font = TextStyle(fontFamily = FontFamily(Typeface.create("source-sans-pro", Typeface.NORMAL)))
        check(accentPlacer(createFontFamilyResolver(targetContext), font)(text) === text)
    }

    /**
     * Fonts that fall back for Russian the way the LP3's do: the first has the accent but no
     * Cyrillic, like the LP3's Akkurat, and the next one with Cyrillic is Noto Sans CJK.
     */
    private val likeTheLp3 = FontFamily(
        Typeface.CustomFallbackBuilder(systemFont("SourceSansPro-Italic.ttf")).addCustomFallback(systemFont("NotoSansCJK-Regular.ttc")).build(),
    )

    private fun systemFont(name: String): android.graphics.fonts.FontFamily =
        android.graphics.fonts.FontFamily.Builder(Font.Builder(File("/system/fonts", name)).build()).build()

    /** A word ending in a stressed letter, drawn with its stress mark and without it. */
    private class Drawn(val marked: TextLayoutResult, val plain: TextLayoutResult)

    private fun render(runs: List<TextRun>, place: Boolean): Drawn {
        val resolver = createFontFamilyResolver(targetContext)
        val style = TextStyle(fontFamily = likeTheLp3, fontSize = 200.sp, color = Color.White)
        val word = runsToAnnotatedString(runs).let { if (place) accentPlacer(resolver, style)(it) else it }
        val measurer = TextMeasurer(resolver, Density(1f), LayoutDirection.Ltr)
        // The same fonts and sizes either way, so what differs is the mark.
        fun draw(text: AnnotatedString) = measurer.measure(text, style, overflow = TextOverflow.Visible)
        return Drawn(marked = draw(word), plain = draw(word.subSequence(0, word.length - 1)))
    }

    /** The pixels [layout] draws, from the corner of its box, which a mark can stick out of. */
    private fun ink(layout: TextLayoutResult): List<Pair<Int, Int>> {
        val margin = 200
        val image = ImageBitmap(layout.size.width + 2 * margin, layout.size.height + 2 * margin)
        val canvas = Canvas(image)
        canvas.translate(margin.toFloat(), margin.toFloat())
        TextPainter.paint(canvas, layout)
        val pixels = image.toPixelMap()
        return (0 until image.height).flatMap { y ->
            (0 until image.width).filter { x -> pixels[x, y].alpha > 0.5f }.map { x -> x - margin to y - margin }
        }
    }

    /** Null if [drawn]'s stress mark is over the last letter and clear of it, else what's wrong. */
    private fun accentIsOverLetter(drawn: Drawn): String? {
        val letter = drawn.plain.getBoundingBox(drawn.plain.layoutInput.text.length - 1)
        val plain = ink(drawn.plain)
        val mark = ink(drawn.marked) - plain.toSet()
        if (mark.isEmpty()) return "no mark is drawn"
        val letterTop = plain.filter { (x, _) -> x >= letter.left }.minOf { it.second }
        val middle = (mark.minOf { it.first } + mark.maxOf { it.first }) / 2
        val bottom = mark.maxOf { it.second }
        return when {
            middle !in letter.left.toInt()..letter.right.toInt() -> "$BESIDE: its middle is at $middle, and the letter from ${letter.left} to ${letter.right}"
            bottom >= letterTop -> "it reaches down to $bottom, and the letter up to $letterTop"
            else -> null
        }
    }

    private companion object {
        const val BESIDE = "it's beside the letter"

        // What `adb shell am instrument` and Gradle expect of a test.
        const val STARTED = 1
        const val PASSED = 0
        const val FAILED = -2
        const val RESULT_OK = -1
    }
}
