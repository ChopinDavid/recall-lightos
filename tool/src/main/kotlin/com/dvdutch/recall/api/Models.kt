package com.dvdutch.recall.api

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Shared JSON configuration for parsing bridge responses.
 *
 * `ignoreUnknownKeys` keeps us forward-compatible when the bridge adds fields
 * to a payload we already know about.
 */
val BridgeJson: Json = Json { ignoreUnknownKeys = true }

@Serializable
data class Deck(
    val id: Long,
    val name: String,
    val new: Int,
    val learning: Int,
    val review: Int,
)

@Serializable
data class DecksResponse(val decks: List<Deck>)

@Serializable
data class Counts(val new: Int, val learning: Int, val review: Int)

@Serializable
data class QueueResponse(
    val cards: List<CardPayload>,
    val counts: Counts,
    // True when the engine reports an undoable operation on its stack (the last
    // answer, in a review-only session). Additive to the frozen contract with a
    // safe default, so older callers/tests and JSON payloads lacking it stay valid.
    // The StudyMachine uses it (AND an answered-this-session flag) to gate the
    // UNDO control — mirrors AnkiDroid enabling Undo only when the backend has an
    // undoable op.
    @SerialName("undoable_answer") val undoableAnswer: Boolean = false,
)

/**
 * The outcome of a [EngineApi.undo] call: rslib's own undo (the same op
 * AnkiDroid's toolbar Undo drives), never a local reconstruction. [undone] is
 * false when there was nothing on the undo stack to revert (a safe no-op).
 * [undoableAnswer] reports whether, AFTER this undo, the engine still has an
 * undoable op — so the UI can keep the UNDO control visible for a further tap
 * (multi-step) or hide it once the stack is exhausted.
 */
@Serializable
data class UndoResult(
    val undone: Boolean,
    @SerialName("undoable_answer") val undoableAnswer: Boolean = false,
)

@Serializable
data class CardPayload(
    @SerialName("card_id") val cardId: Long,
    @SerialName("note_id") val noteId: Long,
    val front: List<RenderNode>,
    val back: List<RenderNode>,
    val states: String,
    @SerialName("next_due_labels") val nextDueLabels: Map<String, String>,
    // Ordered [sound:] media filenames per side (empty when the side has no audio). The
    // back's are only the ones it adds itself, not those of a question it repeats.
    // Additive to the frozen EngineApi contract: StudyMachine ignores these, and the
    // defaults keep older callers/tests valid.
    @SerialName("front_audio") val frontAudio: List<String> = emptyList(),
    @SerialName("back_audio") val backAudio: List<String> = emptyList(),
    // Whether the card's note currently carries the "marked" tag (AnkiDroid's Mark Note).
    // Additive with a safe default: the StudyMachine surfaces it as a subtle indicator and
    // toggling it via toggleMark never advances the card. Older payloads lacking it read
    // false (unmarked).
    val marked: Boolean = false,
    // For a TYPE-ANSWER card ({{type:Field}}): the expected answer, resolved from the
    // referenced note field and HTML/media-stripped (see fieldTextForCompare). Non-null
    // ONLY for type-answer cards, so a null value is the signal that the card has NO
    // type-answer affordance — normal cards leave it null and behave unchanged. Additive
    // with a safe default so older payloads/callers stay valid.
    @SerialName("type_answer_expected") val typeAnswerExpected: String? = null,
    // True when the marker was `[[type:nc:Field]]` — compare case-insensitively. Only
    // meaningful when [typeAnswerExpected] is non-null. Additive, defaults false.
    @SerialName("type_answer_ignore_accents") val typeAnswerIgnoreAccents: Boolean = false,
    // Which of the three counts this card is drawn from, so the study header can underline
    // it as AnkiDroid does. Additive with a safe default: null underlines nothing.
    val queue: StudyQueue? = null,
)

/**
 * The study queue a card comes from: which of the [Counts] it is counted in. Relearning
 * cards (lapsed reviews back in their steps) are in the learning queue, as in Anki.
 */
@Serializable
enum class StudyQueue {
    @SerialName("new") NEW,
    @SerialName("learning") LEARNING,
    @SerialName("review") REVIEW,
}

@Serializable
data class AnswerIn(
    val uuid: String,
    @SerialName("card_id") val cardId: Long,
    val rating: String,
    val states: String,
    @SerialName("ms_taken") val msTaken: Long,
    @SerialName("answered_at") val answeredAt: Long,
)

@Serializable
data class AnswerResult(
    val uuid: String,
    val status: String,
    // Set when this answer made the card a leech, saying what rslib did about it under the
    // deck's options. Additive with a safe default: null for every other answer.
    val leech: Leech? = null,
)

/**
 * What rslib did to a card that just became a leech. The leech threshold and action come from
 * the card's deck options (set in Anki desktop and synced): rslib always tags the note
 * "leech", and suspends the card too when the action is "Suspend Card".
 */
@Serializable
enum class Leech {
    /** Tagged "leech" and left in the queue (the "Tag Only" leech action). */
    @SerialName("tagged") TAGGED,

    /** Tagged "leech" and suspended (the "Suspend Card" leech action). */
    @SerialName("suspended") SUSPENDED,
}

@Serializable
data class StatusResponse(
    @SerialName("bridge_version") val bridgeVersion: String,
    @SerialName("anki_version") val ankiVersion: String,
    @SerialName("collection_open") val collectionOpen: Boolean,
    @SerialName("last_sync") val lastSync: Long? = null,
    @SerialName("needs_attention") val needsAttention: Boolean = false,
)

@Serializable
data class SyncInfo(val synced: Boolean, val detail: String)

@Serializable
data class StudyStartResponse(val counts: Counts, val sync: SyncInfo)

/**
 * A deck's studying so far today, in rslib's own figures: the ones Anki's statistics screen
 * shows under "Today" and in today's row of its True Retention table. The day starts at the
 * collection's rollover hour, as Anki's does.
 */
@Serializable
data class TodayStats(
    /** Cards answered today, every answer counted (Anki leaves out manual reschedules). */
    val answers: Int,
    /** Time spent answering them. */
    @SerialName("answer_millis") val answerMillis: Long,
    /** Answers other than Again. */
    val correct: Int,
    /**
     * True retention: answers to cards last seen a day or more before, passed or failed
     * (Again), split at Anki's 21-day line between young and mature cards.
     */
    @SerialName("young_passed") val youngPassed: Int,
    @SerialName("young_failed") val youngFailed: Int,
    @SerialName("mature_passed") val maturePassed: Int,
    @SerialName("mature_failed") val matureFailed: Int,
)
