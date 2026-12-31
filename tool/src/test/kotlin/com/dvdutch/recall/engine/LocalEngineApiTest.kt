package com.dvdutch.recall.engine

import anki.notes.Note
import anki.sync.FullUploadOrDownloadRequest
import anki.sync.SyncLoginRequest
import com.dvdutch.recall.api.AnswerIn
import com.dvdutch.recall.api.AnswerResult
import com.dvdutch.recall.api.CardPayload
import com.dvdutch.recall.api.Leech
import com.dvdutch.recall.api.OcclusionNode
import com.dvdutch.recall.api.OcclusionShapeState
import com.dvdutch.recall.api.RenderNode
import com.dvdutch.recall.api.ShapeState
import com.dvdutch.recall.api.StudyQueue
import com.dvdutch.recall.api.TextNode
import com.dvdutch.recall.api.TextRun
import com.dvdutch.recall.api.UnsupportedNode
import com.dvdutch.recall.ui.activeSideAudio
import com.dvdutch.recall.ui.replayableAudio
import com.dvdutch.recall.ui.sideNeedsAggregateReplay
import com.dvdutch.recall.ui.trackFilenames
import com.google.protobuf.ByteString
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.withContext
import net.ankiweb.rsdroid.Backend
import net.ankiweb.rsdroid.BackendFactory
import net.ankiweb.rsdroid.testing.RustBackendLoader
import java.nio.file.Files
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFalse

/**
 * Real-backend JVM tests for [LocalEngineApi] — no mocks, a temp collection per test,
 * driven through the shared [EngineHolder] singleton exactly as on-device code does.
 * See [EngineSmokeTest] for the native-load seam pattern this reuses.
 */
class LocalEngineApiTest {

    private lateinit var tmpDir: java.nio.file.Path
    private lateinit var api: LocalEngineApi

    /**
     * A throwaway sync server for the live sync cases, spun up lazily via [requireServer]
     * (which SKIPs when no server is available). NEVER the dev hub on :18080.
     */
    private var syncServer: ThrowawaySyncServer? = null
    private fun requireServer(): ThrowawaySyncServer =
        syncServer ?: ThrowawaySyncServer.start().also { syncServer = it }

    @BeforeTest
    fun setUp() {
        EngineHolder.nativeLoader = { RustBackendLoader.ensureSetup() }
        tmpDir = Files.createTempDirectory("recall-local-engine")
        val colPath = tmpDir.resolve("collection.anki2").toString()
        runBlocking { withContext(EngineHolder.lane) { EngineHolder.openCollection(colPath) } }
        api = LocalEngineApi(EngineHolder)
    }

    @AfterTest
    fun tearDown() {
        runBlocking { withContext(EngineHolder.lane) { EngineHolder.closeCollection() } }
        tmpDir.toFile().deleteRecursively()
        syncServer?.close()
    }

    /** On-lane access to the raw backend for test fixture seeding only. */
    private fun <T> onEngine(block: (Backend) -> T): T =
        runBlocking { withContext(EngineHolder.lane) { block(EngineHolder.backend()) } }

    /** Creates the named deck if absent (parents auto-created); returns its id. */
    private fun deckIdCreating(backend: Backend, name: String): Long {
        // getDeckIdByName throws NotFound (not 0) when the deck is absent.
        val existing = try {
            backend.getDeckIdByName(name)
        } catch (_: net.ankiweb.rsdroid.exceptions.BackendNotFoundException) {
            0L
        }
        if (existing != 0L) return existing
        val deck = backend.newDeck().toBuilder().setName(name).build()
        return backend.addDeck(deck).id
    }

    /** Selects [deckId] as the current deck (the queue is scoped to it). */
    private fun selectDeck(deckId: Long) = onEngine { it.setCurrentDeck(deckId) }

    /** Adds a Basic note (front/back) into a named deck; returns the deck id. */
    private fun seedNote(deckName: String, front: String, back: String): Long {
        return onEngine { backend ->
            // The stock "Basic" notetype is present in every fresh rslib collection.
            val ntid = backend.getNotetypeIdByName("Basic")
            require(ntid != 0L) { "fresh collection is missing the stock Basic notetype" }
            val deckId = deckIdCreating(backend, deckName)
            val n = Note.newBuilder()
                .setNotetypeId(ntid)
                .addFields(front)
                .addFields(back)
                .build()
            backend.addNote(n, deckId)
            deckId
        }
    }

    /**
     * Seeds a 3-shape (rect+ellipse+polygon) Image Occlusion note into [deckName] and
     * returns the deck id. Creates the stock IO notetype, writes a real 640×480 PNG to a
     * temp path, and calls the backend's `addImageOcclusionNote` with the verified grammar.
     */
    private fun seedOcclusionNote(
        deckName: String,
        occludeInactive: Boolean,
        fractional: Boolean = false,
        image: Pair<String, ByteArray> = "occ.png" to MINIMAL_PNG,
    ): Long {
        return onEngine { backend ->
            backend.addImageOcclusionNotetype()
            val ioId = backend.getNotetypeNames().first { nn ->
                backend.getNotetype(nn.id).config.originalStockKind ==
                    anki.notetypes.StockNotetype.OriginalStockKind.ORIGINAL_STOCK_KIND_IMAGE_OCCLUSION
            }.id
            val deckId = deckIdCreating(backend, deckName)
            backend.setCurrentDeck(deckId)
            val png = tmpDir.resolve(image.first)
            Files.write(png, image.second)
            val oi = if (occludeInactive) ":oi=1" else ""
            val occlusions = if (fractional) {
                // The Image Occlusion Enhanced style: coordinates as fractions of the image.
                "{{c1::image-occlusion:rect:left=.25:top=.5:width=.5:height=.25$oi}}"
            } else {
                "{{c1::image-occlusion:rect:left=10:top=20:width=100:height=80$oi}}" +
                    "{{c2::image-occlusion:ellipse:left=200:top=50:width=60:height=40:rx=30:ry=20$oi}}" +
                    "{{c3::image-occlusion:polygon:points=10,10 60,10 35,50$oi}}"
            }
            backend.addImageOcclusionNote(
                // Header and Back Extra are card HTML, like any field.
                png.toString(), occlusions, "<b>Cerebellum</b>", "Coordinates <i>motor</i><br>control", emptyList(), ioId,
            )
            deckId
        }
    }

