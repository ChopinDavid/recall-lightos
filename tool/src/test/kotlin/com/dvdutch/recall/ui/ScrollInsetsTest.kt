package com.dvdutch.recall.ui

import com.thelightphone.sdk.ui.LightScrollBarPosition
import com.thelightphone.sdk.ui.scrollBarGutterUnits
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Content that fits the screen is centred on it; only a scroll bar moves it aside. `:tool` has no
 * Compose test dependency, so that every screen does so is read from the source.
 */
class ScrollInsetsTest {

    private val gutter = scrollBarGutterUnits(LightScrollBarPosition.Outside)

    /** The space left and right of the content when there is no scroll bar, in grid units. */
    private fun margins(start: Float, end: Float): Pair<Float, Float> {
        val shift = centringShiftUnits(start, end)
        return (start + shift) to (end + gutter - shift)
    }

    @Test
    fun `without a scroll bar both sides of the content are equal`() {
        for ((start, end) in listOf(1f to 1f, 1f to 0f, 0f to 0f, 2f to 0f)) {
            val (left, right) = margins(start, end)
            assertEquals(left, right, 0.001f, "insets $start and $end")
        }
    }

    @Test
    fun `a card moves over by half the gutter`() {
        assertEquals(gutter / 2f, centringShiftUnits(1f, 1f), 0.001f)
    }

    @Test
    fun `content already balanced against the gutter, as the deck list is, stays put`() {
        assertEquals(0f, centringShiftUnits(gutter, 0f), 0.001f)
    }

    @Test
    fun `every scroll view centres its content`() {
        val calls = File("src/main/kotlin/com/dvdutch/recall/ui").listFiles().orEmpty()
            .filter { it.extension == "kt" }
            .flatMap { file ->
                Regex("""\b(?:Light|Card)ScrollView\(\n(.*?)\n\s*\) \{""", RegexOption.DOT_MATCHES_ALL)
                    .findAll(file.readText()).map { file.name to it.groupValues[1] }
            }
            .filterNot { (_, args) -> "modifier: Modifier" in args } // CardScrollView's own declaration
        assertTrue(calls.size >= 7, "expected to find the screens' scroll views, got ${calls.map { it.first }}")
        for ((file, args) in calls) {
            // The deck list pads its start by the gutter's width instead: always balanced.
            if ("padding(start = scrollBarGutterUnits(" in args) continue
            // The done screen's lines start where the counts above them do.
            if (file == "StudyScreen.kt" && "padding(start = 1f.gridUnitsAsDp())" in args) continue
            assertTrue("scrollInsets(scrollState" in args, "$file has a scroll view that sits left of centre")
            assertTrue("scrollState = scrollState" in args, "$file must give its scroll view the same scroll state")
        }
    }
}
