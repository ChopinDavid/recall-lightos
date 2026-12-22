package com.dvdutch.recall.engine

import anki.scheduler.QueuedCards
import com.dvdutch.recall.api.StudyQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** [studyQueueOf]: rslib's queue for a queued card, as the counts header names it. */
class StudyQueueTest {

    @Test
    fun `each rslib queue maps to its count`() {
        assertEquals(StudyQueue.NEW, studyQueueOf(QueuedCards.Queue.NEW))
        assertEquals(StudyQueue.LEARNING, studyQueueOf(QueuedCards.Queue.LEARNING))
        assertEquals(StudyQueue.REVIEW, studyQueueOf(QueuedCards.Queue.REVIEW))
    }

    @Test
    fun `an unknown queue underlines nothing`() {
        assertNull(studyQueueOf(QueuedCards.Queue.UNRECOGNIZED))
    }
}