    @Test
    fun `queue emits a native OcclusionNode for an Image Occlusion card not a canvas`() {
        // card ord 0 tests occlusion ordinal 1 (the rect). Hide-all mode.
        selectDeck(seedOcclusionNote("Anatomy", occludeInactive = true))
        val q = runBlocking { api.queue(20) }
        // Cards come back in ordinal order; ord 0 is the rect card.
        val card = q.cards.first()

        // The front must carry a real OcclusionNode, NOT the broken canvas/unsupported path.
        val occ = card.front.filterIsInstance<OcclusionNode>().single()
        assertTrue(
            card.front.none { it is UnsupportedNode && it.kind == "canvas" },
            "occlusion card must not fall through to a canvas unsupported node: ${card.front}",
        )
        assertEquals("occ.png", occ.image)
        assertEquals(640, occ.naturalW, "natural width decoded from image bytes")
        assertEquals(480, occ.naturalH, "natural height decoded from image bytes")
        assertEquals("front", occ.side)
        assertEquals(3, occ.shapes.size)

        // The tested shape (ordinal 1 = rect) is MASKED_TESTED on the front — the asked
        // region, drawn distinct from the other (inactive) hide-all masks.
        val rect = occ.shapes.filterIsInstance<OcclusionShapeState.Rect>().single()
        assertEquals(ShapeState.MASKED_TESTED, rect.state)
        // Hide-all: the inactive ellipse/polygon are plainly MASKED on the front.
        assertTrue(
            occ.shapes.filter { it !is OcclusionShapeState.Rect }.all { it.state == ShapeState.MASKED },
            "hide-all front inactive masks plain MASKED: ${occ.shapes}",
        )

        // Header is a text node, present before the image on both sides.
        val frontRuns = card.front.filterIsInstance<TextNode>().flatMap { it.runs }
        assertEquals(listOf(TextRun("Cerebellum", b = true)), frontRuns, "header must compile as HTML, not show its tags")

        // Back reveals the tested rect (outline) and carries Back Extra text.
        val backOcc = card.back.filterIsInstance<OcclusionNode>().single()
        assertEquals("back", backOcc.side)
        val backRect = backOcc.shapes.filterIsInstance<OcclusionShapeState.Rect>().single()
        assertEquals(ShapeState.REVEALED_OUTLINE, backRect.state)
        val backRuns = card.back.filterIsInstance<TextNode>().flatMap { it.runs }
        assertEquals("Coordinates motor\ncontrol", backRuns.joinToString("") { it.s }.substringAfter("Cerebellum"), "back extra: $backRuns")
        assertTrue(backRuns.any { it.i && it.s == "motor" }, "back extra italics must survive: $backRuns")
    }

    /**
     * Seeds a stock "Basic (type in the answer)" note (front/back) — the type-answer
     * notetype present in every collection — into [deckName]; returns the deck id.
     */
    private fun seedTypeNote(deckName: String, front: String, back: String): Long {
        return onEngine { backend ->
            val ntid = backend.getNotetypeIdByName("Basic (type in the answer)")
            require(ntid != 0L) { "collection is missing the stock type-answer notetype" }
            val deckId = deckIdCreating(backend, deckName)
            val n = Note.newBuilder()
                .setNotetypeId(ntid)
                .addFields(front)
                .addFields(back)
                .build()
            backend.addNote(n, deckId)
            deckId
        }
    }

    /**
     * Seeds a Cloze note whose front template carries a `{{type:cloze:Text}}` marker into
     * [deckName]; returns the deck id. The stock Cloze notetype's front template is patched
     * once to append the marker (so the rendered question emits the literal
     * `[[type:cloze:Text]]` rslib substitutes), then a note with [text] is added.
     */
    private fun seedClozeTypeNote(deckName: String, text: String): Long {
        return onEngine { backend ->
            val ntid = backend.getNotetypeIdByName("Cloze")
            require(ntid != 0L) { "fresh collection is missing the stock Cloze notetype" }
            // Patch the front template to append the cloze type-answer marker.
            val nt = backend.getNotetype(ntid)
            val tmpl0 = nt.getTemplates(0)
            val patchedConfig = tmpl0.config.toBuilder()
                .setQFormat(tmpl0.config.qFormat + "\n{{type:cloze:Text}}")
                .build()
            val patchedNt = nt.toBuilder()
                .setTemplates(0, tmpl0.toBuilder().setConfig(patchedConfig).build())
                .build()
            backend.updateNotetype(patchedNt)

            val deckId = deckIdCreating(backend, deckName)
            val n = Note.newBuilder()
                .setNotetypeId(ntid)
                .addFields(text)
                .addFields("") // stock Cloze's second field ("Back Extra")
                .build()
            backend.addNote(n, deckId)
            deckId
        }
    }

