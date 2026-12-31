package com.dvdutch.recall.study

import anki.config.OptionalStringConfigKey
import anki.notes.Note
import com.dvdutch.recall.engine.EngineHolder
import com.dvdutch.recall.engine.LocalEngineApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import net.ankiweb.rsdroid.Backend
import net.ankiweb.rsdroid.testing.RustBackendLoader
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The done screen's "N reviewed" is counted by [StudyMachine]; "this deck today: N cards",
 * right under it, by rslib from the review log. For a deck studied in one go they are the same
 * number, so these run over the real engine and compare the two.
 */
class SessionCountTest {

    private lateinit var tmpDir: Path
    private lateinit var api: LocalEngineApi

    @BeforeTest
    fun setUp() {
        EngineHolder.nativeLoader = { RustBackendLoader.ensureSetup() }
        tmpDir = Files.createTempDirectory("recall-session-count")
        val colPath = tmpDir.resolve("collection.anki2").toString()
        runBlocking { withContext(EngineHolder.lane) { EngineHolder.openCollection(colPath) } }
        api = LocalEngineApi(EngineHolder)
    }

    @AfterTest
    fun tearDown() {
        runBlocking { withContext(EngineHolder.lane) { EngineHolder.closeCollection() } }
        tmpDir.toFile().deleteRecursively()
    }

    private fun <T> onEngine(block: (Backend) -> T): T =
        runBlocking { withContext(EngineHolder.lane) { block(EngineHolder.backend()) } }

    /** A deck with [reviews] review cards due today. Returns its id. */
    private fun seed(reviews: Int): Long = onEngine { backend ->
        val ntid = backend.getNotetypeIdByName("Basic")
        val deckId = backend.addDeck(backend.newDeck().toBuilder().setName("Deck").build()).id
        val cards = (1..reviews).map {
            val note = Note.newBuilder().setNotetypeId(ntid).addFields("front $it").addFields("back").build()
            backend.cardsOfNote(backend.addNote(note, deckId).noteId).first()
        }
        backend.setDueDate(cards, "0", OptionalStringConfigKey.getDefaultInstance())
        deckId
    }

    private fun machine(deckId: Long) = StudyMachine(
        client = api,
        deckId = deckId,
        nowMs = { System.currentTimeMillis() },
        uuid = { java.util.UUID.randomUUID().toString() },
    )

    private suspend fun StudyMachine.answer(rating: String = "easy") {
        reveal()
        grade(rating)
    }

    /** Answers every card left, and returns the done screen's state. */
    private suspend fun StudyMachine.finishDeck(): StudyState.Finished {
        repeat(20) { if (state.value is StudyState.ShowingFront) answer() }
        val done = state.value
        assertTrue(done is StudyState.Finished, "was $done")
        return done
    }

    private fun assertCounted(expected: Int, done: StudyState.Finished) =
        assertEquals(expected to expected, done.reviewed to done.today?.answers, "session to today")

    @Test
    fun `without an undo the session counts what rslib does`() = runBlocking {
        val m = machine(seed(reviews = 4))
        m.start()
        assertCounted(4, m.finishDeck())
    }

    @Test
    fun `a grade undone and given again counts once`() = runBlocking {
        val m = machine(seed(reviews = 4))
        m.start()
        m.answer("easy")
        m.undo()
        assertCounted(4, m.finishDeck())
    }

    @Test
    fun `each of several undos takes back one grade`() = runBlocking {
        val m = machine(seed(reviews = 4))
        m.start()
        repeat(3) { m.answer() }
        repeat(2) { m.undo() }
        assertCounted(4, m.finishDeck())
    }

    @Test
    fun `an undo from the back of the next card counts too`() = runBlocking {
        val m = machine(seed(reviews = 4))
        m.start()
        m.answer()
        m.reveal()
        m.undo()
        assertCounted(4, m.finishDeck())
    }

    @Test
    fun `an undo with nothing to undo takes nothing off`() = runBlocking {
        val m = machine(seed(reviews = 4))
        m.start()
        m.undo()
        m.answer()
        m.undo()
        m.undo()
        m.undo()
        assertCounted(4, m.finishDeck())
    }

    /** rslib goes on undoing past where this session began; those grades were never in its count. */
    @Test
    fun `undoing an earlier session's grade takes nothing off this one`() = runBlocking {
        val deckId = seed(reviews = 4)
        val earlier = machine(deckId)
        earlier.start()
        earlier.answer()

        val m = machine(deckId)
        m.start()
        m.answer()
        repeat(2) { m.undo() }
        assertCounted(4, m.finishDeck())
    }
}
