package com.dvdutch.recall.study

import com.dvdutch.recall.api.AnswerIn
import com.dvdutch.recall.api.AnswerResult
import com.dvdutch.recall.api.EngineApi
import com.dvdutch.recall.api.BridgeError
import com.dvdutch.recall.api.CardPayload
import com.dvdutch.recall.api.Counts
import com.dvdutch.recall.api.Leech
import com.dvdutch.recall.api.QueueResponse
import com.dvdutch.recall.api.StudyStartResponse
import com.dvdutch.recall.api.SyncInfo
import com.dvdutch.recall.api.TextNode
import com.dvdutch.recall.api.TextRun
import com.dvdutch.recall.api.TodayStats
import com.dvdutch.recall.api.UndoResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A scriptable [EngineApi] fake. Each collaborator is backed by a queue of
 * canned outcomes (a value to return or a [BridgeError] to throw) consumed in
 * order; call arguments are recorded for assertions.
 */
private class FakeBridge : EngineApi {
    sealed interface Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>
        data class Fail(val error: BridgeError) : Outcome<Nothing>
        /** Any other engine exception (rslib errors are not [BridgeError]s). */
        data class Crash(val error: Exception) : Outcome<Nothing>
    }

    val startScript = ArrayDeque<Outcome<StudyStartResponse>>()
    val queueScript = ArrayDeque<Outcome<QueueResponse>>()
    val answerScript = ArrayDeque<Outcome<List<AnswerResult>>>()
    val finishScript = ArrayDeque<Outcome<SyncInfo>>()
    val undoScript = ArrayDeque<Outcome<UndoResult>>()
    val buryScript = ArrayDeque<Outcome<Unit>>()
    val suspendScript = ArrayDeque<Outcome<Unit>>()
    val markScript = ArrayDeque<Outcome<Boolean>>()

    var startCalls = 0
    var queueCalls = 0
    var finishCalls = 0
    var undoCalls = 0
    val answerArgs = mutableListOf<List<AnswerIn>>()
    val buryArgs = mutableListOf<Long>()
    val suspendArgs = mutableListOf<Long>()
    val markArgs = mutableListOf<Long>()

    private fun <T> ArrayDeque<Outcome<T>>.next(): T = when (val o = removeFirst()) {
        is Outcome.Ok -> o.value
        is Outcome.Fail -> throw o.error
        is Outcome.Crash -> throw o.error
    }

    override suspend fun studyStart(deckId: Long): StudyStartResponse {
        startCalls++
        return startScript.next()
    }

    /** Like the engine: the script says what the whole queue holds, [limit] how much of it to return. */
    override suspend fun queue(limit: Int): QueueResponse {
        queueCalls++
        val whole = queueScript.next()
        return whole.copy(cards = whole.cards.take(limit))
    }

    /** When set, answers don't come back until it completes. */
    var answerGate: CompletableDeferred<Unit>? = null

    override suspend fun answer(answers: List<AnswerIn>): List<AnswerResult> {
        answerArgs.add(answers)
        answerGate?.await()
        return answerScript.next()
    }

    override suspend fun studyFinish(): SyncInfo {
        finishCalls++
        return finishScript.next()
    }

    override suspend fun undo(): UndoResult {
        undoCalls++
        return undoScript.next()
    }

    override suspend fun buryCard(cardId: Long) {
        buryArgs.add(cardId)
        buryScript.next()
    }

    override suspend fun suspendCard(cardId: Long) {
        suspendArgs.add(cardId)
        suspendScript.next()
    }

    override suspend fun toggleMark(noteId: Long): Boolean {
        markArgs.add(noteId)
        return markScript.next()
    }

    val compareArgs = mutableListOf<Triple<String, String, Boolean>>()
    val compareScript = ArrayDeque<Outcome<String>>()

    var todayStats: TodayStats? = null
    var todayError: Exception? = null
    var todayCalls = 0

    override suspend fun todayStats(): TodayStats? {
        todayCalls++
        todayError?.let { throw it }
        return todayStats
    }

    override suspend fun compareTypedAnswer(
        expected: String,
        provided: String,
        ignoreAccents: Boolean,
    ): String {
        compareArgs.add(Triple(expected, provided, ignoreAccents))
        return compareScript.next()
    }
}

class StudyMachineTest {

    private fun card(id: Long, states: String, marked: Boolean = false): CardPayload = CardPayload(
        cardId = id,
        noteId = id * 10,
        front = listOf(TextNode(listOf(TextRun("front $id")))),
        back = listOf(TextNode(listOf(TextRun("back $id")))),
        states = states,
        nextDueLabels = mapOf("good" to "1d"),
        marked = marked,
    )

    private val sync = SyncInfo(synced = true, detail = "ok")

    private fun counts(new: Int = 0, learning: Int = 0, review: Int = 0) =
        Counts(new = new, learning = learning, review = review)