    @Test
    fun `cloze type-answer card resolves the current-ord deletion text per card`() {
        // Two deletions of c1 (join with ", ") and one c2 — a multi-deletion + second-ord
        // fixture. Expected strings verified empirically against pylib's
        // extract_cloze_for_typing (25.09): c1 -> "France, Paris", c2 -> "the Eiffel Tower".
        selectDeck(
            seedClozeTypeNote(
                "ClozeType",
                "The capital of {{c1::France}} is {{c1::Paris}}. It has {{c2::the Eiffel Tower}}.",
            ),
        )
        val cards = runBlocking { api.queue(20) }.cards
        assertEquals(2, cards.size, "a two-ord cloze note must yield two cards")

        // Each card carries ITS ordinal's deletion text, never the whole field. The scheduler
        // queue order isn't ordinal-stable, so assert on the resolved set: the two cards must be
        // exactly the c1 (joined) and c2 deletions.
        val expected = cards.mapNotNull { it.typeAnswerExpected }.toSet()
        assertEquals(
            setOf("France, Paris", "the Eiffel Tower"),
            expected,
            "each cloze card must resolve to its own ord's deletion(s): $expected",
        )
        // Multiple deletions of the same ord join with ", " (verified above via "France, Paris")
        // and the whole field is NEVER used as the expected answer.
        assertTrue(
            cards.none { (it.typeAnswerExpected ?: "").contains("Eiffel") &&
                (it.typeAnswerExpected ?: "").contains("France") },
            "no card may resolve to the whole field: $expected",
        )
        // Cloze type markers carry no nc: prefix — accents count.
        assertTrue(cards.all { !it.typeAnswerIgnoreAccents }, "cloze type counts accents")

        // The marker must never leak into the rendered front text.
        val frontText = cards.first().front.filterIsInstance<TextNode>()
            .flatMap { it.runs }.joinToString("") { it.s }
        assertTrue("[[type" !in frontText, "cloze type marker leaked into front: $frontText")
    }

    @Test
    fun `type-answer card renders without the marker and carries the expected answer`() {
        selectDeck(seedTypeNote("TypeTest", "Capital of France?", "Paris"))
        val card = runBlocking { api.queue(20) }.cards.first()

        // The [[type:Back]] marker must never reach the phone as literal text.
        val frontText = card.front.filterIsInstance<TextNode>()
            .flatMap { it.runs }.joinToString("") { it.s }
        assertTrue("[[type" !in frontText, "type marker leaked into front text: $frontText")
        assertTrue("Capital of France?" in frontText, "question text lost: $frontText")

        // The expected answer is resolved from the Back field, HTML-stripped.
        assertEquals("Paris", card.typeAnswerExpected, "expected answer must resolve to the Back field")
        assertEquals(false, card.typeAnswerIgnoreAccents, "a plain type marker counts accents")

        // A back with the marker stripped too (it appears on the answer side as well).
        val backText = card.back.filterIsInstance<TextNode>()
            .flatMap { it.runs }.joinToString("") { it.s }
        assertTrue("[[type" !in backText, "type marker leaked into back text: $backText")
    }

    @Test
    fun `a normal card leaves the type-answer fields null`() {
        selectDeck(seedNote("Normal", "q", "a"))
        val card = runBlocking { api.queue(20) }.cards.first()
        assertNull(card.typeAnswerExpected, "a normal card must not carry an expected answer")
        assertEquals(false, card.typeAnswerIgnoreAccents)
    }

    @Test
    fun `compareTypedAnswer round-trips the backend diff for a partly-wrong answer`() {
        seedNote("Cmp", "q", "a") // any collection open; compareAnswer needs no card
        val diff = runBlocking { api.compareTypedAnswer("Paris", "paris") }
        // rslib's compareAnswer wraps the diff in <code id=typeans> with classed spans.
        assertTrue("typeans" in diff, "expected rslib's typeans diff, got: $diff")
        assertTrue("typeGood" in diff || "typeBad" in diff, "expected diff spans, got: $diff")
        // And it parses into styled mono runs with a struck/underlined mismatch.
        val runs = (parseTypeAnswerDiff(diff) as TextNode).runs
        assertTrue(runs.any { it.strike || it.underline }, "a wrong char must be flagged: $runs")
    }

    private fun allGood(diff: String) = "typeBad" !in diff && "typeMissed" !in diff

    @Test
    fun `compareTypedAnswer counts accents by default, as Anki does`() {
        seedNote("CmpAccent", "q", "a")
        val diff = runBlocking { api.compareTypedAnswer("café", "cafe") }
        assertTrue(!allGood(diff), "a missing accent must be flagged on a plain type card: $diff")
    }

    @Test
    fun `compareTypedAnswer ignores accents for an nc marker`() {
        seedNote("CmpNc", "q", "a")
        val diff = runBlocking { api.compareTypedAnswer("café", "cafe", ignoreAccents = true) }
        assertTrue(allGood(diff), "nc (no combining) must ignore the accent: $diff")
    }

    @Test
    fun `compareTypedAnswer stays case-sensitive for an nc marker`() {
        seedNote("CmpNcCase", "q", "a")
        val diff = runBlocking { api.compareTypedAnswer("Paris", "paris", ignoreAccents = true) }
        assertTrue(!allGood(diff), "nc ignores accents, not case: $diff")
    }

    @Test
    fun `decks flattens the tree with colon-colon names and hides the empty default`() {
        seedNote("Spanish::Verbs", "hola", "hello")
        val decks = runBlocking { api.decks() }
        val names = decks.map { it.name }
        assertTrue("Spanish" in names, "expected parent 'Spanish' deck, got $names")
        assertTrue("Spanish::Verbs" in names, "expected '::'-joined child, got $names")
        // The empty Default deck (id 1) must be hidden.
        assertTrue(decks.none { it.id == 1L }, "empty Default deck must be hidden, got $names")
        val verbs = decks.first { it.name == "Spanish::Verbs" }
        assertTrue(verbs.new >= 1, "the seeded new card should be counted, got ${verbs.new}")
    }

    @Test
    fun `queue payload is self-contained states round-trip labels keys and Cyrillic text`() {
        selectDeck(seedNote("Russian", "Привет", "Hello"))
        val q = runBlocking { api.queue(20) }
        assertTrue(q.cards.isNotEmpty(), "expected at least one queued card")
        val card = q.cards.first()

        // States round-trip: valid base64 that decodes to a SchedulingStates proto.
        val decoded = Base64.getDecoder().decode(card.states)
        val states = anki.scheduler.SchedulingStates.parseFrom(decoded)
        assertTrue(states.hasCurrent(), "states must carry a current scheduling state")

        // Label keys are exactly again/hard/good/easy.
        assertEquals(setOf("again", "hard", "good", "easy"), card.nextDueLabels.keys)
        assertTrue(card.nextDueLabels.values.all { it.isNotBlank() })

        // Cyrillic content survives the real render path as a text node.
        val frontText = card.front.filterIsInstance<TextNode>()
            .flatMap { it.runs }.joinToString("") { it.s }
        assertTrue("Привет" in frontText, "Cyrillic front lost, got: $frontText")
    }

