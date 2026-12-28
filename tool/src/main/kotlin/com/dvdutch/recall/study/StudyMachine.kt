package com.dvdutch.recall.study

import com.dvdutch.recall.api.AnswerIn
import com.dvdutch.recall.api.EngineApi
import com.dvdutch.recall.api.BridgeError
import com.dvdutch.recall.api.CardPayload
import com.dvdutch.recall.api.Counts
import com.dvdutch.recall.api.Leech
import com.dvdutch.recall.api.RenderNode
import com.dvdutch.recall.engine.parseTypeAnswerDiff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The observable state of a study session.
 *
 * The machine only ever exposes one of these; the UI renders whichever is
 * current. [ShowingBack] carries the reveal timestamp so grading can compute a
 * deterministic `ms_taken` without reaching for a global clock.
 */
sealed interface StudyState {
    /** Session is starting: `studyStart` + first `queue` fetch in flight. */
    data object Loading : StudyState

    /**
     * A card's front is up; [counts] reflect the most recent server report.
     * [undoAvailable] gates the UNDO control: true only when an answer was given
     * this session AND the engine reports an undoable answer op (see [StudyMachine]).
     */
    data class ShowingFront(
        val card: CardPayload,
        val counts: Counts,
        val undoAvailable: Boolean = false,
        val marked: Boolean = false,
        /**
         * The expected answer for a TYPE-ANSWER card ([CardPayload.typeAnswerExpected]),
         * or null for a normal card. Non-null is the signal to show the "TYPE ANSWER"
         * affordance; normal cards leave it null and show no prompt.
         */
        val typeAnswerExpected: String? = null,
        /** Set when the previous grade made that card a leech (see [StudyMachine.grade]). */
        val leech: Leech? = null,
    ) : StudyState

    /**
     * The back is revealed; [shownAtMs] is when the reveal happened.
     * [undoAvailable] gates the UNDO control (see [ShowingFront]).
     */
    data class ShowingBack(
        val card: CardPayload,
        val counts: Counts,
        val shownAtMs: Long,
        val undoAvailable: Boolean = false,
        val marked: Boolean = false,
        /**
         * For a TYPE-ANSWER card: the grading result to show near the top of the back —
         * a [TypeAnswerReveal.Diff] when the user typed something (rslib's backend-computed
         * diff), or a [TypeAnswerReveal.Expected] plain answer line when they revealed
         * without typing. Null for a normal card.
         */
        val typeAnswer: TypeAnswerReveal? = null,
        /** Set when the previous grade made that card a leech (see [StudyMachine.grade]). */
        val leech: Leech? = null,
    ) : StudyState

    /**
     * No cards remain NOW (or the session was finished); [reviewed] answers
     * counted. [counts] carries the most recent server report so the UI can
     * distinguish "all done" from "done for now — more due later today"
     * (e.g. `counts.learning > 0` with the queue empty).
     */
    data class Finished(
        val reviewed: Int,
        val sync: com.dvdutch.recall.api.SyncInfo?,
        val counts: Counts?,
        /**
         * The deck's studying so far today (rslib's statistics), when the session ran out of
         * cards; null when unavailable, or when the session was left early.
         */
        val today: com.dvdutch.recall.api.TodayStats? = null,
    ) : StudyState

    /** A bridge call failed. [retriable] distinguishes transient from terminal. */
    data class Failed(val cause: FailCause, val retriable: Boolean) : StudyState
}

/**
 * Why a [StudyState.Failed] happened, kept distinct so the UI renders the right
 * copy: a transport-level [BridgeError] is not the same as the bridge accepting
 * the request but rejecting one answer.
 */
sealed interface FailCause {
    /** A bridge call failed at the transport level; [error] is the taxonomy. */
    data class Transport(val error: BridgeError) : FailCause

    /** The bridge returned a per-item `"error"` status for the graded answer. */
    data object AnswerRejected : FailCause

    /**
     * Anything else the engine threw (e.g. rslib's not-found for a deck deleted on
     * desktop, or an unreadable media file). [detail] is the raw message, for logs.
     */
    data class Engine(val detail: String?) : FailCause
}

/**
 * How a TYPE-ANSWER card's back presents the grading result.
 *
 * The marker's original position in the card is lost by design (it is stripped at the
 * engine before compiling), so the reveal is shown as a clearly-set-off block near the
 * top of the back rather than inline where `{{type:Field}}` sat.
 */
