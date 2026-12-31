package com.dvdutch.recall.study

import anki.deck_config.DeckConfig.Config.ReviewCardOrder
import anki.notes.Note
import com.dvdutch.recall.api.AnswerIn
import com.google.protobuf.ByteString
import com.dvdutch.recall.engine.EngineHolder
import com.dvdutch.recall.engine.LocalEngineApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import net.ankiweb.rsdroid.Backend
import net.ankiweb.rsdroid.testing.RustBackendLoader
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [StudyMachine] over the real engine: what a fake can't show, namely that every grade the
 * user gives is actually recorded, once. rslib only accepts an answer for the card at the head
 * of its own queue, and only with states that still match the card.
 */
class StudyMachineEngineTest {

    private lateinit var tmpDir: java.nio.file.Path
    private lateinit var api: LocalEngineApi
    private val cards = mutableListOf<Long>()

    @BeforeTest
    fun setUp() {
        EngineHolder.nativeLoader = { RustBackendLoader.ensureSetup() }
        tmpDir = Files.createTempDirectory("recall-study-engine")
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

    /** A deck with [reviews] review cards due today and [news] new cards. Returns its id. */
    private fun seed(reviews: Int, news: Int): Long = onEngine { backend ->
        val ntid = backend.getNotetypeIdByName("Basic")
        val deckId = backend.addDeck(backend.newDeck().toBuilder().setName("Deck").build()).id
        fun add(front: String): Long {
            val note = Note.newBuilder().setNotetypeId(ntid).addFields(front).addFields("back").build()
            val noteId = backend.addNote(note, deckId).noteId
            return backend.cardsOfNote(noteId).first().also { cards += it }
        }
        val due = (1..reviews).map { add("review $it") }
        repeat(news) { add("new $it") }
        if (due.isNotEmpty()) backend.setDueDate(due, "0", anki.config.OptionalStringConfigKey.getDefaultInstance())
        deckId
    }

    private fun machine(deckId: Long) = StudyMachine(
        client = api,
        deckId = deckId,
        nowMs = { System.currentTimeMillis() },
        uuid = { java.util.UUID.randomUUID().toString() },
    )

    /** Answers in the review log; a reschedule is logged too, with no button. */
    private fun answersLogged(): Int =
        onEngine { b -> cards.sumOf { id -> b.getReviewLogs(id).count { it.buttonChosen > 0 } } }

    private suspend fun StudyMachine.gradeAll(rating: String, max: Int = 60): List<Long> {
        val seen = mutableListOf<Long>()
        while (state.value !is StudyState.Finished && seen.size < max) {
            val s = state.value
            if (s is StudyState.ShowingFront) {
                seen += s.card.cardId
                reveal()
            }
            grade(rating)
        }
        return seen
    }

    /**
     * Sets the order the default deck options gather reviews in, as changing it on desktop and
     * syncing would: rslib rebuilds its queue, and another card may now be at the head.
     */
    private fun setReviewOrder(order: ReviewCardOrder) = onEngine { b ->
        val conf = Json.parseToJsonElement(b.getDeckConfigLegacy(1).toStringUtf8()).jsonObject
        val changed = JsonObject(conf + ("reviewOrder" to JsonPrimitive(order.number)))
        b.addOrUpdateDeckConfigLegacy(ByteString.copyFromUtf8(changed.toString()))
    }

    /** Makes the collection [days] older, which moves its today on by as many, whatever the time is. */
    private fun ageCollection(days: Int) = onEngine { b ->
        val before = b.schedTimingToday().daysElapsed
        val sql = "update col set crt = crt - ${days * 86_400}"
        b.runDbCommand(ByteString.copyFromUtf8("""{"kind":"query","sql":"$sql","args":[],"first_row_only":false}"""))
        // rslib only works out the day again when the hour it starts at changes.
        val prefs = b.getPreferences()
        val rollover = prefs.scheduling.rollover
        for (hour in listOf((rollover + 1) % 24, rollover)) {
            b.setPreferences(prefs.toBuilder().setScheduling(prefs.scheduling.toBuilder().setRollover(hour)).build())
        }
        assertEquals(before + days, b.schedTimingToday().daysElapsed)
    }

    private fun StudyMachine.front() = (state.value as StudyState.ShowingFront).card.cardId

    @Test
    fun `opening a deck with nothing due finishes`() = runBlocking {
        val m = machine(seed(reviews = 0, news = 0))
        withTimeout(20_000) { m.start() }
        assertTrue(m.state.value is StudyState.Finished, "was ${m.state.value}")
    }

    @Test
    fun `every card graded Easy is recorded and none comes back`() = runBlocking {
        val m = machine(seed(reviews = 25, news = 5))
        m.start()
        val seen = m.gradeAll("easy")
        assertEquals(30, seen.size)
        assertEquals(seen.distinct(), seen)
        assertEquals(30, answersLogged())
    }

    @Test
    fun `a double tap on a grade answers one card and skips none`() = runBlocking {
        val m = machine(seed(reviews = 15, news = 0))
        m.start()
        m.reveal()
        val driver = Dispatchers.Default.limitedParallelism(1) // as StudyViewModel runs it
        List(2) { launch(driver) { m.grade("easy") } }.joinAll()
        assertEquals(1, answersLogged())

        val seen = m.gradeAll("easy")
        assertEquals(14, seen.size)
        assertEquals(seen.distinct(), seen)
        assertEquals(15, answersLogged())
    }

    // Left open overnight. The states of the card showing count the days since its last
    // review, so they no longer match, though the card itself hasn't changed.
    @Test
    fun `the day rolling over behind the session loses no grades`() = runBlocking {
        ageCollection(days = 10)
        val m = machine(seed(reviews = 15, news = 0))
        m.start()
        m.reveal()

        ageCollection(days = 1)

        m.grade("easy")
        assertEquals(1, answersLogged())
        val seen = m.gradeAll("easy")
        assertEquals(14, seen.size)
        assertEquals(seen.distinct(), seen)
        assertEquals(15, answersLogged())
    }

    @Test
    fun `the queue being rebuilt in another order loses no grades`() = runBlocking {
        val deck = seed(reviews = 15, news = 0)
        setReviewOrder(ReviewCardOrder.REVIEW_CARD_ORDER_ADDED)
        val m = machine(deck)
        m.start()
        assertEquals(cards.first(), m.front())
        m.reveal()

        setReviewOrder(ReviewCardOrder.REVIEW_CARD_ORDER_REVERSE_ADDED)

        // No longer the head of rslib's queue, but it is the card the user just graded.
        m.grade("easy")
        assertEquals(1, answersLogged())
        assertEquals(cards.last(), m.front(), "the session follows the new order")
        val seen = m.gradeAll("easy")
        assertEquals(14, seen.size)
        assertEquals(seen.distinct(), seen)
        assertEquals(15, answersLogged())
    }

    // The other side of taking a grade again: a card that really changed must not get it.
    @Test
    fun `a card reviewed elsewhere meanwhile is not answered twice`() = runBlocking {
        val m = machine(seed(reviews = 3, news = 0))
        m.start()
        m.reveal()
        val showing = (m.state.value as StudyState.ShowingBack).card
        api.answer(listOf(AnswerIn("desktop", showing.cardId, "good", showing.states, 1500, System.currentTimeMillis())))

        m.grade("easy")

        assertEquals(1, answersLogged())
        assertTrue(m.front() != showing.cardId)
    }
}