    @Test
    fun `queue positions an inline audio run at the sound's template spot and drops the aggregate`() {
        // [sound:x.mp3] on the front → an inline audio run (track 0) AT the marker position,
        // with NO aggregate audio node (every av tag got an inline home).
        selectDeck(seedNote("Audio", "listen [sound:hello.mp3]", "back"))
        val q = runBlocking { api.queue(20) }
        val front = q.cards.first().front
        val audioRuns = front.filterIsInstance<TextNode>().flatMap { it.runs }.filter { it.audioTrack != null }
        assertEquals(listOf(0), audioRuns.map { it.audioTrack }, "expected one inline audio run for track 0")
        // The word survives before the glyph; the marker never leaks as literal text.
        val text = front.filterIsInstance<TextNode>().flatMap { it.runs }.joinToString("") { it.s }
        assertTrue("listen" in text, "the word before the audio must survive, got: $text")
        assertTrue("anki:play" !in text && "sound:" !in text, "AV marker leaked: $text")
        // No aggregate audio node once every av tag is positioned inline.
        assertTrue(
            front.none { it is UnsupportedNode && it.kind == "audio" },
            "aggregate audio node must be dropped when all tags are inline, got $front",
        )
    }

    @Test
    fun `queue positions distinct inline audio runs per sound in template order`() {
        // A word audio then a sentence audio, each at its own spot (track 0, track 1).
        selectDeck(seedNote("MultiAudio", "он [sound:word.mp3] сон [sound:sentence.mp3]", "back"))
        val card = runBlocking { api.queue(20) }.cards.first()
        val tracks = card.front.filterIsInstance<TextNode>().flatMap { it.runs }.mapNotNull { it.audioTrack }
        assertEquals(listOf(0, 1), tracks, "expected two inline audio runs in order, got $tracks")
        // The ordered filename list still maps index → track for playback.
        assertEquals(listOf("word.mp3", "sentence.mp3"), card.frontAudio)
    }

    /** The sound each glyph on [nodes] plays, in reading order. */
    private fun glyphSounds(nodes: List<RenderNode>, sounds: List<String>): List<String> =
        nodes.filterIsInstance<TextNode>().flatMap { it.runs }.mapNotNull { it.audioTrack }.flatMap { trackFilenames(sounds, it) }

    @Test
    fun `revealing a card plays only the sounds its back adds`() {
        // Basic's back repeats the question with {{FrontSide}}, sounds and all.
        selectDeck(seedNote("Reveal", "[sound:word.mp3] он [sound:sentence.mp3]", "he [sound:he.mp3]"))
        val card = runBlocking { api.queue(20) }.cards.first()
        assertEquals(listOf("word.mp3", "sentence.mp3"), activeSideAudio(card, showBack = false))
        assertEquals(listOf("he.mp3"), activeSideAudio(card, showBack = true))
        // Every glyph is still there, and plays the sound it stands for.
        assertEquals(listOf("word.mp3", "sentence.mp3"), glyphSounds(card.front, replayableAudio(card, showBack = false)))
        assertEquals(
            listOf("word.mp3", "sentence.mp3", "he.mp3"),
            glyphSounds(card.back, replayableAudio(card, showBack = true)),
        )
        assertTrue(card.back.none { it is UnsupportedNode }, "every sound has a glyph, got ${card.back}")
    }

    @Test
    fun `a back without sounds of its own plays nothing on reveal`() {
        selectDeck(seedNote("RevealSilent", "он [sound:word.mp3]", "he"))
        val card = runBlocking { api.queue(20) }.cards.first()
        assertEquals(emptyList(), activeSideAudio(card, showBack = true))
        assertEquals(listOf("word.mp3"), glyphSounds(card.back, replayableAudio(card, showBack = true)))
    }

    @Test
    fun `a back that has the question's sound in a field of its own plays it`() {
        selectDeck(seedNote("RevealSame", "он [sound:word.mp3]", "he [sound:word.mp3]"))
        val card = runBlocking { api.queue(20) }.cards.first()
        assertEquals(listOf("word.mp3"), activeSideAudio(card, showBack = true))
        assertEquals(listOf("word.mp3", "word.mp3"), glyphSounds(card.back, replayableAudio(card, showBack = true)))
    }

    @Test
    fun `a sound in a hidden element keeps the replay row on both sides`() {
        selectDeck(seedNote("Hidden", "он<div style=\"display:none\">[sound:word.mp3]</div>", "he"))
        val card = runBlocking { api.queue(20) }.cards.first()
        for (back in listOf(false, true)) {
            assertTrue(sideNeedsAggregateReplay(card, showBack = back), "back=$back")
            assertEquals(listOf("word.mp3"), replayableAudio(card, showBack = back))
        }
    }

    @Test
    fun `queue surfaces ordered sound filenames and never leaks AV markers`() {
        // The [sound:test.mp3] reference lands on the front (question) side.
        selectDeck(seedNote("AudioFiles", "front [sound:test.mp3]", "back"))
        val card = runBlocking { api.queue(20) }.cards.first()

        // The ordered filename is surfaced for playback...
        assertTrue(
            "test.mp3" in card.frontAudio,
            "expected front_audio to contain test.mp3, got ${card.frontAudio}",
        )
        // ...while neither the raw [sound:] ref nor the [anki:play] rewrite reaches the
        // compiled render nodes as literal text, on either side.
        val allText = (card.front + card.back)
            .filterIsInstance<TextNode>().flatMap { it.runs }.joinToString("") { it.s }
        assertTrue(
            "sound:" !in allText && "anki:play" !in allText,
            "AV marker leaked into render nodes: $allText",
        )
    }

