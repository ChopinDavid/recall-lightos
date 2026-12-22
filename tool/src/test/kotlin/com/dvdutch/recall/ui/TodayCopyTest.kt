package com.dvdutch.recall.ui

import com.dvdutch.recall.api.TodayStats
import kotlin.test.Test
import kotlin.test.assertEquals

/** [TodayCopy]: the done screen's lines about the deck's studying today. */
class TodayCopyTest {

    private fun stats(
        answers: Int = 42,
        millis: Long = 12 * 60_000L,
        correct: Int = 37,
        youngPassed: Int = 9,
        youngFailed: Int = 1,
        maturePassed: Int = 28,
        matureFailed: Int = 2,
    ) = TodayStats(answers, millis, correct, youngPassed, youngFailed, maturePassed, matureFailed)

    @Test
    fun `a day of reviews reads as amount, accuracy and retention`() {
        assertEquals(
            listOf(
                "this deck today: 42 cards in 12 min",
                "88% correct · 5 again",
                "retention: 90% young · 93% mature",
            ),
            TodayCopy.lines(stats()),
        )
    }

    @Test
    fun `nothing studied today says nothing`() {
        assertEquals(emptyList(), TodayCopy.lines(TodayStats(0, 0, 0, 0, 0, 0, 0)))
    }

    @Test
    fun `only new cards today leave out retention`() {
        // New and learning cards haven't been seen a day before, so there is no retention yet.
        val lines = TodayCopy.lines(TodayStats(answers = 1, answerMillis = 40_000, correct = 1, youngPassed = 0, youngFailed = 0, maturePassed = 0, matureFailed = 0))
        assertEquals(listOf("this deck today: 1 card in 40s", "100% correct · 0 again"), lines)
    }

    @Test
    fun `retention names only the kinds of card that came up`() {
        val lines = TodayCopy.lines(stats(youngPassed = 0, youngFailed = 0, maturePassed = 3, matureFailed = 1))
        assertEquals("retention: 75% mature", lines.last())
    }

    @Test
    fun `durations under a minute are seconds, longer ones whole minutes`() {
        assertEquals("0s", TodayCopy.duration(0))
        assertEquals("59s", TodayCopy.duration(59_000))
        assertEquals("1 min", TodayCopy.duration(60_000))
        assertEquals("2 min", TodayCopy.duration(90_000))
        assertEquals("75 min", TodayCopy.duration(75 * 60_000L))
    }

    @Test
    fun `percentages never round a miss away`() {
        assertEquals(99, TodayCopy.percent(199, 200))
        assertEquals(1, TodayCopy.percent(1, 200))
        assertEquals(100, TodayCopy.percent(200, 200))
        assertEquals(0, TodayCopy.percent(0, 200))
        assertEquals(67, TodayCopy.percent(2, 3))
    }
}