sealed interface TypeAnswerReveal {
    /**
     * The user typed something: [node] is the styled render of rslib's backend-computed
     * diff (typeGood/typeBad/typeMissed → mono / mono+strike / mono+underline runs).
     */
    data class Diff(val node: RenderNode) : TypeAnswerReveal

    /**
     * The user revealed without typing: show the [answer] as a plain set-off line — never
     * a fabricated all-wrong diff.
     */
    data class Expected(val answer: String) : TypeAnswerReveal
}

/**
 * The pure-Kotlin study-session state machine.
 *
 * This is the only component that constructs [AnswerIn]s, and it does so under
 * strict rules: `states` is echoed byte-for-byte from the [CardPayload] the
 * server sent, `ms_taken` is `nowMs()` at grade minus when the question was shown, and
 * the answer `uuid` comes from the injected [uuid] generator. It NEVER inspects
 * or reinterprets scheduling data.
 *
 * All I/O goes through [EngineApi] (implemented on-device by
 * [com.dvdutch.recall.engine.LocalEngineApi]) so the machine is unit-testable on
 * the JVM with no Android or engine dependencies. [nowMs] and [uuid] are injected
 * to keep every transition deterministic under test.
 *
 * The buffer is topped up eagerly: whenever it drops below [PREFETCH_THRESHOLD]
 * cards a full `queue()` fetch is appended, and that fetch re-queries the engine
 * for whatever is due NOW. There is NO fixed session cap (AnkiDroid's model):
 * grading keeps pulling more due cards until a `queue()` fetch returns ZERO cards
 * — i.e. the engine's queue is genuinely exhausted — and only then is the session
 * [StudyState.Finished]. Cards held back because they are scheduled a few minutes
 * out (intraday learning past the learn-ahead window) are not "done"; they surface
 * in the Finished [Counts] so the UI can say they are due again later today.
 */