    // A fixed clock: reveal reads 1_000, grade reads 1_200 -> ms_taken == 200.
    private fun clock(vararg values: Long): () -> Long {
        val q = ArrayDeque(values.toList())
        return { if (q.size > 1) q.removeFirst() else q.first() }
    }

    private fun uuids(vararg values: String): () -> String {
        val q = ArrayDeque(values.toList())
        return { q.removeFirst() }
    }

    private fun machine(
        bridge: FakeBridge,
        now: () -> Long = { 0L },
        uuid: () -> String = { "uuid" },
        deckId: Long = 42L,
    ) = StudyMachine(client = bridge, deckId = deckId, nowMs = now, uuid = uuid)

    // start -> ShowingFront with first card, exposing start counts.
    @Test
    fun startShowsFirstCard() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 2), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(card(1, "s1"), card(2, "s2")), counts(new = 2)),
            ),
        )
        val m = machine(bridge)

        m.start()

        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state")
        assertEquals(1L, state.card.cardId)
        assertEquals(2, state.counts.new)
        assertEquals(1, bridge.startCalls)
        assertEquals(1, bridge.queueCalls)
    }

    // reveal moves to ShowingBack recording shownAt from the clock.
    @Test
    fun revealRecordsShownAt() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))),
        )
        val m = machine(bridge, now = clock(1_000L))
        m.start()

        m.reveal()

        val state = m.state.value
        assertTrue(state is StudyState.ShowingBack, "was $state")
        assertEquals(1_000L, state.shownAtMs)
    }

    // reveal -> grade("good") posts a byte-identical AnswerIn and advances.
    @Test
    fun gradePostsAnswerAndAdvances() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 2), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(card(1, "STATES-1"), card(2, "STATES-2")), counts(new = 2)),
            ),
        )
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(2, "STATES-2")), counts(new = 1))),
        )
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        m.reveal()

        m.grade("good")

        val posted = bridge.answerArgs.single().single()
        assertEquals("u1", posted.uuid)
        assertEquals(1L, posted.cardId)
        assertEquals("good", posted.rating)
        assertEquals("STATES-1", posted.states) // echoed byte-identical
        assertEquals(200L, posted.msTaken) // 1200 - 1000
        assertEquals(1_200L, posted.answeredAt)

        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state")
        assertEquals(2L, state.card.cardId) // advanced to next card
    }

    // A grade that makes its card a leech carries the engine's report onto the next card's
    // front and back (the screen says so there); the next grade replaces it.
    @Test
    fun leechReportShowsOnTheNextCardUntilItIsGraded() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(review = 3), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(card(1, "s1"), card(2, "s2"), card(3, "s3")), counts(review = 3)),
            ),
        )
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card(2, "s2"), card(3, "s3")), counts(review = 2))))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card(3, "s3")), counts(review = 1))))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied", Leech.SUSPENDED))))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u2", "applied"))))
        val m = machine(bridge, uuid = uuids("u1", "u2"))
        m.start()
        assertNull((m.state.value as StudyState.ShowingFront).leech)

        m.reveal()
        m.grade("again")

        val next = m.state.value
        assertTrue(next is StudyState.ShowingFront, "was $next")
        assertEquals(2L, next.card.cardId)
        assertEquals(Leech.SUSPENDED, next.leech)
        m.reveal()
        assertEquals(Leech.SUSPENDED, (m.state.value as StudyState.ShowingBack).leech)

        m.grade("good")

        val after = m.state.value
        assertTrue(after is StudyState.ShowingFront, "was $after")
        assertEquals(3L, after.card.cardId)
        assertNull(after.leech)
    }

    // queue exhaustion (no cards + empty counts) -> Finished with reviewed count.
    @Test
    fun exhaustionFinishesWithReviewedCount() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))),
        )
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(emptyList(), counts())),
        )
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        m.reveal()

        m.grade("good")

        val state = m.state.value
        assertTrue(state is StudyState.Finished, "was $state")
        assertEquals(1, state.reviewed) // one applied answer counted
    }

    // Running out of cards puts the deck's statistics for today on the done screen.
    @Test
    fun exhaustionAddsTodaysStats() = runBlocking {
        val bridge = FakeBridge()
        val stats = TodayStats(
            answers = 12, answerMillis = 180_000, correct = 10,
            youngPassed = 4, youngFailed = 1, maturePassed = 3, matureFailed = 0,
        )
        bridge.todayStats = stats
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(emptyList(), counts())))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        val m = machine(bridge, uuid = uuids("u1"))
        m.start()
        assertEquals(0, bridge.todayCalls, "no statistics while cards are showing")
        m.reveal()

        m.grade("good")

        val state = m.state.value
        assertTrue(state is StudyState.Finished, "was $state")
        assertEquals(1, state.reviewed)
        assertEquals(stats, state.today)
    }

    // Statistics are a nicety: an engine that can't give them still finishes the session.
    @Test
    fun exhaustionFinishesEvenWhenStatsFail() = runBlocking {
        val bridge = FakeBridge()
        bridge.todayError = IllegalStateException("no stats")
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(), sync)))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(emptyList(), counts())))
        val m = machine(bridge)

        m.start()

        val state = m.state.value
        assertTrue(state is StudyState.Finished, "was $state")
        assertNull(state.today)
        assertEquals(1, bridge.todayCalls)
    }

    // SERVE-UNTIL-DONE: there is no session cap. However many cards are due, the session goes
    // on until the engine has none, asking for just the one it will show next.
    @Test
    fun servesEveryDueCardUntilTheEngineHasNone() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 29), sync)))
        val due = (1L..29L).map { card(it, "s$it") }
        for (left in 29 downTo 0) {
            bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(due.takeLast(left), counts(new = left))))
        }
        repeat(29) { i ->
            bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u$i", "applied"))))
        }
        val m = machine(bridge)
        m.start()

        val served = mutableListOf<Long>()
        while (m.state.value is StudyState.ShowingFront) {
            served.add((m.state.value as StudyState.ShowingFront).card.cardId)
            m.reveal()
            m.grade("good")
        }

        assertEquals((1L..29L).toList(), served)
        assertEquals(29, (m.state.value as StudyState.Finished).reviewed)
    }

    // Finished carries the counts from the MOST RECENT queue() response even when
    // it had no cards: learning cards may be due later today.
    @Test
    fun finishedCarriesLatestQueueCounts() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))),
        )
        // no cards NOW, but the engine reports 3 learning cards due later today.
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(emptyList(), counts(learning = 3))),
        )
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        m.reveal()

        m.grade("good")

        val state = m.state.value
        assertTrue(state is StudyState.Finished, "was $state")
        assertEquals(1, state.reviewed)
        assertEquals(3, state.counts?.learning) // "3 more due later today"
    }

    // stale/gone results advance WITHOUT counting toward reviewed.
    @Test
    fun staleResultAdvancesButDoesNotCount() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))),
        )
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(emptyList(), counts())))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "stale"))))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        m.reveal()

        m.grade("good")

        val state = m.state.value
        assertTrue(state is StudyState.Finished, "was $state")
        assertEquals(0, state.reviewed) // stale did not count
    }

    // An answer the engine turned down was not recorded, so if the engine still has the card
    // at the head of its queue, it is shown again (with fresh states) rather than passed over.
    @Test
    fun staleAnswerShowsTheCardAgainWhileItIsStillDue() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(review = 2), sync)))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1"), card(2, "s2")), counts(review = 2))))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1-fresh"), card(2, "s2")), counts(review = 2))))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "stale"))))
        val m = machine(bridge)
        m.start()
        m.reveal()

        m.grade("easy")

        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state")
        assertEquals("s1-fresh", state.card.states)
        assertEquals(2, state.counts.review)
    }

    // grade receiving status "error" -> Failed(retriable=true), same card retained.
    @Test
    fun errorResultFailsRetriableKeepingCard() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(7, "s7")), counts(new = 1))),
        )
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "error"))))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1", "u2"))
        m.start()
        m.reveal()

        m.grade("good")

        val state = m.state.value
        assertTrue(state is StudyState.Failed, "was $state")
        assertTrue(state.retriable)
        assertTrue(state.cause is FailCause.AnswerRejected, "was ${state.cause}")

        // Re-grade is possible: same card is retained. Script another answer.
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u2", "applied"))))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(emptyList(), counts())))
        m.grade("good")
        // the second answer was for the same card 7
        assertEquals(7L, bridge.answerArgs.last().single().cardId)
    }

    // A mid-session transport failure then start() again shows the fresh queue's
    // first card, nothing left over from before. reviewed still counts the one applied answer (real reviews persist).
    @Test
    fun startAfterFailureShowsTheFreshQueue() = runBlocking {
        val bridge = FakeBridge()
        // Queue A: two cards. Grade card 1 (applied). The fetch of card 2 fails.
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 2), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(card(1, "A1"), card(2, "A2")), counts(new = 2)),
            ),
        )
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        bridge.queueScript.add(FakeBridge.Outcome.Fail(BridgeError.Unreachable))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        m.reveal()
        m.grade("good") // applied -> reviewed=1, then the fetch fails -> Failed

        assertTrue(m.state.value is StudyState.Failed, "was ${m.state.value}")

        // Retry: start() again with a fresh queue B. Card 2 must be gone.
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(9, "B9")), counts(new = 1))),
        )
        m.start()

        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state")
        assertEquals(9L, state.card.cardId) // queue B's first card, not A's leftover
    }

    // A second grade after an applied answer is a true no-op: the
    // second grade() (not ShowingBack, retainedBack cleared on success) posts
    // nothing and leaves the next card's ShowingFront untouched.
    @Test
    fun doubleGradeAfterSuccessIsNoop() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 2), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(card(1, "s1"), card(2, "s2")), counts(new = 2)),
            ),
        )
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card(2, "s2")), counts(new = 1))))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        m.reveal()
        m.grade("good") // applied -> advance to card 2

        val afterFirst = m.state.value
        assertTrue(afterFirst is StudyState.ShowingFront, "was $afterFirst")
        assertEquals(2L, afterFirst.card.cardId)

        m.grade("good") // double-tap: not ShowingBack, retainedBack cleared -> no-op

        assertEquals(1, bridge.answerArgs.size) // answer() called exactly once
        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state")
        assertEquals(2L, state.card.cardId) // unchanged
    }

    // A real double tap: the second grade arrives while the first is still in the engine. It
    // waits its turn and finds the next card's front, so it answers nothing. (Both used to
    // get in: the second was rejected as stale, and moved the session on a card too far.)
    @Test
    fun doubleTapWhileTheFirstGradeIsInTheEngineIsNoop() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 3), sync)))
        val due = (1L..3L).map { card(it, "s$it") }
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(due, counts(new = 3))))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(due.drop(1), counts(new = 2))))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(due.drop(2), counts(new = 1))))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u2", "stale"))))
        val inEngine = CompletableDeferred<Unit>()
        bridge.answerGate = inEngine
        val m = machine(bridge)
        m.start()
        m.reveal()

        val taps = List(2) { launch { m.grade("easy") } }
        yield() // both taps are in: the first inside answer(), the second behind it
        inEngine.complete(Unit)
        taps.joinAll()

        assertEquals(1, bridge.answerArgs.size, "one tap, one answer")
        assertEquals(2L, (m.state.value as StudyState.ShowingFront).card.cardId)
    }

    // An "error" outcome keeps retainedBack so the legitimate re-grade path works.
    // (Same intent as errorResultFailsRetriableKeepingCard; asserts the retained
    // re-grade explicitly, guarding against over-clearing retainedBack.)
    @Test
    fun errorKeepsRetainedForRegrade() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(7, "s7")), counts(new = 1))),
        )
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "error"))))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1", "u2"))
        m.start()
        m.reveal()
        m.grade("good") // error -> Failed(retriable), card retained

        assertTrue(m.state.value is StudyState.Failed, "was ${m.state.value}")

        // Re-grade without reveal succeeds against the retained card 7.
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u2", "applied"))))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(emptyList(), counts())))
        m.grade("good")

        assertEquals(2, bridge.answerArgs.size)
        assertEquals(7L, bridge.answerArgs.last().single().cardId)
    }

    // Every grade refreshes the visible counts from the engine.
    // (Regression: counts froze at session start until a batch of cards ran out.)
    @Test
    fun gradeRefreshesCounts() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 20), sync)))
        val due = (1L..20L).map { card(it, "s$it") }
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(due, counts(new = 20))))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(due.drop(1), counts(new = 19))))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        m.reveal()

        m.grade("good")

        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state")
        assertEquals(19, state.counts.new) // counts ticked, not frozen at 20
    }

    // An "Again" that moves a new card to learning shows the updated learning
    // count on the very next emitted state.
    @Test
    fun againMovesNewToLearningOnNextState() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 20), sync)))
        val initial = (1L..20L).map { card(it, "s$it") }
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(initial, counts(new = 20))))
        // After "again": one new became a learning card.
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(initial.drop(1), counts(new = 19, learning = 1)),
            ),
        )
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        m.reveal()

        m.grade("again")

        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state")
        assertEquals(19, state.counts.new)
        assertEquals(1, state.counts.learning) // moved to learning immediately
    }

    // The next card is whichever the ENGINE now has at the head of its queue, not whichever
    // followed when the session began: a sync can rebuild the queue in another order, and
    // rslib only takes an answer for the card at its head.
    @Test
    fun followsTheEngineWhenItsQueueIsReordered() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 4), sync)))
        fun queue(vararg ids: Long) =
            FakeBridge.Outcome.Ok(QueueResponse(ids.map { card(it, "s$it") }, counts(new = ids.size)))
        bridge.queueScript.add(queue(1, 2, 3, 4))
        bridge.queueScript.add(queue(4, 3, 2)) // rebuilt
        bridge.queueScript.add(queue(3, 2))
        repeat(2) { bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u", "applied")))) }
        val m = machine(bridge)
        m.start()

        m.reveal()
        m.grade("good")
        assertEquals(4L, (m.state.value as StudyState.ShowingFront).card.cardId)
        m.reveal()
        m.grade("good")
        assertEquals(3L, (m.state.value as StudyState.ShowingFront).card.cardId)
        assertEquals(listOf(1L, 4L), bridge.answerArgs.map { it.single().cardId })
    }

    // Anki times an answer from when the question appears, not from the reveal.
    @Test
    fun answerTimeIsMeasuredFromTheQuestion() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(emptyList(), counts())))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        // Question shown at 1000, revealed at 5000, graded at 6000.
        val m = machine(bridge, now = clock(1_000L, 5_000L, 6_000L), uuid = uuids("u1"))
        m.start()
        m.reveal()
        m.grade("good")
        assertEquals(5_000L, bridge.answerArgs.single().single().msTaken)
    }

    // A checkpoint whose sync pulled changes re-fetches the queue on the front, so a card
    // reviewed or edited on desktop during the pause isn't graded with stale states.
    @Test
    fun checkpointAfterASyncRefetchesTheQueueOnTheFront() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 2), sync)))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1-old"), card(2, "s2")), counts(new = 2))))
        bridge.finishScript.add(FakeBridge.Outcome.Ok(SyncInfo(synced = true, detail = "ok")))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1-fresh")), counts(new = 1))))
        val m = machine(bridge)
        m.start()
        m.checkpoint()
        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state")
        assertEquals("s1-fresh", state.card.states)
        assertEquals(1, state.counts.new)
    }

    // A non-BridgeError engine exception (e.g. rslib not-found for a deck deleted on
    // desktop) must become a retriable failure, not crash the app.
    @Test
    fun engineExceptionBecomesRetriableFailure() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Crash(IllegalStateException("deck not found")))
        val m = machine(bridge)
        m.start()

        val state = m.state.value
        assertTrue(state is StudyState.Failed, "was $state")
        assertEquals(FailCause.Engine("deck not found"), state.cause)
        assertTrue(state.retriable)
    }

    // 401 mid-session -> Failed(retriable=false).
    @Test
    fun unauthorizedMidSessionFailsNonRetriable() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))),
        )
        bridge.answerScript.add(FakeBridge.Outcome.Fail(BridgeError.Unauthorized))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        m.reveal()

        m.grade("good")

        val state = m.state.value
        assertTrue(state is StudyState.Failed, "was $state")
        val cause = state.cause
        assertTrue(cause is FailCause.Transport, "was $cause")
        assertSame(BridgeError.Unauthorized, cause.error)
        assertTrue(!state.retriable)
    }

    // Unreachable during start -> Failed(retriable=true).
    @Test
    fun unreachableDuringStartFailsRetriable() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Fail(BridgeError.Unreachable))
        val m = machine(bridge)

        m.start()

        val state = m.state.value
        assertTrue(state is StudyState.Failed, "was $state")
        assertTrue(state.retriable)
    }

    // finish() calls studyFinish and yields Finished with its sync info.
    @Test
    fun finishSurfacesSyncInfo() = runBlocking {
        val bridge = FakeBridge()
        bridge.finishScript.add(FakeBridge.Outcome.Ok(SyncInfo(synced = true, detail = "synced")))
        val m = machine(bridge)

        m.finish()

        val state = m.state.value
        assertTrue(state is StudyState.Finished, "was $state")
        assertEquals("synced", state.sync?.detail)
    }

    // finish() best-effort: studyFinish failure still yields Finished(sync=null).
    @Test
    fun finishBestEffortOnFailure() = runBlocking {
        val bridge = FakeBridge()
        bridge.finishScript.add(FakeBridge.Outcome.Fail(BridgeError.Unreachable))
        val m = machine(bridge)

        m.finish()

        val state = m.state.value
        assertTrue(state is StudyState.Finished, "was $state")
        assertNull(state.sync)
    }

    // --- Undo (rslib's own undo, backend-computed) --------------------------------

    // answer a card -> undo -> the SAME card is shown again on its FRONT, with counts
    // matching the engine's post-undo counts. undo() is called and the engine re-queried.
    @Test
    fun undoBringsBackTheAnsweredCardOnItsFront() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 2), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(card(1, "s1"), card(2, "s2")), counts(new = 2)),
            ),
        )
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(2, "s2")), counts(new = 1))),
        )
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        m.reveal()
        m.grade("good") // advanced off card 1

        // The engine reverts the answer: card 1 returns to the top of the queue, counts restored.
        bridge.undoScript.add(FakeBridge.Outcome.Ok(UndoResult(undone = true, undoableAnswer = false)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(card(1, "s1"), card(2, "s2")), counts(new = 2)),
            ),
        )

        m.undo()

        assertEquals(1, bridge.undoCalls, "undo must call the engine's own undo")
        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state") // FRONT side, not back
        assertEquals(1L, state.card.cardId) // the SAME card returns
        assertEquals(2, state.counts.new) // counts ticked back to the pre-answer value
    }

    // undo with nothing to undo must be safe: no crash, state uncorrupted, and it does
    // NOT re-query the queue (nothing changed).
    @Test
    fun undoWithNothingToUndoIsSafe() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))),
        )
        val m = machine(bridge)
        m.start()
        val before = m.state.value

        bridge.undoScript.add(FakeBridge.Outcome.Ok(UndoResult(undone = false)))
        m.undo()

        assertEquals(1, bridge.undoCalls)
        assertEquals(1, bridge.queueCalls, "no re-query when nothing was undone")
        val after = m.state.value
        assertTrue(after is StudyState.ShowingFront, "was $after")
        assertEquals(1L, after.card.cardId) // unchanged
    }

    // answer -> undo -> answer again works: no card is shown twice or
    // skipped, and the second answer targets the card the undo brought back.
    @Test
    fun answerUndoAnswerAgain() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 2), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(card(1, "s1"), card(2, "s2")), counts(new = 2)),
            ),
        )
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card(2, "s2")), counts(new = 1))))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1", "u2"))
        m.start()
        m.reveal()
        m.grade("good") // off card 1

        // Undo: card 1 comes back at the top.
        bridge.undoScript.add(FakeBridge.Outcome.Ok(UndoResult(undone = true)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(card(1, "s1"), card(2, "s2")), counts(new = 2)),
            ),
        )
        m.undo()
        assertEquals(1L, (m.state.value as StudyState.ShowingFront).card.cardId)

        // Answer card 1 AGAIN: it grades cleanly and advances to card 2 (no dup, no skip).
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u2", "applied"))))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card(2, "s2")), counts(new = 1))))
        m.reveal()
        m.grade("good")

        assertEquals(1L, bridge.answerArgs.last().single().cardId) // re-answered card 1
        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state")
        assertEquals(2L, state.card.cardId) // advanced to card 2, not a duplicate of 1
    }

    // The UNDO control gate: ShowingFront exposes undoAvailable = true only once an
    // answer was given this session AND the engine reports an undoable op. Before any
    // answer it is false (queue reports undoableAnswer = false).
    @Test
    fun undoAvailableTracksEngineAndSessionAnswer() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 2), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(
                    listOf(card(1, "s1"), card(2, "s2")),
                    counts(new = 2),
                    undoableAnswer = false,
                ),
            ),
        )
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        // No answer yet -> the control must be hidden.
        assertEquals(false, (m.state.value as StudyState.ShowingFront).undoAvailable)

        // After answering, the post-grade fetch reports an undoable op.
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(2, "s2")), counts(new = 1), undoableAnswer = true)),
        )
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        m.reveal()
        m.grade("good")

        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state")
        assertEquals(true, state.undoAvailable) // answered this session AND engine has an undoable op
    }

    // --- Card actions: bury / suspend / mark --------------------------------------

    // Bury the current card: the engine's buryCard is called with the current card id,
    // the buried card is dropped, the machine advances to the next card, and counts are
    // refreshed from a fresh engine re-query (the buried card must NOT reappear).
    @Test
    fun buryDropsCurrentAdvancesAndRefreshesCounts() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 2), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(card(1, "s1"), card(2, "s2")), counts(new = 2)),
            ),
        )
        val m = machine(bridge)
        m.start()

        // The engine buries card 1, then the fresh re-query returns only card 2, counts down.
        bridge.buryScript.add(FakeBridge.Outcome.Ok(Unit))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(2, "s2")), counts(new = 1))),
        )

        m.buryCurrent()

        assertEquals(listOf(1L), bridge.buryArgs) // buried the current card
        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state") // advanced, on front
        assertEquals(2L, state.card.cardId) // the buried card 1 is gone; card 2 shown
        assertEquals(1, state.counts.new) // counts refreshed from the engine
    }

    // Suspend the current card: same shape as bury (engine op + advance + re-query).
    @Test
    fun suspendDropsCurrentAdvancesAndRefreshesCounts() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 2), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(card(1, "s1"), card(2, "s2")), counts(new = 2)),
            ),
        )
        val m = machine(bridge)
        m.start()

        bridge.suspendScript.add(FakeBridge.Outcome.Ok(Unit))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(2, "s2")), counts(new = 1))),
        )

        m.suspendCurrent()

        assertEquals(listOf(1L), bridge.suspendArgs)
        val state = m.state.value
        assertTrue(state is StudyState.ShowingFront, "was $state")
        assertEquals(2L, state.card.cardId)
        assertEquals(1, state.counts.new)
    }

    // Burying the LAST due card must finish the session: the empty re-query settles to
    // Finished, carrying the engine's latest counts (e.g. cards due later today) and the
    // reviewed count (bury posts no answer, so reviewed stays 0).
    @Test
    fun buryingTheLastDueCardFinishes() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))),
        )
        val m = machine(bridge)
        m.start()

        // Bury card 1 (the only card): the fresh re-query returns NOTHING but reports 2
        // learning cards due later today.
        bridge.buryScript.add(FakeBridge.Outcome.Ok(Unit))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(emptyList(), counts(learning = 2))),
        )

        m.buryCurrent()

        assertEquals(listOf(1L), bridge.buryArgs)
        val state = m.state.value
        assertTrue(state is StudyState.Finished, "was $state") // no cards left -> Finished
        assertEquals(0, state.reviewed) // bury is not a review
        assertEquals(2, state.counts?.learning) // "2 more due later today"
    }

    // Suspending the LAST due card finishes likewise (same empty-re-query -> Finished path).
    @Test
    fun suspendingTheLastDueCardFinishes() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))),
        )
        val m = machine(bridge)
        m.start()

        bridge.suspendScript.add(FakeBridge.Outcome.Ok(Unit))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(emptyList(), counts())))

        m.suspendCurrent()

        assertEquals(listOf(1L), bridge.suspendArgs)
        val state = m.state.value
        assertTrue(state is StudyState.Finished, "was $state")
        assertEquals(0, state.reviewed)
    }

    // The UNDO gate stays tied to ANSWER ops, not bury: after a bury (no answer posted)
    // undoAvailable is false, calling undo() anyway is a safe no-op, and a subsequent grade
    // re-arms undo so it works again.
    @Test
    fun undoAfterBuryIsGuardedToAnswerOps() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 3), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(
                    listOf(card(1, "s1"), card(2, "s2"), card(3, "s3")),
                    counts(new = 3),
                    undoableAnswer = false,
                ),
            ),
        )
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()

        // Bury card 1. Even though the engine now holds an undoable bury op, no ANSWER was
        // posted this session, so the control stays hidden.
        bridge.buryScript.add(FakeBridge.Outcome.Ok(Unit))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(
                    listOf(card(2, "s2"), card(3, "s3")),
                    counts(new = 2),
                    undoableAnswer = true, // engine has an op, but it's a bury, not our answer
                ),
            ),
        )
        m.buryCurrent()
        assertEquals(false, (m.state.value as StudyState.ShowingFront).undoAvailable)

        // Defensive: calling undo() anyway is safe — the engine reports nothing to bring
        // back as an answer; state stays coherent on card 2.
        bridge.undoScript.add(FakeBridge.Outcome.Ok(UndoResult(undone = false, undoableAnswer = true)))
        m.undo()
        val afterStrayUndo = m.state.value
        assertTrue(afterStrayUndo is StudyState.ShowingFront, "was $afterStrayUndo")
        assertEquals(2L, afterStrayUndo.card.cardId) // uncorrupted

        // Now GRADE card 2: an answer is posted this session, re-arming the undo gate.
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(3, "s3")), counts(new = 1), undoableAnswer = true)),
        )
        m.reveal()
        m.grade("good")

        val afterGrade = m.state.value
        assertTrue(afterGrade is StudyState.ShowingFront, "was $afterGrade")
        assertEquals(3L, afterGrade.card.cardId)
        assertEquals(true, afterGrade.undoAvailable) // undo works again after an answer

        // And undo now brings the graded card 2 back on its front.
        bridge.undoScript.add(FakeBridge.Outcome.Ok(UndoResult(undone = true, undoableAnswer = false)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(2, "s2"), card(3, "s3")), counts(new = 2))),
        )
        m.undo()
        val afterUndo = m.state.value
        assertTrue(afterUndo is StudyState.ShowingFront, "was $afterUndo")
        assertEquals(2L, afterUndo.card.cardId) // the graded card returned
    }

    // Mark the current note: state reflects nowMarked, the SAME card stays shown (no
    // advance, no re-query), toggling again unmarks it.
    @Test
    fun markTogglesStateWithoutAdvancing() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))),
        )
        val m = machine(bridge)
        m.start()
        assertEquals(false, (m.state.value as StudyState.ShowingFront).marked)

        bridge.markScript.add(FakeBridge.Outcome.Ok(true))
        m.toggleMarkCurrent()

        assertEquals(listOf(10L), bridge.markArgs) // toggled the current note (id 1*10)
        assertEquals(1, bridge.queueCalls) // no re-query: mark does not advance
        val marked = m.state.value
        assertTrue(marked is StudyState.ShowingFront, "was $marked")
        assertEquals(1L, marked.card.cardId) // same card still shown
        assertEquals(true, marked.marked) // indicator on

        // Toggle again -> unmarked.
        bridge.markScript.add(FakeBridge.Outcome.Ok(false))
        m.toggleMarkCurrent()
        val unmarked = m.state.value
        assertTrue(unmarked is StudyState.ShowingFront, "was $unmarked")
        assertEquals(false, unmarked.marked)
    }

    // Mark works from the revealed (back) side too, staying on the back without advancing.
    @Test
    fun markTogglesFromBackSideWithoutAdvancing() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(QueueResponse(listOf(card(1, "s1")), counts(new = 1))),
        )
        val m = machine(bridge, now = clock(1_000L))
        m.start()
        m.reveal()

        bridge.markScript.add(FakeBridge.Outcome.Ok(true))
        m.toggleMarkCurrent()

        val state = m.state.value
        assertTrue(state is StudyState.ShowingBack, "was $state") // still on the back
        assertEquals(1L, state.card.cardId)
        assertEquals(true, state.marked)
        assertEquals(1_000L, state.shownAtMs) // reveal time preserved
    }

    // --- Type-answer cards -------------------------------------------------------

    private fun typeCard(id: Long, states: String, expected: String, ignoreAccents: Boolean = false) =
        card(id, states).copy(typeAnswerExpected = expected, typeAnswerIgnoreAccents = ignoreAccents)

    private fun startWith(bridge: FakeBridge, card: CardPayload, now: () -> Long = clock(1_000L)): StudyMachine {
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 1), sync)))
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(card), counts(new = 1))))
        val m = machine(bridge, now = now)
        runBlocking { m.start() }
        return m
    }

    @Test
    fun `a normal card exposes no type-answer affordance on the front`() = runBlocking {
        val bridge = FakeBridge()
        val m = startWith(bridge, card(1, "s1"))
        val front = m.state.value as StudyState.ShowingFront
        assertNull(front.typeAnswerExpected, "a normal card must expose no type-answer prompt")
    }

    @Test
    fun `a type-answer card exposes the expected answer prompt on the front`() = runBlocking {
        val bridge = FakeBridge()
        val m = startWith(bridge, typeCard(1, "s1", "Paris"))
        val front = m.state.value as StudyState.ShowingFront
        assertEquals("Paris", front.typeAnswerExpected)
    }

    @Test
    fun `typing then revealing carries the backend diff nodes on the back`() = runBlocking {
        val bridge = FakeBridge()
        val m = startWith(bridge, typeCard(1, "s1", "Paris"))
        bridge.compareScript.add(
            FakeBridge.Outcome.Ok(
                "<code id=typeans><span class=typeBad>p</span><span class=typeGood>aris</span></code>",
            ),
        )
        m.setTypedAnswer("paris")
        m.reveal()

        // The machine called compareTypedAnswer with the expected + typed value.
        assertEquals(Triple("Paris", "paris", false), bridge.compareArgs.single())

        val back = m.state.value as StudyState.ShowingBack
        val reveal = back.typeAnswer
        assertTrue(reveal is TypeAnswerReveal.Diff, "typed reveal must carry a diff, was $reveal")
        // The diff node preserves the wrong-char flag (the parsed 'p' is struck).
        val runs = (reveal.node as TextNode).runs
        assertTrue(runs.any { it.strike }, "the diff must flag the wrong char: $runs")
    }

    @Test
    fun `an nc type-answer card asks the compare to ignore accents`() = runBlocking {
        val bridge = FakeBridge()
        val m = startWith(bridge, typeCard(1, "s1", "café", ignoreAccents = true))
        bridge.compareScript.add(FakeBridge.Outcome.Ok("<code id=typeans></code>"))
        m.setTypedAnswer("cafe")
        m.reveal()
        assertEquals(Triple("café", "cafe", true), bridge.compareArgs.single())
    }

    @Test
    fun `revealing WITHOUT typing shows the expected answer never a fake diff`() = runBlocking {
        val bridge = FakeBridge()
        val m = startWith(bridge, typeCard(1, "s1", "Paris"))
        m.reveal()

        // No compare call is made when nothing was typed.
        assertTrue(bridge.compareArgs.isEmpty(), "no compare call without a typed answer")
        val back = m.state.value as StudyState.ShowingBack
        val reveal = back.typeAnswer
        assertTrue(reveal is TypeAnswerReveal.Expected, "untyped reveal must show the expected answer")
        assertEquals("Paris", reveal.answer)
    }

    @Test
    fun `the typed answer is cleared after advancing to the next card`() = runBlocking {
        val bridge = FakeBridge()
        bridge.startScript.add(FakeBridge.Outcome.Ok(StudyStartResponse(counts(new = 2), sync)))
        bridge.queueScript.add(
            FakeBridge.Outcome.Ok(
                QueueResponse(listOf(typeCard(1, "s1", "Paris"), typeCard(2, "s2", "Berlin")), counts(new = 2)),
            ),
        )
        bridge.queueScript.add(FakeBridge.Outcome.Ok(QueueResponse(listOf(typeCard(2, "s2", "Berlin")), counts(new = 1))))
        bridge.answerScript.add(FakeBridge.Outcome.Ok(listOf(AnswerResult("u1", "applied"))))
        bridge.compareScript.add(FakeBridge.Outcome.Ok("<code id=typeans><span class=typeGood>Paris</span></code>"))
        val m = machine(bridge, now = clock(1_000L, 1_200L), uuid = uuids("u1"))
        m.start()
        m.setTypedAnswer("Paris")
        m.reveal()
        m.grade("good")

        // Now on card 2's front: the previous typed answer must NOT leak in.
        val front = m.state.value as StudyState.ShowingFront
        assertEquals(2L, front.card.cardId)
        // Revealing card 2 without typing shows its expected answer, proving the input reset.
        m.reveal()
        assertTrue(bridge.compareArgs.size == 1, "card 2 was not typed, so no second compare call")
        val back = m.state.value as StudyState.ShowingBack
        assertTrue(back.typeAnswer is TypeAnswerReveal.Expected, "card 2 back must show expected, not a stale diff")
    }
}
