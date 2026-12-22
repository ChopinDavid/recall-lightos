package com.dvdutch.recall.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Settings has more rows than fit on the phone's screen, so they have to scroll, under a top
 * bar that stays put.
 *
 * There is no Compose-test dependency in `:tool`, so like [SyncSetupNavWiringTest] these read
 * the screen source: coarse, but they fail loudly if the rows leave the scroll view, or a new
 * one is added outside it.
 */
class SettingsScrollWiringTest {

    // Tests run with the module dir as the working directory.
    private val source = File("src/main/kotlin/com/dvdutch/recall/ui/SettingsScreen.kt").readText()

    /** The screen's layout: the body of `SettingsMain`. */
    private val screen = block(source, "private fun SettingsMain(")

    /** What the scroll view holds, or null when the screen has none. */
    private val scrolled = if ("LightScrollView(" in screen) block(screen, "LightScrollView(") else null

    @Test
    fun `every settings row is inside the scroll view`() {
        val content = scrolled ?: throw AssertionError("the settings rows must sit in a LightScrollView")
        assertEquals(count("SettingRow(", screen), count("SettingRow(", content), "a settings row sits outside the scroll view")
        listOf("statusLine", "SettingsMessages.lastSyncLine", "SyncSetupMessages.SETTINGS_ROW_LABEL").forEach {
            assertTrue(it in content, "$it must scroll with the settings rows")
        }
    }

    @Test
    fun `the top bar stays put above the scrolling rows`() {
        val content = scrolled ?: throw AssertionError("the settings rows must sit in a LightScrollView")
        assertTrue("LightTopBar(" in screen, "Settings needs its top bar, with the back button")
        assertTrue("LightTopBar(" !in content, "the top bar must not scroll away")
    }

    private fun count(needle: String, text: String): Int = text.split(needle).size - 1

    /** The `{ … }` body following the `( … )` argument list that [call] opens in [text]. */
    private fun block(text: String, call: String): String {
        val start = text.indexOf(call)
        assertTrue(start >= 0, "expected to find `$call`")
        val argsEnd = matching(text, start + call.length - 1, '(', ')')
        val open = text.indexOf('{', argsEnd)
        return text.substring(open, matching(text, open, '{', '}') + 1)
    }

    /** The index of the [close] that matches the [open] at [from]. */
    private fun matching(text: String, from: Int, open: Char, close: Char): Int {
        var depth = 0
        for (i in from until text.length) {
            if (text[i] == open) depth++
            if (text[i] == close && --depth == 0) return i
        }
        throw AssertionError("unbalanced $open$close from index $from")
    }
}