    @Test
    fun `answer applied then re-answering the same states is stale`() {
        selectDeck(seedNote("Grading", "q", "a"))
        val q = runBlocking { api.queue(20) }
        val newBefore = q.counts.new
        val card = q.cards.first()
        val ans = AnswerIn(
            uuid = "test-uuid-0001",
            cardId = card.cardId,
            rating = "good",
            states = card.states,
            msTaken = 1500,
            answeredAt = 1_700_000_000_000,
        )
        val results = runBlocking { api.answer(listOf(ans)) }
        assertEquals("applied", results.single().status)

        // Behavioural applied-ness: the card left the new queue.
        val after = runBlocking { api.queue(20) }
        assertTrue(after.counts.new < newBefore, "new count should drop after answering")

        // Re-answering with the SAME (now stale) states must be rejected as stale.
        val second = runBlocking { api.answer(listOf(ans.copy(uuid = "test-uuid-0002"))) }
        assertEquals("stale", second.single().status, "re-answering stale states must be 'stale'")
    }

    @Test
    fun `queue says which count each card comes from`() {
        // New: a fresh note.
        selectDeck(seedNote("QueueNew", "q", "a"))
        val fresh = runBlocking { api.queue(20) }.cards.single()
        assertEquals(StudyQueue.NEW, fresh.queue)

        // Learning: the same card after Again is back in its steps (shown again via learn-ahead).
        val again = AnswerIn(
            uuid = "queue-uuid-0001",
            cardId = fresh.cardId,
            rating = "again",
            states = fresh.states,
            msTaken = 1500,
            answeredAt = 1_700_000_000_000,
        )
        assertEquals("applied", runBlocking { api.answer(listOf(again)) }.single().status)
        val learning = runBlocking { api.queue(20) }.cards.single { it.cardId == fresh.cardId }
        assertEquals(StudyQueue.LEARNING, learning.queue)

        // Review: a card scheduled as a review that is due today.
        selectDeck(seedNote("QueueReview", "q", "a"))
        val reviewId = runBlocking { api.queue(20) }.cards.single().cardId
        onEngine {
            it.setDueDate(listOf(reviewId), "0", anki.config.OptionalStringConfigKey.getDefaultInstance())
        }
        val review = runBlocking { api.queue(20) }.cards.single { it.cardId == reviewId }
        assertEquals(StudyQueue.REVIEW, review.queue)
    }

    @Test
    fun `answer time is capped at the deck's maximum answer seconds`() {
        selectDeck(seedNote("TimeCap", "q", "a"))
        val card = runBlocking { api.queue(20) }.cards.first()
        val ans = AnswerIn(
            uuid = "cap-uuid-0001",
            cardId = card.cardId,
            rating = "good",
            states = card.states,
            msTaken = 10 * 60 * 1000L, // card left open for ten minutes
            answeredAt = 1_700_000_000_000,
        )
        assertEquals("applied", runBlocking { api.answer(listOf(ans)) }.single().status)
        val logged = runBlocking {
            withContext(EngineHolder.lane) { EngineHolder.backend().getReviewLogs(card.cardId) }
        }.single()
        // The default deck options cap answers at 60 s, as Anki does.
        assertEquals(60f, logged.takenSecs)
    }

    /**
     * Sets [deckId]'s deck options so a card becomes a leech on its [threshold]th lapse, with
     * the Suspend Card leech action when [suspend] (else Tag Only). Written through the legacy
     * deck-config JSON, the shape a preset synced from desktop arrives in.
     */
    private fun setLeechOptions(deckId: Long, threshold: Int, suspend: Boolean) = onEngine { backend ->
        val configId = backend.getDeck(deckId).normal.configId
        val conf = Json.parseToJsonElement(backend.getDeckConfigLegacy(configId).toStringUtf8()).jsonObject
        val lapse = JsonObject(
            conf.getValue("lapse").jsonObject + mapOf(
                "leechFails" to JsonPrimitive(threshold),
                // Anki's legacy leech actions: 0 = Suspend Card, 1 = Tag Only.
                "leechAction" to JsonPrimitive(if (suspend) 0 else 1),
            ),
        )
        backend.addOrUpdateDeckConfigLegacy(ByteString.copyFromUtf8(JsonObject(conf + ("lapse" to lapse)).toString()))
    }

    /** Makes [deckId]'s one new card a review card due today; returns it as the queue serves it. */
    private fun dueReviewCard(deckId: Long): CardPayload {
        selectDeck(deckId)
        val cardId = runBlocking { api.queue(20) }.cards.single().cardId
        // Due today, not just graduated: rslib only takes an answer for the card at the top of
        // its queue, and one graduated with Easy isn't due for days.
        onEngine {
            it.setDueDate(listOf(cardId), "0", anki.config.OptionalStringConfigKey.getDefaultInstance())
        }
        return runBlocking { api.queue(20) }.cards.single()
    }

    /** Answers [card] Again with the states the queue issued for it, as the study screen does. */
    private fun lapse(card: CardPayload): AnswerResult {
        val again = AnswerIn("leech-uuid-again", card.cardId, "again", card.states, 1500, 1_700_000_000_000)
        return runBlocking { api.answer(listOf(again)) }.single()
    }

    @Test
    fun `a lapse reaching the deck's leech threshold tags the note and Tag Only keeps the card`() {
        val deckId = seedNote("LeechTag", "q", "a")
        setLeechOptions(deckId, threshold = 1, suspend = false)
        val due = dueReviewCard(deckId)

        val result = lapse(due)

        assertEquals("applied", result.status)
        assertEquals(Leech.TAGGED, result.leech)
        val card = onEngine { it.getCard(due.cardId) }
        val tags = onEngine { it.getNote(card.noteId).tagsList }
        assertTrue("leech" in tags, "the note must be tagged leech, got $tags")
        assertTrue(card.queue != -1, "Tag Only must leave the card unsuspended")
    }

