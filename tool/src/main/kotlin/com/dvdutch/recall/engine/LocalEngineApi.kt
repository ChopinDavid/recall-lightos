package com.dvdutch.recall.engine

import anki.scheduler.BuryOrSuspendCardsRequest
import anki.scheduler.CardAnswer
import anki.scheduler.QueuedCards
import anki.scheduler.SchedulingStates
import com.dvdutch.recall.api.AnswerIn
import com.dvdutch.recall.api.AnswerResult
import com.dvdutch.recall.api.EngineApi
import com.dvdutch.recall.api.BridgeError
import com.dvdutch.recall.api.CardPayload
import com.dvdutch.recall.api.Counts
import com.dvdutch.recall.api.Deck
import com.dvdutch.recall.api.DetailsNode
import com.dvdutch.recall.api.Leech
import com.dvdutch.recall.api.OcclusionNode
import com.dvdutch.recall.api.QueueResponse
import com.dvdutch.recall.api.RenderNode
import com.dvdutch.recall.api.RowNode
import com.dvdutch.recall.api.TextNode
import com.dvdutch.recall.api.TextRun
import com.dvdutch.recall.api.StudyQueue
import com.dvdutch.recall.api.StudyStartResponse
import com.dvdutch.recall.api.SyncInfo
import com.dvdutch.recall.api.TodayStats
import com.dvdutch.recall.api.UndoResult
import com.dvdutch.recall.api.UnsupportedNode
import com.dvdutch.recall.compiler.InlineFlow
import com.dvdutch.recall.compiler.compileHtml
import com.google.protobuf.InvalidProtocolBufferException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import net.ankiweb.rsdroid.Backend
import net.ankiweb.rsdroid.exceptions.BackendInvalidInputException
import net.ankiweb.rsdroid.exceptions.BackendNotFoundException
import java.util.Base64

/**
 * On-device implementation of the decks / queue / answer surface ([EngineApi]),
 * backed directly by rslib through [EngineHolder]. It preserves the frozen
 * former-bridge contract verbatim — same method names, same DTOs, same
 * `states`-as-opaque-base64 boundary — so [com.dvdutch.recall.study.StudyMachine]
 * and the rest of the app are unchanged by the move on-device.
 *
 * Every engine touch is confined to [EngineHolder.lane] (the serial native lane) via
 * `withContext(holder.lane) { ... }`; the raw [Backend] handle is never used off-lane.
 *
 * ## Semantic reference
 * The behaviour mirrors the Anki bridge's Python routes
 * (`anki_bridge.routes.{decks,queue,answer}`) so the two engines are
 * interchangeable:
 *   - deck-tree flattening: `_flatten` (decks.py) — full `::` names, empty Default hidden;
 *   - queue payload assembly (queue.py) — render → av-tag strip → compile → states + labels;
 *   - answer application (answer.py) — parse states, build [CardAnswer], apply.
 *
 * ## Contract change vs the bridge: no UUID dedup ledger
 * The bridge keeps a per-session `answers_store` and returns `"duplicate"` for a
 * previously-seen answer uuid, because HTTP retries can resubmit an answer. Here
 * there is no network in between: [answer] runs on the serial engine lane in the
 * same process that issued the queue, in submission order, so a duplicate
 * submission cannot occur by construction. The ledger is therefore intentionally
 * NOT ported, and `"duplicate"` is never returned. The `uuid` field is still
 * carried through unchanged so results correlate 1:1 with requests.
 */
