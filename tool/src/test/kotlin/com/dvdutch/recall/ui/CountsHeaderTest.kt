package com.dvdutch.recall.ui

import com.dvdutch.recall.api.Counts
import com.dvdutch.recall.api.StudyQueue
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [countsHeaderSegments]: the study header's `new · learning · review` pieces, with the count
 * the shown card comes from underlined (AnkiDroid's reviewer does the same).
 */
class CountsHeaderTest {

    private val counts = Counts(new = 12, learning = 3, review = 40)

    private fun underlined(queue: StudyQueue?, marked: Boolean = false): List<String> =
        countsHeaderSegments(counts, marked, queue).filter { it.underlined }.map { it.text }

    @Test
    fun `the pieces read as the old one-line header`() {
        assertEquals(
            "12 new · 3 learning · 40 review",
            countsHeaderSegments(counts, marked = false, queue = null).joinToString("") { it.text },
        )
    }

    @Test
    fun `a new card underlines the new count`() {
        assertEquals(listOf("12 new"), underlined(StudyQueue.NEW))
    }

    @Test
    fun `a learning or relearning card underlines the learning count`() {
        assertEquals(listOf("3 learning"), underlined(StudyQueue.LEARNING))
    }

    @Test
    fun `a review card underlines the review count`() {
        assertEquals(listOf("40 review"), underlined(StudyQueue.REVIEW))
    }

    @Test
    fun `no queue underlines nothing`() {
        assertEquals(emptyList(), underlined(null))
    }

    @Test
    fun `a marked note leads with the star, never underlined`() {
        val segments = countsHeaderSegments(counts, marked = true, queue = StudyQueue.NEW)
        assertEquals(CountsSegment("★ "), segments.first())
        assertEquals("★ 12 new · 3 learning · 40 review", segments.joinToString("") { it.text })
        assertEquals(listOf("12 new"), segments.filter { it.underlined }.map { it.text })
    }

    @Test
    fun `separators carry the spaces so the underline stays on the count`() {
        val separators = countsHeaderSegments(counts, marked = false, queue = StudyQueue.LEARNING)
            .filter { "·" in it.text }
        assertEquals(listOf(CountsSegment(" · "), CountsSegment(" · ")), separators)
    }
}