    @Test
    fun `a lapse reaching the deck's leech threshold suspends the card when the deck says Suspend Card`() {
        val deckId = seedNote("LeechSuspend", "q", "a")
        setLeechOptions(deckId, threshold = 1, suspend = true)
        val due = dueReviewCard(deckId)

        val result = lapse(due)

        assertEquals("applied", result.status)
        assertEquals(Leech.SUSPENDED, result.leech)
        val card = onEngine { it.getCard(due.cardId) }
        val tags = onEngine { it.getNote(card.noteId).tagsList }
        assertTrue("leech" in tags, "the note must be tagged leech, got $tags")
        assertEquals(-1, card.queue, "Suspend Card must suspend the leech")
    }

    @Test
    fun `a lapse short of the deck's leech threshold is no leech`() {
        val deckId = seedNote("LeechNot", "q", "a")
        setLeechOptions(deckId, threshold = 8, suspend = true)
        val due = dueReviewCard(deckId)

        val result = lapse(due)

        assertEquals("applied", result.status)
        assertNull(result.leech)
        val card = onEngine { it.getCard(due.cardId) }
        assertTrue("leech" !in onEngine { it.getNote(card.noteId).tagsList })
        assertTrue(card.queue != -1, "a card short of the threshold must stay in the queue")
    }

    @Test
    fun `undo reverts the last answer restoring the card and counts`() {
        selectDeck(seedNote("Undoable", "q", "a"))
        val before = runBlocking { api.queue(20) }
        val newBefore = before.counts.new
        val card = before.cards.first()
        // Before answering, nothing is undoable.
        assertEquals(false, before.undoableAnswer, "a fresh queue must report no undoable op")

        val ans = AnswerIn(
            uuid = "undo-uuid-0001",
            cardId = card.cardId,
            rating = "good",
            states = card.states,
            msTaken = 1500,
            answeredAt = 1_700_000_000_000,
        )
        assertEquals("applied", runBlocking { api.answer(listOf(ans)) }.single().status)

        // The card left the new queue and the engine now reports an undoable op.
        val afterAnswer = runBlocking { api.queue(20) }
        assertTrue(afterAnswer.counts.new < newBefore, "new count should drop after answering")
        assertTrue(afterAnswer.undoableAnswer, "the engine must report the answer as undoable")

        // rslib's own undo un-answers the card.
        val result = runBlocking { api.undo() }
        assertTrue(result.undone, "undo must revert the answer")

        // The same card is queued again and counts are restored to the pre-answer state.
        val afterUndo = runBlocking { api.queue(20) }
        assertEquals(newBefore, afterUndo.counts.new, "new count restored after undo")
        assertTrue(
            afterUndo.cards.any { it.cardId == card.cardId },
            "the un-answered card must be queued again",
        )
    }

    @Test
    fun `undo with no answer on the stack is a safe no-op`() {
        selectDeck(seedNote("NoUndo", "q", "a"))
        // Nothing has been answered. The stack is NOT empty — opening the deck pushes a
        // "Select Deck" config op — so this also proves undo refuses to revert a
        // non-answer op: it must be a review-only undo, never a deck-selection undo.
        val result = runBlocking { api.undo() }
        assertEquals(false, result.undone, "no answer on the stack must yield undone = false")
        // And the deck is still selected: the queue still returns the card.
        assertTrue(
            runBlocking { api.queue(20) }.cards.isNotEmpty(),
            "undo must not have reverted the deck selection",
        )
    }

    @Test
    fun `buryCard removes the card from the queue and drops the count`() {
        selectDeck(seedNote("Buryable", "q", "a"))
        val before = runBlocking { api.queue(20) }
        val card = before.cards.first()
        val newBefore = before.counts.new

        runBlocking { api.buryCard(card.cardId) }

        val after = runBlocking { api.queue(20) }
        assertTrue(after.cards.none { it.cardId == card.cardId }, "buried card must leave the queue")
        assertTrue(after.counts.new < newBefore, "burying must drop the new count")
    }

    @Test
    fun `suspendCard removes the card from the queue and drops the count`() {
        selectDeck(seedNote("Suspendable", "q", "a"))
        val before = runBlocking { api.queue(20) }
        val card = before.cards.first()
        val newBefore = before.counts.new

        runBlocking { api.suspendCard(card.cardId) }

        val after = runBlocking { api.queue(20) }
        assertTrue(after.cards.none { it.cardId == card.cardId }, "suspended card must leave the queue")
        assertTrue(after.counts.new < newBefore, "suspending must drop the new count")
    }

    @Test
    fun `toggleMark adds then removes the marked tag and the payload reflects it`() {
        selectDeck(seedNote("Markable", "q", "a"))
        val before = runBlocking { api.queue(20) }
        val card = before.cards.first()
        assertEquals(false, card.marked, "a fresh note must be unmarked")

        // Toggle on: returns nowMarked = true, the note gains the "marked" tag, and the
        // re-queried payload reflects marked = true.
        val nowMarked = runBlocking { api.toggleMark(card.noteId) }
        assertTrue(nowMarked, "toggleMark on an unmarked note must return true")
        val tagsAfterMark = onEngine { it.getNote(card.noteId).tagsList }
        assertTrue("marked" in tagsAfterMark, "note must gain the 'marked' tag, got $tagsAfterMark")
        val markedPayload = runBlocking { api.queue(20) }.cards.first { it.noteId == card.noteId }
        assertEquals(true, markedPayload.marked, "the payload must report the note as marked")

        // Toggle off: returns false and the tag is gone.
        val stillMarked = runBlocking { api.toggleMark(card.noteId) }
        assertEquals(false, stillMarked, "toggleMark on a marked note must return false")
        val tagsAfterUnmark = onEngine { it.getNote(card.noteId).tagsList }
        assertTrue("marked" !in tagsAfterUnmark, "note must lose the 'marked' tag, got $tagsAfterUnmark")
    }

    @Test
    fun `answer on a missing card is gone`() {
        selectDeck(seedNote("Gone", "q", "a"))
        val q = runBlocking { api.queue(20) }
        val realStates = q.cards.first().states
        val ans = AnswerIn(
            uuid = "gone-uuid-0001",
            cardId = 999_999_999L, // no such card
            rating = "good",
            states = realStates,
            msTaken = 100,
            answeredAt = 1_700_000_000_000,
        )
        val results = runBlocking { api.answer(listOf(ans)) }
        assertEquals("gone", results.single().status)
    }

