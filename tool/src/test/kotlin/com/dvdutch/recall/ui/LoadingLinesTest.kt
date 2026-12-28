package com.dvdutch.recall.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A screen that keeps someone waiting says what for, never just "…". */
class LoadingLinesTest {

    @Test
    fun `the loading lines name the sync when there is one to wait for`() {
        assertEquals("loading your decks…", loadingDecksLine(syncing = false))
        assertEquals("syncing first, then loading your decks…", loadingDecksLine(syncing = true))
        assertEquals("opening the deck…", openingDeckLine(syncing = false))
        assertEquals("syncing first, then opening the deck…", openingDeckLine(syncing = true))
    }

    /**
     * There is no Compose-test dependency in `:tool`, so like [SettingsScrollWiringTest] this
     * reads the source. The one literal it allows is the blank of a cloze card, which is Anki's
     * own `[...]` and not a wait.
     */
    @Test
    fun `no screen shows an ellipsis on its own`() {
        // Tests run with the module dir as the working directory.
        val sources = File("src/main/kotlin/com/dvdutch/recall/ui").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue(sources.any { it.name == "StudyScreen.kt" }, "expected to find the screens' sources")
        val bare = Regex("\"\\s*(…|\\\\u2026|\\.{2,})\\s*\"")
        val found = sources.flatMap { file ->
            file.readLines().filter { line ->
                bare.containsMatchIn(line) && !line.trimStart().startsWith("*") && !line.trimStart().startsWith("//") &&
                    "node.hint" !in line
            }.map { "${file.name}: ${it.trim()}" }
        }
        assertEquals(emptyList(), found, "say what the screen is waiting for")
    }
}