class StudyMachine(
    private val client: EngineApi,
    private val deckId: Long,
    private val nowMs: () -> Long,
    private val uuid: () -> String,
) {
    private val _state = MutableStateFlow<StudyState>(StudyState.Loading)
    val state: StateFlow<StudyState> = _state.asStateFlow()

    /** Local buffer of cards not yet answered; the head is the current card. */
    private val buffer = ArrayDeque<CardPayload>()

    /** Most recent counts the server reported (via start or a queue fetch). */
    private var counts: Counts = Counts(0, 0, 0)

    /**
     * Answers whose result counted (`applied`/`duplicate`) toward review, less those undone
     * since: the done screen shows it above rslib's own count of today's answers, which an
     * undone answer is gone from.
     */
    private var reviewed: Int = 0

    /** Recorded at reveal (the back's [StudyState.ShowingBack.shownAtMs]). */
    private var shownAtMs: Long = 0L

    /**
     * When the current card's QUESTION was shown. Anki times an answer from the question,
     * not the reveal, so `ms_taken` is measured from here (the engine caps it at the
     * deck's maximum answer seconds).
     */
    private var frontShownAtMs: Long = 0L

    /**
     * What the user typed for the CURRENT type-answer card, or null if nothing was typed
     * (or the card is normal). Set via [setTypedAnswer]; cleared whenever the visible card
     * changes ([settle]) so it can never leak into the next card. Consumed by [reveal] to
     * decide between a backend diff and the plain expected-answer line.
     */
    private var typedAnswer: String? = null

    /**
     * Whether the CURRENT note is marked. Seeded from the head card's
     * [CardPayload.marked] whenever the visible card changes ([settle]/[reveal]) and
     * flipped in place by [toggleMarkCurrent] from the engine's returned truth — so the
     * indicator reflects the latest toggle without a queue re-fetch.
     */
    private var currentMarked: Boolean = false

    /**
     * True once at least one answer has been posted this session. Half of the
     * UNDO gate: even if the engine reports an undoable op, we only offer undo
     * for an answer THIS session gave, never a stray op from before study opened.
     */
    private var answeredThisSession: Boolean = false

    /**
     * The engine's latest report of whether it holds an undoable op, refreshed
     * from every `queue()` response ([QueueResponse.undoableAnswer]). Combined
     * with [answeredThisSession] to derive the visible [StudyState.undoAvailable].
     */
    private var engineHasUndoableOp: Boolean = false

    /**
     * The revealed card retained across a retriable grade failure, so a follow-up
     * [grade] call can re-post the same answer. Cleared once a grade advances.
     */
    private var retainedBack: StudyState.ShowingBack? = null

    /**
     * What the last grade did to its card if it made it a leech, as the engine reported it
     * ([com.dvdutch.recall.api.AnswerResult.leech]). Carried on the next card's front and
     * back so the screen can say so (AnkiDroid shows the same message), and replaced by the
     * next grade; undo, bury, suspend and a restart clear it.
     */
    private var leech: Leech? = null

    /**
     * Begins (or restarts) the session: `studyStart` then the first `queue` fetch.
     * Idempotent restart semantics — a retry after a mid-session failure clears the
     * stale [buffer] and any [retainedBack] first, then fetches fresh, so leftover
     * cards from the prior attempt never stack. [reviewed] is deliberately NOT
     * reset: applied reviews really happened and persist across a restart.
     *
     * Emits [StudyState.ShowingFront] for the first card, [StudyState.Finished] if
     * none were returned, or [StudyState.Failed] on any bridge error.
     */
    suspend fun start() {
        _state.value = StudyState.Loading
        buffer.clear()
        retainedBack = null
        // A fresh (or retried) session has posted no answers YET, so the UNDO
        // control starts hidden regardless of any stale engine op; the first
        // grade this session re-arms it.
        answeredThisSession = false
        engineHasUndoableOp = false
        leech = null
        guard {
            client.studyStart(deckId)
            val response = client.queue()
            buffer.addAll(response.cards)
            counts = response.counts
            engineHasUndoableOp = response.undoableAnswer
            settleWithToday()
        }
    }

    /**
     * Records what the user typed for the CURRENT type-answer card (from the SDK text
     * editor, already sanitized by the UI). No-op unless a type-answer front is showing —
     * so a stray call on a normal card or the back can never seed a diff. A blank/empty
     * value clears the typed answer (reveal then shows the plain expected-answer line).
     */
    fun setTypedAnswer(text: String) {
        val current = _state.value
        if (current !is StudyState.ShowingFront || current.typeAnswerExpected == null) return
        typedAnswer = text.ifEmpty { null }
    }

    /**
     * Reveals the current card's back, recording the reveal time. For a TYPE-ANSWER card
     * it also resolves the [TypeAnswerReveal]: if the user typed something, it calls
     * rslib's own `compareTypedAnswer` (never a local diff) and parses the result into
     * styled nodes; if nothing was typed, it carries the plain expected answer. No-op
     * unless we are currently [StudyState.ShowingFront].
     *
     * Suspends because the type-answer compare is an engine call; it is routed through the
     * same serial driver lane as grade/undo by the ViewModel, so its state write is ordered
     * against them. A normal card takes no engine call and is unchanged.
     */
    suspend fun reveal() {
        val current = _state.value
        if (current !is StudyState.ShowingFront) return
        shownAtMs = nowMs()
        val reveal = resolveTypeAnswer(current.card)
        _state.value = StudyState.ShowingBack(
            current.card, current.counts, shownAtMs, undoAvailable(), currentMarked, reveal, leech,
        )
    }

    /**
     * Builds the [TypeAnswerReveal] for [card] on reveal, or null for a normal card:
     *   - no expected answer      → null (normal card, no affordance);
     *   - nothing typed           → [TypeAnswerReveal.Expected] (plain answer line);
     *   - something typed         → rslib's `compareTypedAnswer` diff, parsed to styled nodes.
     * The engine failing the compare is non-fatal here — we fall back to the expected-answer
     * line rather than failing the whole reveal (the compare is a display nicety, not grading).
     */
    private suspend fun resolveTypeAnswer(card: CardPayload): TypeAnswerReveal? {
        val expected = card.typeAnswerExpected ?: return null
        val typed = typedAnswer ?: return TypeAnswerReveal.Expected(expected)
        return try {
            val diffHtml = client.compareTypedAnswer(expected, typed, card.typeAnswerIgnoreAccents)
            TypeAnswerReveal.Diff(parseTypeAnswerDiff(diffHtml))
        } catch (_: Throwable) {
            // The diff is a display nicety, not grading: any compare/parse failure falls
            // back to the plain expected-answer line rather than crashing the reveal.
            TypeAnswerReveal.Expected(expected)
        }
    }

    /**
     * Grades the current (revealed) card with [rating], posting an [AnswerIn]
     * whose `states` is echoed byte-identically. On `applied`/`duplicate` the
     * review counter advances; on `stale`/`gone` the card is dropped without
     * counting; on `error` the machine keeps the card and reports
     * [StudyState.Failed]`(retriable = true)` so the grade can be retried.
     *
     * No-op unless we are currently [StudyState.ShowingBack].
     */
    suspend fun grade(rating: String) {
        // Grade the revealed card, or the one retained from a prior retriable failure.
        val back = _state.value as? StudyState.ShowingBack ?: retainedBack ?: return
        val card = back.card

        val answeredAt = nowMs()
        val answer = AnswerIn(
            uuid = uuid(),
            cardId = card.cardId,
            rating = rating,
            states = card.states, // echoed byte-for-byte; never reinterpreted
            msTaken = answeredAt - frontShownAtMs,
            answeredAt = answeredAt,
        )

        // Retain the card up front so ANY retriable failure (transport or `error`
        // result) leaves it available to re-grade; cleared once a grade advances.
        retainedBack = back
        guard {
            val answered = client.answer(listOf(answer)).firstOrNull()
            val result = answered?.status
            if (result == "error") {
                // Keep the card retained so the grade can be re-posted; surface
                // retriable. This is the ONLY outcome that preserves retainedBack.
                _state.value = StudyState.Failed(FailCause.AnswerRejected, retriable = true)
                return@guard
            }
            // Every terminal outcome (applied/duplicate/stale/gone/unknown) clears
            // the retained card, so a serialized double-tap grade becomes a true
            // no-op instead of re-posting the previous card as a ghost answer.
            retainedBack = null
            // An answer was posted this session: arm the UNDO gate. (The engine
            // side of the gate — engineHasUndoableOp — refreshes on the queue
            // fetch inside advance() below.)
            answeredThisSession = true
            // A leech note replaces the last one (or clears it) with every graded card.
            leech = answered?.leech
            when (result) {
                // applied / duplicate: the review counted.
                "applied", "duplicate" -> reviewed++
                // stale / gone / unknown: superseded, advance without counting.
                else -> Unit
            }
            advance()
        }
    }

    /**
     * Saves progress mid-session — the same sync (and backup) [finish] runs — without
     * ending it. Used when the app is paused (screen timeout, switching away).
     * Best-effort: a failed sync is ignored, as it is at session start. After a sync
     * that pulled changes, a card buffered here may have been reviewed or edited on
     * desktop, and grading it would be rejected as stale — so when the front is showing,
     * the queue is re-fetched (as after undo) and the session continues from the engine's
     * fresh head card. A revealed back is left alone; its grade, if stale, advances
     * without counting.
     */
    suspend fun checkpoint() {
        val info = try {
            client.studyFinish()
        } catch (_: BridgeError) {
            return
        }
        if (info.synced && _state.value is StudyState.ShowingFront) {
            guard {
                val response = client.queue()
                buffer.clear()
                buffer.addAll(response.cards)
                counts = response.counts
                engineHasUndoableOp = response.undoableAnswer
                settleWithToday()
            }
        }
    }

    /**
     * Ends the session, calling `studyFinish` best-effort. Always transitions to
     * [StudyState.Finished]: on success it carries the returned sync info, on any
     * failure it carries `sync = null`.
     */
    suspend fun finish() {
        val sync = try {
            client.studyFinish()
        } catch (_: BridgeError) {
            null
        }
        _state.value = StudyState.Finished(reviewed, sync, counts)
    }

    /**
     * Drops the answered head card, tops up the buffer when it falls below
     * [PREFETCH_THRESHOLD], and refreshes [counts] from the engine on EVERY grade
     * so the study-screen header ticks live instead of freezing at session-start
     * values until the buffer drains. Then re-derives the visible state.
     *
     * Two distinct fetch paths, one of which always runs:
     *   - Prefetch (buffer below threshold): a full `queue()` whose cards refill
     *     the buffer AND whose counts refresh the header — unchanged behaviour.
     *   - Counts-only refresh (buffer still full): a `queue(limit = 1)` from which
     *     we take ONLY `.counts`; its card(s) are deliberately DISCARDED so they
     *     never duplicate or reorder the still-buffered cards.
     *
     * This mirrors AnkiDroid, which re-queries `getQueuedCards(fetchLimit = 1)`
     * after every answer to keep its counts current. On-device this is an
     * in-process JNI call (microseconds), so refreshing every grade is cheap;
     * `queue(1)` compiles a single card payload we throw away, an acceptable cost
     * that avoids widening the frozen [EngineApi] contract with a counts-only
     * method. The card BUFFER cadence is unchanged: we do NOT fetch cards more
     * often, and [PREFETCH_THRESHOLD] is untouched.
     */
    private suspend fun advance() {
        if (buffer.isNotEmpty()) buffer.removeFirst()
        if (buffer.size < PREFETCH_THRESHOLD) {
            val response = client.queue()
            // rslib's queue still starts with the cards we've buffered but not yet
            // answered, so append only cards we don't already hold. Appending them all
            // showed those cards twice, and the second grade was rejected as stale and
            // silently dropped.
            val held = buffer.mapTo(HashSet()) { it.cardId }
            buffer.addAll(response.cards.filter { held.add(it.cardId) })
            counts = response.counts
            engineHasUndoableOp = response.undoableAnswer
        } else {
            // Buffer still full: refresh ONLY the counts (and the undo flag),
            // discarding fetched cards so they cannot pollute (duplicate/reorder)
            // the buffer.
            val response = client.queue(limit = 1)
            counts = response.counts
            engineHasUndoableOp = response.undoableAnswer
        }
        settleWithToday()
    }

    /**
     * Reverts the last grade via rslib's OWN undo — the same op AnkiDroid's toolbar
     * Undo drives — NEVER a local reconstruction. On success the just-answered card
     * returns to the top of the engine's queue and the due counts tick back; the
     * machine re-derives its whole visible state from a FRESH `queue()` fetch
     * (the correct post-undo order/counts come from the engine, not local
     * bookkeeping) and shows that card on its FRONT.
     *
     * The buffer is cleared and re-fetched because undo invalidates the buffered
     * order — the undone card jumps back to the head — so any locally buffered
     * cards are stale. Clearing + re-fetching is the simplest coherent choice and
     * keeps this component free of scheduling reasoning.
     *
     * Multi-step by construction: each call pops one op off the engine's undo
     * stack, and the refreshed [QueueResponse.undoableAnswer] tells the UI whether
     * a further undo remains. A no-op undo ([UndoResult.undone] false — empty
     * stack) leaves state untouched. Safe to call in ANY state (it early-returns
     * unless we hold a resolved front/back), so a stray tap can never corrupt the
     * session.
     */
    suspend fun undo() {
        // Only undo from a settled review state; never mid-load or mid-failure.
        val current = _state.value
        if (current !is StudyState.ShowingFront && current !is StudyState.ShowingBack) return
        guard {
            val result = client.undo()
            if (!result.undone) {
                // Nothing was on the stack: keep the flag honest and do NOT re-query.
                engineHasUndoableOp = result.undoableAnswer
                settle()
                return@guard
            }
            // The answer is no longer in the review log, so it doesn't count here either. The
            // engine can go on to undo an earlier session's answers, which never did.
            if (reviewed > 0) reviewed--
            // The engine reverted the answer. Its queue order/counts are now the
            // source of truth: drop the stale buffer and re-fetch from the top.
            buffer.clear()
            retainedBack = null
            // Undo restores the card (and any leech tag or suspension the answer brought).
            leech = null
            val response = client.queue()
            buffer.addAll(response.cards)
            counts = response.counts
            engineHasUndoableOp = response.undoableAnswer
            settle()
        }
    }

    /**
     * Buries the CURRENT card via rslib's own bury (never local logic): the card leaves
     * the queue until tomorrow. It advances exactly like a grade — drop the head, re-query
     * from the engine (the source of truth for the buried card's removal and the fresh
     * counts) and show the next card's front — but posts NO answer, so the review counter
     * does not move. The buried card must not reappear from the buffer; [advance]'s
     * re-query supplies the coherent remaining session. No-op unless a card is showing.
     */
    suspend fun buryCurrent() {
        val card = currentCard() ?: return
        guard {
            client.buryCard(card.cardId)
            leech = null
            advanceAfterAction()
        }
    }

    /**
     * Suspends the CURRENT card via rslib's own suspend (never local logic): the card
     * leaves the queue until unsuspended on desktop. Same advance/re-query discipline as
     * [buryCurrent] — the engine is the truth for the removal and refreshed counts.
     * No-op unless a card is showing.
     */
    suspend fun suspendCurrent() {
        val card = currentCard() ?: return
        guard {
            client.suspendCard(card.cardId)
            leech = null
            advanceAfterAction()
        }
    }

    /**
     * Toggles the "marked" tag on the CURRENT note via rslib (never local logic). Unlike
     * bury/suspend this does NOT advance: the same card stays shown, and only the mark
     * indicator flips — from the engine's returned truth ([currentMarked]) — so no queue
     * re-fetch is needed. No-op unless a card is showing.
     */
    suspend fun toggleMarkCurrent() {
        val card = currentCard() ?: return
        guard {
            currentMarked = client.toggleMark(card.noteId)
            reflectMark()
        }
    }

    /**
     * The current visible card (front or back), or null if we are not in a settled review
     * state — so a stray action tap mid-load/mid-failure is a safe no-op.
     */
    private fun currentCard(): CardPayload? = when (val s = _state.value) {
        is StudyState.ShowingFront -> s.card
        is StudyState.ShowingBack -> s.card
        else -> null
    }

    /**
     * Shared advance for bury/suspend: drop the acted-on head card and refresh from the
     * engine, exactly like a grade's [advance] but WITHOUT counting a review. The buried/
     * suspended card is gone from the queue, so the re-query returns the coherent remaining
     * session and the buffer never re-surfaces it.
     */
    private suspend fun advanceAfterAction() = advance()

    /**
     * Re-emits the current visible state with the refreshed [currentMarked] flag, keeping
     * the same side (front/back) and every other field — so a mark toggle updates only the
     * indicator and never advances or re-reveals.
     */
    private fun reflectMark() {
        when (val s = _state.value) {
            is StudyState.ShowingFront -> _state.value = s.copy(marked = currentMarked)
            is StudyState.ShowingBack -> _state.value = s.copy(marked = currentMarked)
            else -> Unit
        }
    }

    /**
     * Emits [StudyState.ShowingFront] for the head card, or [StudyState.Finished]
     * when the buffer is exhausted (session complete). Grading resets to the
     * front of the next card by design.
     */
    private fun settle() {
        // The visible card is (re)settling: any answer typed for the PREVIOUS card must
        // never leak into this one. Clearing here covers every transition — advance after a
        // grade, undo's re-fetch, bury/suspend — since they all funnel through settle().
        typedAnswer = null
        val next = buffer.firstOrNull()
        _state.value = if (next == null) {
            // Empty NOW, but carry the latest counts so the UI can say whether
            // more are due later today. No re-polling: anti-loop behavior intact.
            StudyState.Finished(reviewed, sync = null, counts = counts)
        } else {
            // Seed the mark indicator from the (now current) head card's payload; a
            // subsequent toggle updates currentMarked in place without a re-query.
            currentMarked = next.marked
            frontShownAtMs = nowMs()
            StudyState.ShowingFront(next, counts, undoAvailable(), currentMarked, next.typeAnswerExpected, leech)
        }
    }

    /**
     * [settle], and when that ran out of cards, add the deck's statistics for today to the
     * done screen ([EngineApi.todayStats]). Statistics are a nicety: if the engine can't give
     * them, the session finishes without them rather than failing.
     */
    private suspend fun settleWithToday() {
        settle()
        val done = _state.value as? StudyState.Finished ?: return
        val today = try {
            client.todayStats()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (today != null) _state.value = done.copy(today = today)
    }

    /**
     * The UNDO gate: offer undo ONLY when an answer was given THIS session AND the
     * engine currently reports an undoable op. The session clause keeps undo tied
     * to a grade the user just made (never a stale pre-study op); the engine clause
     * keeps it honest as the undo stack empties and avoids offering undo for
     * non-answer ops the engine never accumulates during a review-only session.
     */
    private fun undoAvailable(): Boolean = answeredThisSession && engineHasUndoableOp

    /**
     * Runs [block], mapping any [BridgeError] onto [StudyState.Failed]:
     * [BridgeError.Unauthorized] is terminal (`retriable = false`); every other
     * error is transient (`retriable = true`). Any other exception from the engine
     * becomes a retriable [FailCause.Engine] instead of crashing the app; coroutine
     * cancellation still propagates.
     */
    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (e: BridgeError) {
            _state.value = StudyState.Failed(
                FailCause.Transport(e),
                retriable = e !is BridgeError.Unauthorized,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.value = StudyState.Failed(FailCause.Engine(e.message), retriable = true)
        }
    }

    private companion object {
        /** Refill the buffer once it holds fewer than this many cards. */
        const val PREFETCH_THRESHOLD = 5
    }
}