    @Test
    fun `answer with undecodable states is stale`() {
        selectDeck(seedNote("BadStates", "q", "a"))
        val q = runBlocking { api.queue(20) }
        val ans = AnswerIn(
            uuid = "bad-uuid-0001",
            cardId = q.cards.first().cardId,
            rating = "good",
            states = "!!!not base64!!!",
            msTaken = 100,
            answeredAt = 1_700_000_000_000,
        )
        val results = runBlocking { api.answer(listOf(ans)) }
        assertEquals("stale", results.single().status)
    }

    @Test
    fun `todayStats reports today's answers in the current deck from rslib's statistics`() {
        val deckId = seedNote("Today", "q1", "a1")
        seedNote("Today", "q2", "a2")
        selectDeck(deckId)
        val cards = runBlocking { api.queue(20) }.cards
        assertEquals(2, cards.size)
        // Answered now, so the review log puts both answers in today.
        val now = System.currentTimeMillis()
        // A new card failed: counted, but not retention (it wasn't seen a day before).
        val failed = AnswerIn("today-uuid-1", cards[0].cardId, "again", cards[0].states, 4_000, now)
        assertEquals("applied", runBlocking { api.answer(listOf(failed)) }.single().status)
        // A card scheduled as a review due today, passed: a young card's retention.
        onEngine {
            it.setDueDate(listOf(cards[1].cardId), "0", anki.config.OptionalStringConfigKey.getDefaultInstance())
        }
        val review = runBlocking { api.queue(20) }.cards.single { it.cardId == cards[1].cardId }
        val passed = AnswerIn("today-uuid-2", review.cardId, "good", review.states, 6_000, now + 1)
        assertEquals("applied", runBlocking { api.answer(listOf(passed)) }.single().status)

        val today = runBlocking { api.todayStats() }

        assertEquals(2, today.answers)
        assertEquals(1, today.correct)
        assertEquals(10_000L, today.answerMillis)
        assertEquals(1, today.youngPassed)
        assertEquals(0, today.youngFailed + today.maturePassed + today.matureFailed)
    }

    @Test
    fun `todayStats leaves out other decks`() {
        val studied = seedNote("TodayStudied", "q", "a")
        selectDeck(studied)
        val card = runBlocking { api.queue(20) }.cards.single()
        val good = AnswerIn("today-uuid-3", card.cardId, "good", card.states, 2_000, System.currentTimeMillis())
        assertEquals("applied", runBlocking { api.answer(listOf(good)) }.single().status)

        selectDeck(seedNote("TodayUntouched", "q", "a"))

        assertEquals(0, runBlocking { api.todayStats() }.answers)
    }

    @Test
    fun `studyStart selects the deck and reports counts with sync-not-configured`() {
        val deckId = seedNote("StudyDeck", "q", "a")
        val resp = runBlocking { api.studyStart(deckId) }
        assertTrue(resp.counts.new >= 1, "expected the seeded new card in counts")
        assertEquals(false, resp.sync.synced)
        assertNotNull(resp.sync.detail)
    }

    @Test
    fun `a session stays on its deck when another is selected under it`() {
        val studied = seedNote("SessionDeck", "studied 1", "a")
        seedNote("SessionDeck", "studied 2", "a")
        val other = seedNote("OtherDeck", "other", "a")
        val cards = runBlocking { api.studyStart(studied); api.queue(20) }.cards
        assertEquals(2, cards.size)

        selectDeck(other) // as a sync does, when that's the deck last used on another device

        val after = runBlocking { api.queue(20) }
        assertEquals(cards.map { it.cardId }, after.cards.map { it.cardId })
        assertEquals(2, after.counts.new)
    }

    @Test
    fun `keeping a session on its deck leaves its answers undoable`() {
        val deckId = seedNote("SessionUndo", "q", "a")
        val card = runBlocking { api.studyStart(deckId); api.queue(20) }.cards.single()
        val good = AnswerIn("session-undo", card.cardId, "good", card.states, 1_000, System.currentTimeMillis())
        assertEquals("applied", runBlocking { api.answer(listOf(good)) }.single().status)

        assertTrue(runBlocking { api.queue(20) }.undoableAnswer)
        assertTrue(runBlocking { api.undo() }.undone)
        assertEquals(card.cardId, runBlocking { api.queue(20) }.cards.single().cardId)
    }

    @Test
    fun `studyFinish reports sync not configured`() {
        val resp = runBlocking { api.studyFinish() }
        assertEquals(false, resp.synced)
    }

    // --- Sync-aware study brackets (Task 3) ---------------------------------------