class LocalEngineApi(
    private val holder: EngineHolder,
    /**
     * The sync layer, or null when sync is unconfigured. When null, [studyStart]/
     * [studyFinish] behave exactly like the pre-sync stub (`"sync not configured"`),
     * so an unconfigured on-device session still runs against the local collection.
     */
    private val sync: SyncController? = null,
    /**
     * Directory under tool storage where [studyFinish] writes a best-effort backup
     * via `createBackup`. Null skips the backup (e.g. sync unconfigured or no storage).
     */
    private val backupFolder: String? = null,
) : EngineApi {

    private companion object {
        val LABEL_KEYS = listOf("again", "hard", "good", "easy")

        /**
         * The tag AnkiDroid (and desktop Anki) uses for a marked note. Toggling this tag
         * on the note IS "Mark Note"; a note carrying it renders with the star indicator.
         */
        const val MARK_TAG = "marked"

        /** The Image field's position in the stock Image Occlusion notetype. */
        const val STOCK_IMAGE_FIELD = 1

        /** Anki's queue number for a suspended card (rslib's `CardQueue::Suspended`). */
        const val SUSPENDED_QUEUE = -1

        /** The field tag that marks an Image Occlusion notetype's Image field. */
        val IMAGE_OCCLUSION_FIELD_IMAGE_VALUE = anki.notetypes.ImageOcclusionField.IMAGE_OCCLUSION_FIELD_IMAGE_VALUE
    }

    /**
     * Runs [block] on the engine lane for someone in the middle of studying. A sync that has the
     * engine gets [SESSION_PATIENCE_MS] to finish, not the 30 s rslib would wait for a server
     * that has stopped answering.
     */
    private suspend fun <T> inSession(block: suspend CoroutineScope.() -> T): T =
        holder.syncGate.withPatience(SESSION_PATIENCE_MS) { withContext(holder.lane, block) }

    /**
     * Flattens the due deck tree exactly like the bridge's `_flatten`: full `::`
     * names, hiding the unused Default deck (id 1 with no children and zero due
     * counts). Mirrors `anki_bridge.routes.decks`.
     */
    suspend fun decks(): List<Deck> = withContext(holder.lane) {
        val out = mutableListOf<Deck>()
        // deckTree(now) with `now` = current epoch SECONDS computes the DUE tree
        // (new/learning/review counts), matching the bridge's `col.sched.deck_due_tree()`.
        // deckTree(0) would return the bare structural tree with all counts zero.
        val nowSecs = System.currentTimeMillis() / 1000
        flatten(holder.backend().deckTree(nowSecs), prefix = "", out)
        out
    }

    private fun flatten(node: anki.decks.DeckTreeNode, prefix: String, out: MutableList<Deck>) {
        for (child in node.childrenList) {
            val fullName = if (prefix.isEmpty()) child.name else "$prefix::${child.name}"
            val isUnusedDefault = child.deckId == 1L &&
                child.childrenList.isEmpty() &&
                (child.newCount + child.learnCount + child.reviewCount) == 0
            if (!isUnusedDefault) {
                out.add(
                    Deck(
                        id = child.deckId,
                        name = fullName,
                        new = child.newCount,
                        learning = child.learnCount,
                        review = child.reviewCount,
                    ),
                )
            }
            flatten(child, fullName, out)
        }
    }

    /**
     * Builds the study queue: `getQueuedCards` then, per entry, a self-contained
     * [CardPayload] (rendered front/back nodes, opaque base64 `states`, next-due
     * labels). Mirrors `anki_bridge.routes.queue`. In a session, always from the deck it was
     * opened on ([keepSessionDeck]).
     */
    override suspend fun queue(limit: Int): QueueResponse = inSession {
        val backend = holder.backend()
        keepSessionDeck(backend)
        val queued = backend.getQueuedCards(limit, false)
        val cards = queued.cardsList.map { entry -> cardPayload(backend, entry) }
        QueueResponse(
            cards = cards,
            counts = Counts(
                new = queued.newCount,
                learning = queued.learningCount,
                review = queued.reviewCount,
            ),
            // True only when the TOP undo op is an Answer Card op — the gate for the
            // UNDO control. A non-empty undo stack is NOT sufficient: opening a deck
            // pushes a "Select Deck" config op, so `undo.isNotEmpty()` would falsely
            // report undoability before any card was answered (and would offer to undo
            // the deck selection). We compare the localized op label against rslib's
            // own `actionsAnswerCard()` translation so this stays correct in any locale
            // and is exactly the op AnkiDroid's toolbar Undo would revert here.
            undoableAnswer = isAnswerUndoable(backend),
        )
    }

    /** The deck [studyStart] opened, or null before it has. Only touched on [EngineHolder.lane]. */
    private var sessionDeck: Long? = null

    /**
     * Selects the session's deck again if it no longer is. rslib queues the cards of the selected
     * deck, and that selection is part of the collection, so it syncs: one in the middle of a
     * session (on pause, or the hourly job) can bring the deck last used on another device, and
     * the session would carry on in that one. Changes nothing while the deck is still selected.
     * MUST be called on [EngineHolder.lane].
     */
    private fun keepSessionDeck(backend: Backend) {
        sessionDeck?.let(backend::setCurrentDeck)
    }

    /**
     * Whether rslib's top undo op is an Answer Card op (vs. a "Select Deck" config op
     * or an empty stack). Compares the localized undo label to [Backend]'s own
     * `actionsAnswerCard()` translation, so it is locale-correct and matches the exact
     * op the toolbar Undo would revert. MUST be called on [EngineHolder.lane].
     */
    private fun isAnswerUndoable(backend: Backend): Boolean =
        backend.getUndoStatus().undo == backend.tr.actionsAnswerCard()

    /** MUST be called on [EngineHolder.lane]. */
    private fun cardPayload(backend: Backend, entry: QueuedCards.QueuedCard): CardPayload {
        val card = entry.card
        occlusionPayload(backend, entry)?.let { return it }
        val rendered = backend.renderExistingCard(card.id, false, true)
        val css = rendered.css
        // The note's real tags, threaded into the compiler so a `{{Tags}}` value
        // that is a hierarchical tag (`a::b::c`) renders as its leaf (`c`) — the
        // prettify-tags `<script>` behaviour we can't run. Exact-match only.
        val noteTags = backend.getNote(card.noteId).tagsList
        // Assemble the question HTML first: rslib leaves the answer's {{FrontSide}}
        // replacement node empty, so we must inject the rendered front into the back
        // (mirrors TemplateManager.applyCustomFilters(anodes, frontSide = qout.text)).
        // Without this the whole front line vanishes from the revealed answer.
        val frontHtml = assembleCardSide(rendered.questionNodesList)
        // Detect the type-answer marker on the QUESTION side (rslib emits a literal
        // [[type:Field]] there). If present, resolve the expected answer from the
        // referenced note field, HTML/media-stripped; the marker itself is stripped from
        // both sides by compileSide so it never renders as garbage text. Normal cards have
        // no marker, so typeAnswer stays null and the card behaves exactly as before.
        val typeAnswer = TypeAnswerMarker.find(frontHtml)
        val front = compileSide(backend, frontHtml, "front", css, isQuestion = true, tags = noteTags)
        val backHtml = assembleCardSide(rendered.answerNodesList, frontSide = frontHtml)
        val back = compileSide(backend, backHtml, "back", css, isQuestion = false, tags = noteTags)
        val labels = backend.describeNextStates(entry.states)
        return CardPayload(
            cardId = card.id,
            noteId = card.noteId,
            front = front.nodes,
            back = back.nodes,
            states = Base64.getEncoder().encodeToString(entry.states.toByteArray()),
            nextDueLabels = LABEL_KEYS.zip(labels).toMap(),
            frontAudio = front.audio,
            backAudio = back.audio,
            marked = isMarked(backend, card.noteId),
            typeAnswerExpected = typeAnswer?.let {
                expectedAnswer(backend, card.noteId, it.field, it.cloze, card.templateIdx)
            },
            typeAnswerIgnoreAccents = typeAnswer?.ignoreAccents ?: false,
            queue = studyQueueOf(entry.queue),
        )
    }

    /**
     * Resolves the expected type-answer for the current card.
     *
     * For a plain/`nc:` marker it is the referenced note [field]'s stored HTML, reduced to
     * plain comparison text via [fieldTextForCompare] (tags removed, entities decoded, media
     * dropped, whitespace trimmed).
     *
     * For a `[[type:cloze:Field]]` marker ([isCloze] true) the expected answer is instead the
     * CURRENT card's cloze deletion text(s) for its ordinal — NOT the whole field. rslib's
     * `extractClozeForTyping(fieldHtml, ordinal)` returns exactly that (desktop's `type:cloze`
     * behaviour): every deletion of the current ordinal, joined with `", "` when there is more
     * than one (verified empirically against pylib 25.09's `extract_cloze_for_typing`, e.g.
     * `{{c1::France}} … {{c1::Paris}}` → `"France, Paris"`). The scheduler card's
     * [cardOrd] is 0-based (c1 → 0), while `extractClozeForTyping` takes the 1-based cloze
     * number, so we pass `cardOrd + 1`.
     *
     * Returns null if the field is not on the note (or, for cloze, the extraction is empty),
     * so a broken `{{type:Missing}}` degrades to "no expected answer" rather than crashing the
     * queue. MUST be called on [EngineHolder.lane].
     */
    private fun expectedAnswer(
        backend: Backend,
        noteId: Long,
        field: String,
        isCloze: Boolean,
        cardOrd: Int,
    ): String? {
        val note = backend.getNote(noteId)
        val notetype = backend.getNotetype(note.notetypeId)
        val idx = notetype.fieldsList.indexOfFirst { it.name == field }
        if (idx < 0 || idx >= note.fieldsList.size) return null
        val fieldHtml = note.getFields(idx)
        if (isCloze) {
            // rslib takes the 1-based cloze number; the card ordinal is 0-based.
            val extracted = backend.extractClozeForTyping(fieldHtml, cardOrd + 1)
            return fieldTextForCompare(extracted).ifEmpty { null }
        }
        return fieldTextForCompare(fieldHtml)
    }

    /**
     * Whether [noteId]'s note carries the [MARK_TAG] "marked" tag — i.e. AnkiDroid's Mark
     * Note state. Reads the note's structured tag list (never a string search), so it stays
     * correct regardless of tag order/spacing. MUST be called on [EngineHolder.lane].
     */
    private fun isMarked(backend: Backend, noteId: Long): Boolean =
        backend.getNote(noteId).tagsList.any { it == MARK_TAG }

    /**
     * If [entry]'s card belongs to an Image Occlusion notetype, builds its self-contained
     * [CardPayload] natively from rslib's structured `getImageOcclusionNote` and returns it;
     * otherwise returns null so the caller falls through to the normal HTML→node path.
     *
     * This deliberately BYPASSES [compileHtml]: the occlusion template is canvas + JS we
     * cannot execute (the source of the current `▢ [canvas]` + "No cloze found" breakage),
     * but every fact we need — mask geometry in natural pixels, the tested ordinal, the
     * hide mode, header/back-extra, and the image bytes — is available structured.
     *
     * Detection is by `Notetype.config.originalStockKind == ORIGINAL_STOCK_KIND_IMAGE_OCCLUSION`
     * (locale-independent, unlike the notetype name; the IO notetype's *kind* is KIND_CLOZE,
     * so only originalStockKind distinguishes it). MUST be called on [EngineHolder.lane].
     */
    private fun occlusionPayload(backend: Backend, entry: QueuedCards.QueuedCard): CardPayload? {
        val card = entry.card
        // The scheduler Card proto carries no notetype id, so resolve it via the note.
        val note = backend.getNote(card.noteId)
        val notetype = backend.getNotetype(note.notetypeId)
        if (notetype.config.originalStockKind !=
            anki.notetypes.StockNotetype.OriginalStockKind.ORIGINAL_STOCK_KIND_IMAGE_OCCLUSION
        ) {
            return null
        }
        val resp = backend.getImageOcclusionNote(card.noteId)
        // A backend-side error (e.g. malformed field) → fall back to the generic path
        // rather than crash the whole queue on one bad note.
        if (resp.hasError() || !resp.hasNote()) return null
        val occNote = resp.note

        val parsed = ParsedOcclusion(
            occludeInactive = occNote.occludeInactive,
            occlusions = occNote.occlusionsList.map { occ ->
                RawOcclusion(
                    ordinal = occ.ordinal,
                    shapes = occ.shapesList.map { sh ->
                        RawShape(sh.shape, sh.propertiesList.associate { it.name to it.value })
                    },
                )
            },
        )
        // card.templateIdx is the 0-based card ordinal; the tested occlusion is 1-based.
        val tested = card.templateIdx + 1
        val dims = imageDims(occNote.imageData.toByteArray()) ?: ImageDims(0, 0)
        // rslib names the image (and reads its bytes) only once the file is on the phone.
        // While media is still downloading, take the name from the note's Image field —
        // found by its tag, as rslib finds it, else the stock position — so the card can
        // show the image as soon as it arrives; its size, and any fractional masks, are
        // then settled from the file (withNaturalSize).
        val imageField = notetype.fieldsList.indexOfFirst {
            it.config.hasTag() && it.config.tag == IMAGE_OCCLUSION_FIELD_IMAGE_VALUE
        }.takeIf { it >= 0 } ?: STOCK_IMAGE_FIELD
        val image = occNote.imageFileName.ifEmpty {
            note.fieldsList.getOrNull(imageField)?.let(::occlusionImageSrc).orEmpty()
        }
        val sized = dims.width > 0 && dims.height > 0

        fun sideNode(isBack: Boolean) = OcclusionNode(
            image = image,
            naturalW = dims.width,
            naturalH = dims.height,
            shapes = resolveShapes(parsed, tested, isBack, dims.width, dims.height),
            side = if (isBack) "back" else "front",
            fractional = !sized && isFractional(parsed),
        )

        // Header (both sides) and Back Extra (back only) are card HTML like any other
        // field — bold, line breaks, lists, images — so they compile through the same
        // path as a normal side rather than showing their tags as text.
        val css = notetype.config.css
        val header = compileField(occNote.header, "front", css)
        val backExtra = compileField(occNote.backExtra, "back", css)
        val front = buildList {
            addAll(header)
            add(sideNode(isBack = false))
        }
        val back = buildList {
            addAll(header)
            add(sideNode(isBack = true))
            addAll(backExtra)
        }
        val labels = backend.describeNextStates(entry.states)
        return CardPayload(
            cardId = card.id,
            noteId = card.noteId,
            front = front,
            back = back,
            states = Base64.getEncoder().encodeToString(entry.states.toByteArray()),
            nextDueLabels = LABEL_KEYS.zip(labels).toMap(),
            frontAudio = emptyList(),
            backAudio = emptyList(),
            // The note was already fetched above for notetype detection; reuse its tags.
            marked = note.tagsList.any { it == MARK_TAG },
            queue = studyQueueOf(entry.queue),
        )
    }

    /** A field's HTML laid out as nodes; empty for a blank field. */
    private fun compileField(html: String, side: String, css: String): List<RenderNode> =
        if (html.isBlank()) emptyList() else InlineFlow.apply(compileHtml(html, side, css))

    /** One compiled card side: its render nodes plus the ordered audio filenames. */
    private data class CompiledSide(val nodes: List<RenderNode>, val audio: List<String>)

    /**
     * Compiles one card side to render nodes AND extracts its ordered `[sound:]`
     * media filenames. Mirrors the bridge's `anki_bridge.rendering.compile_side` for
     * the text path, extended with the filename list for on-device playback.
     *
     * Two backend calls, by design, because they serve different needs:
     *   - `stripAvTags(html)` produces the MARKER-FREE text to compile. This is the
     *     direct analogue of pylib's `strip_av_refs`: `[sound:x]` references must
     *     never reach the phone as literal text.
     *   - `extractAvTags(html, isQuestion).avTagsList` yields the ordered filenames
     *     ([soundFilenames]) that populate `front_audio`/`back_audio`.
     *
     * Inline per-sound replay (AnkiDroid parity): rather than `stripAvTags` (which
     * removes every `[sound:x]` reference and loses its position), we compile the
     * `extractAvTags(...).text` — which rewrites each reference IN PLACE into an
     * `[anki:play:q|a:N]` marker at its authored spot. [compileHtml] turns each marker
     * into an inline audio run (a [com.dvdutch.recall.api.TextRun] carrying track index
     * N) so the UI can draw a tappable speaker glyph AT that position and play exactly
     * that track. The marker text never leaks: the compiler consumes it.
     *
     * `.avTagsList` still yields the ordered filenames ([soundFilenames]) that populate
     * `front_audio`/`back_audio` — the index → filename map a track N resolves through.
     * Both are backend calls and MUST run on [EngineHolder.lane].
     *
     * Aggregate fallback: an `unsupported/audio` node (the old bottom "REPLAY AUDIO"
     * signal) is appended ONLY when some av tag did NOT land an inline position —
     * defensive, since with `.text` every marker is inline. When every tag is positioned
     * inline (the norm) no aggregate node is emitted, so StudyScreen drops the bottom row.
     */
    private fun compileSide(
        backend: Backend,
        html: String,
        side: String,
        css: String,
        isQuestion: Boolean,
        tags: List<String> = emptyList(),
    ): CompiledSide {
        // Strip any [[type:Field]] marker BEFORE compiling so it never renders as garbage
        // text (the expected answer is resolved separately in cardPayload). Marker-free
        // HTML is unaffected. This is engine-level pre-processing; the parity compiler is
        // untouched. Cloze type markers ([[type:cloze:Field]]) are stripped the same way —
        // v1 offers no cloze type-answer affordance (documented out of scope).
        val markerFree = TypeAnswerMarker.strip(html)
        val audio = soundFilenames(backend.extractAvTags(markerFree, isQuestion).avTagsList)
        // Compile the MARKER-BEARING text (positions each [anki:play] inline), not the
        // stripped text — so the speaker glyphs land at their template spots.
        val markerText = backend.extractAvTags(markerFree, isQuestion).text
        // InlineFlow lays the parity-governed nodes out as lines: inline clozes rejoin
        // their sentence, and whitespace is trimmed the way a browser would.
        val nodes = InlineFlow.apply(compileHtml(markerText, side, css, tags)).toMutableList()
        // Which track indices actually got an inline home — recursively, since an audio run
        // can live inside a RowNode cell (the RC5000 header flex-row places the word audio
        // there). Scanning only the top level would miss those and wrongly flag them positionless.
        val positioned = positionedAudioTracks(nodes)
        // Defensive: if any av tag is positionless, keep the aggregate bottom row for the side.
        if (audio.indices.any { it !in positioned }) {
            nodes.add(UnsupportedNode("audio"))
        }
        return CompiledSide(nodes, audio)
    }

    /**
     * The set of audio track indices that got an INLINE position anywhere in [nodes] —
     * descending into [RowNode] cells so a marker placed inside the header flex-row (as
     * RC5000's word audio is) counts as positioned. Used to decide whether the defensive
     * aggregate "REPLAY AUDIO" row is still needed (only when some track is positionless).
     */
    private fun positionedAudioTracks(nodes: List<RenderNode>): Set<Int> {
        val out = mutableSetOf<Int>()
        fun visit(list: List<RenderNode>) {
            for (n in list) when (n) {
                is TextNode -> n.runs.forEach { it.audioTrack?.let(out::add) }
                is RowNode -> n.cells.forEach { visit(it.nodes) }
                is DetailsNode -> {
                    n.summary?.forEach { it.audioTrack?.let(out::add) }
                    visit(n.body)
                }
                else -> {}
            }
        }
        visit(nodes)
        return out
    }

    /**
     * Applies a batch of answers in order, returning one [AnswerResult] per input.
     * Mirrors `anki_bridge.routes.answer._apply_one` minus the uuid dedup ledger
     * (see the class contract note):
     *   - undecodable `states`  → `stale` (can never be applied safely);
     *   - card not found        → `gone` ([BackendNotFoundException]);
     *   - state mismatch        → `stale` ([BackendInvalidInputException] — rslib's
     *     "card was modified" error), unless only time has passed ([freshStates]);
     *   - otherwise             → `applied`, with [AnswerResult.leech] set when the answer
     *     made the card a leech (see [applyOne]).
     * An unexpected engine failure halts the batch: this item gets `"error"` and
     * items after it get no result entry (the caller retries them).
     */
    override suspend fun answer(answers: List<AnswerIn>): List<AnswerResult> =
        inSession {
            val backend = holder.backend()
            val results = mutableListOf<AnswerResult>()
            for (ans in answers) {
                val result = try {
                    applyOne(backend, ans)
                } catch (t: Throwable) {
                    results.add(AnswerResult(ans.uuid, "error"))
                    break
                }
                results.add(result)
            }
            results
        }

    /**
     * Reverts the last ANSWER via rslib's OWN undo (`Backend.undo()` — the same op
     * AnkiDroid's toolbar Undo drives), NEVER a local reconstruction: rslib pops its
     * own undo stack, un-answers the card, and restores the due counts.
     *
     * This is a REVIEW-ONLY undo: it pops the stack only when the top op is an Answer
     * Card op (see [isAnswerUndoable]). Anything else — an empty stack, or a lingering
     * "Select Deck" config op from opening the session — is a safe no-op yielding
     * [UndoResult]`(undone = false)`, so undo can never revert the deck selection or
     * any non-answer op. After a successful undo we re-check [isAnswerUndoable] to
     * report whether a FURTHER answer remains undoable, so the caller can keep
     * offering multi-step undo (or hide the control once the answers are exhausted).
     */
    override suspend fun undo(): UndoResult = inSession {
        val backend = holder.backend()
        // Guard at the engine boundary: only an answer is undoable here. If the top op
        // is not an Answer Card op, do NOT pop the stack — a no-op, not a deck-undo.
        if (!isAnswerUndoable(backend)) {
            return@inSession UndoResult(undone = false, undoableAnswer = false)
        }
        try {
            backend.undo()
        } catch (_: net.ankiweb.rsdroid.BackendException.BackendUndoEmptyException) {
            // Defensive: the stack emptied between the check and the call.
            return@inSession UndoResult(undone = false, undoableAnswer = false)
        }
        UndoResult(undone = true, undoableAnswer = isAnswerUndoable(backend))
    }

    /**
     * Buries [cardId] via rslib's `buryOrSuspendCards` in BURY_USER mode (the exact op
     * AnkiDroid's Bury Card drives) — the card leaves the queue until tomorrow and the
     * change is recorded for sync. Confined to [EngineHolder.lane]. The empty noteIds list
     * is deliberate: we bury the single card, not the whole note.
     */
    override suspend fun buryCard(cardId: Long): Unit = inSession {
        holder.backend().buryOrSuspendCards(
            listOf(cardId),
            emptyList(),
            BuryOrSuspendCardsRequest.Mode.BURY_USER,
        )
    }

    /**
     * Suspends [cardId] via rslib's `buryOrSuspendCards` in SUSPEND mode (the exact op
     * AnkiDroid's Suspend Card drives) — the card leaves the queue until it is unsuspended
     * (on desktop) and the change is recorded for sync. Confined to [EngineHolder.lane].
     */
    override suspend fun suspendCard(cardId: Long): Unit = inSession {
        holder.backend().buryOrSuspendCards(
            listOf(cardId),
            emptyList(),
            BuryOrSuspendCardsRequest.Mode.SUSPEND,
        )
    }

    /**
     * Toggles the [MARK_TAG] "marked" tag on [noteId]'s note (the exact op AnkiDroid's Mark
     * Note drives) and returns whether the note is NOW marked. Reads the current tags via
     * `getNote`, then `removeNoteTags`/`addNoteTags` for the single note; the change is
     * recorded for sync. Confined to [EngineHolder.lane].
     */
    override suspend fun toggleMark(noteId: Long): Boolean = inSession {
        val backend = holder.backend()
        val wasMarked = isMarked(backend, noteId)
        if (wasMarked) {
            backend.removeNoteTags(listOf(noteId), MARK_TAG)
        } else {
            backend.addNoteTags(listOf(noteId), MARK_TAG)
        }
        !wasMarked
    }

    /**
     * Computes the type-answer grading diff via rslib's own `compareAnswer` (never a local
     * diff), exactly as Anki desktop does: case-sensitive, and the third `combining` arg is
     * true (accents and other combining marks count) except for an `[[type:nc:Field]]`
     * marker ([ignoreAccents] true), where "nc" means "no combining" — so "cafe" matches
     * "café". Confined to [EngineHolder.lane].
     */
    override suspend fun compareTypedAnswer(
        expected: String,
        provided: String,
        ignoreAccents: Boolean,
    ): String = inSession {
        holder.backend().compareAnswer(expected, provided, !ignoreAccents)
    }

    /**
     * Applies one answer; MUST be called on [EngineHolder.lane].
     *
     * Leeches need nothing of ours: the states rslib issued already carry the deck options'
     * leech threshold, and answering with a leeching state makes rslib tag the note "leech"
     * and, when the deck's leech action is "Suspend Card", suspend the card, exactly as on
     * desktop and AnkiDroid. Like AnkiDroid, we only ask rslib whether an Again answer
     * leeches ([Backend.stateIsLeech]) so the study screen can say so, and read the card back
     * afterwards to tell a suspended leech from a tagged one. Neither question can hold up
     * or fail the answer itself.
     *
     * rslib also turns down an answer for reasons that have nothing to do with the card having
     * changed: the day rolled over while it was showing (its states count the days since the
     * last review), or the queue was rebuilt in another order, by a sync, and the card is no
     * longer at its head. The grade still stands, so it is given again with the states as they
     * are now ([freshStates]); having failed, rslib has dropped its queue and takes an answer
     * for any card until it builds the next one.
     */
    private fun applyOne(backend: Backend, ans: AnswerIn): AnswerResult {
        val states = try {
            SchedulingStates.parseFrom(Base64.getDecoder().decode(ans.states))
        } catch (_: IllegalArgumentException) {
            return AnswerResult(ans.uuid, "stale") // undecodable base64
        } catch (_: InvalidProtocolBufferException) {
            // decodable base64 but not a valid SchedulingStates proto
            return AnswerResult(ans.uuid, "stale")
        }
        if (ans.rating !in RATINGS) return AnswerResult(ans.uuid, "stale")
        try {
            return AnswerResult(ans.uuid, "applied", answerWith(backend, ans, states))
        } catch (_: BackendNotFoundException) {
            return AnswerResult(ans.uuid, "gone")
        } catch (_: BackendInvalidInputException) {
            // Turned down with these states; see whether they are only out of date.
        }
        return try {
            val fresh = freshStates(backend, ans.cardId, states)
                ?: return AnswerResult(ans.uuid, "stale")
            AnswerResult(ans.uuid, "applied", answerWith(backend, ans, fresh))
        } catch (_: BackendNotFoundException) {
            AnswerResult(ans.uuid, "gone")
        } catch (_: BackendInvalidInputException) {
            AnswerResult(ans.uuid, "stale")
        }
    }

    /**
     * Gives rslib [ans]'s rating with [states], and returns what became of the card if that
     * made it a leech. Throws whatever rslib does if it turns the answer down.
     * MUST be called on [EngineHolder.lane].
     */
    private fun answerWith(backend: Backend, ans: AnswerIn, states: SchedulingStates): Leech? {
        val newState = when (ans.rating) {
            "again" -> states.again
            "hard" -> states.hard
            "good" -> states.good
            else -> states.easy
        }
        val proto = CardAnswer.newBuilder()
            .setCardId(ans.cardId)
            .setCurrentState(states.current)
            .setNewState(newState)
            .setRating(ratingOf(ans.rating))
            .setAnsweredAtMillis(ans.answeredAt)
            .setMillisecondsTaken(minOf(ans.msTaken, maxAnswerMs(backend, ans.cardId)).toInt())
            .build()
        val leeches = ans.rating == "again" &&
            runCatching { backend.stateIsLeech(newState) }.getOrDefault(false)
        backend.answerCard(proto)
        return if (leeches) runCatching { leechOutcome(backend, ans.cardId) }.getOrNull() else null
    }

    /**
     * [cardId]'s states as rslib gives them now, if the card is otherwise just as it was when
     * [issued] was ([onlyTimePassed]). Null if anything else about it changed (reviewed or
     * rescheduled on desktop, say), when an answer to the card as it was must not be applied
     * to the card as it is. MUST be called on [EngineHolder.lane].
     */
    private fun freshStates(backend: Backend, cardId: Long, issued: SchedulingStates): SchedulingStates? {
        val fresh = backend.getSchedulingStates(cardId)
        return fresh.takeIf { onlyTimePassed(issued.current, it.current) }
    }

    /**
     * What rslib did to [cardId] after an answer that leeched it: suspended it (the deck's
     * leech action is "Suspend Card") or only tagged its note. MUST be called on [EngineHolder.lane].
     */
    private fun leechOutcome(backend: Backend, cardId: Long): Leech =
        if (backend.getCard(cardId).queue == SUSPENDED_QUEUE) Leech.SUSPENDED else Leech.TAGGED

    /**
     * The longest answer time the review log records for [cardId]: its deck options'
     * "maximum answer seconds" (`cap_answer_time_to_secs`), exactly as Anki caps it, so a
     * card left open doesn't log a huge time. A card in a filtered deck uses its home
     * deck's options. Falls back to Anki's default of 60 s if anything can't be read.
     */
    private fun maxAnswerMs(backend: Backend, cardId: Long): Long = try {
        val card = backend.getCard(cardId)
        val deckId = if (card.originalDeckId != 0L) card.originalDeckId else card.deckId
        val configId = backend.getDeck(deckId).normal.configId
        val secs = backend.getDeckConfig(configId).config.capAnswerTimeToSecs
        (if (secs > 0) secs else DEFAULT_MAX_ANSWER_SECS) * 1000L
    } catch (_: Exception) {
        DEFAULT_MAX_ANSWER_SECS * 1000L
    }

    private fun ratingOf(rating: String): CardAnswer.Rating = when (rating) {
        "again" -> CardAnswer.Rating.AGAIN
        "hard" -> CardAnswer.Rating.HARD
        "good" -> CardAnswer.Rating.GOOD
        "easy" -> CardAnswer.Rating.EASY
        else -> CardAnswer.Rating.AGAIN
    }

    /**
     * Opens a study session: sync the collection up front (bringing down any reviews
     * done elsewhere), select the deck, and report its due counts. Mirrors the bridge's
     * `/v1/study/start` (`anki_bridge.routes.study.study_start`):
     *   - gate on [SyncController.needsAttention] FIRST — a latched FULL_* requirement
     *     must block study until it is resolved out-of-band. The bridge raises HTTP 503
     *     `needs_attention`; here we throw [BridgeError.NeedsAttention], which
     *     [com.dvdutch.recall.study.StudyMachine] already maps as a transport failure
     *     (it catches [BridgeError] from `studyStart`), keeping the frozen contract;
     *   - then [SyncController.sync] (non-fatal: studying proceeds even if it fails);
     *   - gate AGAIN — the sync itself may have just latched needsAttention on a FULL_*;
     *   - then `setCurrentDeck` + counts, carrying the sync outcome in the response.
     *
     * The sync gets [OPEN_PATIENCE_MS], along with any that is still running from before. Past
     * that the session starts on the collection as it is, and a later sync catches up.
     *
     * With no [sync] configured this degrades to the original stub behaviour: select the
     * deck, report counts, `"sync not configured"`.
     */
    override suspend fun studyStart(deckId: Long): StudyStartResponse = holder.syncGate.withPatience(OPEN_PATIENCE_MS) {
        val controller = sync
        val syncInfo = if (controller == null) {
            SyncInfo(synced = false, detail = "sync not configured")
        } else {
            if (controller.needsAttention.value) throw BridgeError.NeedsAttention
            val info = controller.sync(media = true)
            if (controller.needsAttention.value) throw BridgeError.NeedsAttention
            info
        }
        withContext(holder.lane) {
            val backend = holder.backend()
            backend.setCurrentDeck(deckId)
            sessionDeck = deckId
            val queued = backend.getQueuedCards(1, false)
            StudyStartResponse(
                counts = Counts(
                    new = queued.newCount,
                    learning = queued.learningCount,
                    review = queued.reviewCount,
                ),
                sync = syncInfo,
            )
        }
    }

    /**
     * Closes a study session: sync the reviews just performed up to the server, then
     * take a best-effort local backup. Mirrors the bridge's `/v1/study/finish`
     * (`anki_bridge.routes.study.study_finish`) plus an on-device backup step.
     *
     * The backup is best-effort and never fails the finish: `createBackup(folder, force
     * = false, waitForCompletion = false)` — arg meanings VERIFIED against AnkiDroid
     * libanki `Collection.createBackup` / rsdroid `Backend.createBackup(String, boolean,
     * boolean)`: `force=false` respects the user's minimum-interval so we do not spam
     * backups on every finish, and `waitForCompletion=false` returns immediately (the
     * backup runs on a backend thread) so closing the session is not blocked on disk I/O.
     * A null [backupFolder] (or no [sync]) skips the backup entirely.
     *
     * With no [sync] configured this returns the original `"sync not configured"` stub.
     */
    override suspend fun studyFinish(): SyncInfo {
        val controller = sync ?: return SyncInfo(synced = false, detail = "sync not configured")
        val info = controller.sync(media = true)
        val folder = backupFolder
        if (folder != null) {
            withContext(holder.lane) {
                try {
                    holder.backend().createBackup(folder, false, false)
                } catch (_: Throwable) {
                    // Backups are best-effort: a failure here must never fail the finish.
                }
            }
        }
        return info
    }

    /**
     * Today's studying in the current deck (the one [studyStart] selected) and its subdecks,
     * read from rslib's own statistics (`graphs`) rather than counted here: the numbers Anki's
     * statistics screen shows under "Today" and in today's row of its True Retention table,
     * day rollover included. `days = 1` loads just the last two days of the review log, all
     * today's figures need, so it stays quick however long the collection's history is.
     */
    override suspend fun todayStats(): TodayStats = inSession {
        val graphs = holder.backend().graphs("deck:current", 1)
        val today = graphs.today
        val retention = graphs.trueRetention.today
        TodayStats(
            answers = today.answerCount,
            answerMillis = today.answerMillis.toLong(),
            correct = today.correctCount,
            youngPassed = retention.youngPassed,
            youngFailed = retention.youngFailed,
            maturePassed = retention.maturePassed,
            matureFailed = retention.matureFailed,
        )
    }
}

/** The ratings [AnswerIn.rating] can carry. */
private val RATINGS = setOf("again", "hard", "good", "easy")

/** Anki's default "maximum answer seconds" deck option. */
private const val DEFAULT_MAX_ANSWER_SECS = 60

/**
 * The [StudyQueue] rslib drew a queued card from. rslib keeps relearning cards in its
 * learning queue, so they count, and are underlined, as learning, as in AnkiDroid.
 */
internal fun studyQueueOf(queue: QueuedCards.Queue): StudyQueue? = when (queue) {
    QueuedCards.Queue.NEW -> StudyQueue.NEW
    QueuedCards.Queue.LEARNING -> StudyQueue.LEARNING
    QueuedCards.Queue.REVIEW -> StudyQueue.REVIEW
    else -> null
}