    private companion object {
        /** A real 640×480 PNG (all-black) so `imageData` decodes to natural size 640×480. */
        val MINIMAL_PNG: ByteArray = java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAoAAAAHgCAIAAAC6s0uzAAADk0lEQVR42u3BAQEAAACCIP+vbkhAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAADwaBKyAAEWSyeZAAAAAElFTkSuQmCC",
        )
        /** Only used to build a [SyncConfig] for the pure (no-network) latched case. */
        const val PURE_SYNC_ENDPOINT = "http://127.0.0.1:18080/"
        const val SYNC_USER = ThrowawaySyncServer.USER
        const val SYNC_PW = ThrowawaySyncServer.PW
    }

    @Test
    fun `studyStart throws NeedsAttention when the controller is latched`() {
        // Pure/no-network: a latched controller short-circuits before any server call.
        val controller = SyncController(SyncConfig(PURE_SYNC_ENDPOINT, SYNC_USER, SYNC_PW), EngineHolder).apply {
            setNeedsAttentionForTest(true)
        }
        val syncApi = LocalEngineApi(EngineHolder, controller)
        val deckId = seedNote("Latched", "q", "a")
        // The frozen contract: a latched FULL_* requirement surfaces as a BridgeError,
        // NOT a Failed answer path — StudyMachine already maps transport BridgeErrors.
        assertFailsWith<com.dvdutch.recall.api.BridgeError.NeedsAttention> {
            runBlocking { syncApi.studyStart(deckId) }
        }
    }

    @Test
    fun `studyStart with a configured controller syncs and reports synced live`() {
        val controller = SyncController(requireServer().config(), EngineHolder)
        // Establish lineage so the study-start sync is a clean normal sync.
        runBlocking { controller.fullSync(upload = true) }
        val syncApi = LocalEngineApi(EngineHolder, controller)
        val deckId = seedNote("SyncedStudy", "q", "a")
        val resp = runBlocking { syncApi.studyStart(deckId) }
        assertTrue(resp.sync.synced, "study-start sync must succeed, got: ${resp.sync.detail}")
        assertTrue(resp.counts.new >= 1, "the seeded new card must appear in counts")
    }

    @Test
    fun `a sync from a device on another deck doesn't move the session live`() {
        val controller = SyncController(requireServer().config(), EngineHolder)
        val syncApi = LocalEngineApi(EngineHolder, controller)
        val studied = seedNote("Studied", "studied", "a")
        val other = seedNote("Other", "other", "a")
        runBlocking { controller.fullSync(upload = true) }
        val card = runBlocking { syncApi.studyStart(studied); syncApi.queue(20) }.cards.single()

        onOtherDevice { it.setCurrentDeck(other) }
        // The sync a pause runs in the middle of a session.
        assertTrue(runBlocking { syncApi.studyFinish() }.synced)

        assertEquals(other, onEngine { it.getCurrentDeck().id }, "the sync should have brought the other deck")
        assertEquals(card.cardId, runBlocking { syncApi.queue(20) }.cards.single().cardId)
    }

    /** Runs [change] on another device's copy of the server's collection, and syncs it back. */
    private fun onOtherDevice(change: (Backend) -> Unit) {
        val server = requireServer()
        val device = BackendFactory.getBackend()
        device.openCollection(tmpDir.resolve("other-device.anki2").toString())
        try {
            val auth = device.syncLogin(
                SyncLoginRequest.newBuilder()
                    .setUsername(SYNC_USER).setPassword(SYNC_PW).setEndpoint(server.endpoint).build(),
            )
            device.fullUploadOrDownload(
                FullUploadOrDownloadRequest.newBuilder().setAuth(auth).setUpload(false).build(),
            )
            change(device)
            device.syncCollection(auth, false)
        } finally {
            device.closeCollection(false)
            device.close()
        }
    }

    @Test
    fun `studyFinish syncs and writes a best-effort backup file live`() {
        val controller = SyncController(requireServer().config(), EngineHolder)
        runBlocking { controller.fullSync(upload = true) }
        val backupDir = tmpDir.resolve("backups")
        Files.createDirectories(backupDir)
        val syncApi = LocalEngineApi(EngineHolder, controller, backupFolder = backupDir.toString())
        val resp = runBlocking { syncApi.studyFinish() }
        assertTrue(resp.synced, "study-finish sync must succeed, got: ${resp.detail}")
        // createBackup(force=false, waitForCompletion=false) writes into the folder.
        // waitForCompletion=false means the file may lag; poll briefly for it.
        var backups = backupDir.toFile().listFiles()?.toList().orEmpty()
        var tries = 0
        while (backups.isEmpty() && tries < 50) {
            Thread.sleep(100); tries++
            backups = backupDir.toFile().listFiles()?.toList().orEmpty()
        }
        assertTrue(backups.isNotEmpty(), "createBackup must have written a backup into $backupDir")
    }

    @Test
    fun `an occlusion card built before its image downloads still names the image and sizes it later`() {
        // The phone has the note but not yet the file: media is still downloading.
        selectDeck(seedOcclusionNote("Anatomy", occludeInactive = true, fractional = true))
        Files.delete(tmpDir.resolve("collection.media").resolve("occ.png"))

        val occ = runBlocking { api.queue(20) }.cards.first().front.filterIsInstance<OcclusionNode>().single()

        // rslib reports no name or bytes for a missing file; the name comes from the note.
        assertEquals("occ.png", occ.image)
        assertEquals(0, occ.naturalW)
        assertTrue(occ.fractional, "masks stay fractions until the image's size is known")
        val rect = occ.shapes.filterIsInstance<OcclusionShapeState.Rect>().single()
        assertEquals(0.25, rect.left)

        // Once the file is here, its size scales the masks to pixels (640×480).
        val sized = occ.withNaturalSize(640, 480)
        val scaled = sized.shapes.filterIsInstance<OcclusionShapeState.Rect>().single()
        assertEquals(640 to 480, sized.naturalW to sized.naturalH)
        assertEquals(listOf(160.0, 240.0, 320.0, 120.0), listOf(scaled.left, scaled.top, scaled.width, scaled.height))
        assertFalse(sized.fractional)
    }

    @Test
    fun `an occlusion card from a sideways-stored photo is sized as it is shown`() {
        // A phone photo: stored 640×480 with EXIF Orientation 6 (turn a quarter clockwise).
        val app1 = byteArrayOf(
            0xFF.toByte(), 0xE1.toByte(), 0, 34, 0x45, 0x78, 0x69, 0x66, 0, 0,
            0x4D, 0x4D, 0, 42, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0,
        )
        val sof = byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0, 11, 8, 0x01, 0xE0.toByte(), 0x02, 0x80.toByte(), 1, 1, 0x11, 0)
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app1 + sof + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        selectDeck(seedOcclusionNote("Anatomy", occludeInactive = true, image = "photo.jpg" to jpeg))

        val occ = runBlocking { api.queue(20) }.cards.first().front.filterIsInstance<OcclusionNode>().single()

        assertEquals("photo.jpg", occ.image)
        assertEquals(480 to 640, occ.naturalW to occ.naturalH, "the masks were drawn on the upright photo")
    }
}
