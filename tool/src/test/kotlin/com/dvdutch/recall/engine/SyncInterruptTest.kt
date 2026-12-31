package com.dvdutch.recall.engine

import anki.notes.Note
import anki.search.SortOrder
import com.dvdutch.recall.api.AnswerIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import net.ankiweb.rsdroid.Backend
import net.ankiweb.rsdroid.testing.RustBackendLoader
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Studying while the sync server has stopped answering, on the real engine: rslib's own client
 * holds the collection for 30 s then, and a grade used to wait all of it out.
 */
class SyncInterruptTest {

    private lateinit var tmpDir: Path
    private val closeables = mutableListOf<AutoCloseable>()

    @BeforeTest
    fun setUp() {
        EngineHolder.nativeLoader = { RustBackendLoader.ensureSetup() }
        tmpDir = Files.createTempDirectory("recall-sync-interrupt")
        val colPath = tmpDir.resolve("collection.anki2").toString()
        runBlocking { withContext(EngineHolder.lane) { EngineHolder.openCollection(colPath) } }
    }

    @AfterTest
    fun tearDown() {
        closeables.forEach { it.close() }
        runBlocking { withContext(EngineHolder.lane) { EngineHolder.closeCollection() } }
        tmpDir.toFile().deleteRecursively()
    }

    /** A server on loopback that hands every connection, numbered from 1, to [serve]. */
    private inner class FakeServer(private val serve: (connection: Int, socket: Socket) -> Unit) : AutoCloseable {
        private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        private val sockets = CopyOnWriteArrayList<Socket>()
        val endpoint = "http://127.0.0.1:${listener.localPort}/"

        init {
            closeables += this
            thread(isDaemon = true) {
                while (!listener.isClosed) {
                    val socket = runCatching { listener.accept() }.getOrNull() ?: break
                    sockets += socket
                    val n = sockets.size
                    thread(isDaemon = true) { runCatching { serve(n, socket) } }
                }
            }
        }

        override fun close() {
            listener.close()
            sockets.forEach { runCatching { it.close() } }
        }
    }

    private fun controller(endpoint: String, user: String = "user", password: String = "pass") =
        SyncController(SyncConfig(endpoint, user, password), EngineHolder, reachable = { true })

    private fun seedCard(): Long = runBlocking {
        withContext(EngineHolder.lane) {
            val backend: Backend = EngineHolder.backend()
            val note = Note.newBuilder().setNotetypeId(backend.getNotetypeIdByName("Basic")).addFields("q").addFields("a").build()
            backend.addNote(note, 1L)
            backend.searchCards("", SortOrder.getDefaultInstance()).last()
        }
    }

    private fun reviews(cardId: Long): Int = runBlocking {
        withContext(EngineHolder.lane) { EngineHolder.backend().getReviewLogs(cardId).count { it.buttonChosen > 0 } }
    }

    /** Fetches the card due and grades it Good, returning the status and how long the grade took. */
    private suspend fun grade(api: LocalEngineApi, during: suspend () -> Unit): Pair<String, Long> {
        val card = api.queue(1).cards.single()
        during()
        val started = System.nanoTime()
        val answer = AnswerIn("u1", card.cardId, "good", card.states, msTaken = 1_000, answeredAt = System.currentTimeMillis())
        val status = api.answer(listOf(answer)).single().status
        return status to (System.nanoTime() - started) / 1_000_000
    }

    @Test
    fun `a grade doesn't wait out a sync whose server went silent`() = runBlocking {
        val card = seedCard()
        val silent = FakeServer { _, socket -> while (socket.getInputStream().read() >= 0) Unit }
        val sync = controller(silent.endpoint)
        val api = LocalEngineApi(EngineHolder, sync)
        val syncing = async(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) { sync.sync(media = false) }

        val (status, took) = grade(api) { syncing.start(); delay(500) }

        assertEquals("applied", status)
        assertTrue(took < 5_000, "the grade took $took ms")
        assertEquals(1, reviews(card), "the review is recorded")
        val info = syncing.await()
        assertFalse(info.synced)
        assertEquals(SyncFailure.CutShort.syncDetail, info.detail)
        assertFalse(sync.needsAttention.value, "a sync cut short is no reason for a full one")
    }

    @Test
    fun `a deck opens in seconds when the server goes silent, on the cards that are here`() = runBlocking {
        seedCard()
        val silent = FakeServer { _, socket -> while (socket.getInputStream().read() >= 0) Unit }
        val api = LocalEngineApi(EngineHolder, controller(silent.endpoint))
        val started = System.nanoTime()
        val session = api.studyStart(1L)
        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(took < 10_000, "the deck took $took ms to open")
        assertEquals(1, session.counts.new)
        assertEquals(SyncFailure.CutShort.syncDetail, session.sync.detail)
        assertEquals(1, api.queue(1).cards.size)
    }

    @Test
    fun `a sync left over from before doesn't add to the wait`() = runBlocking {
        seedCard()
        val silent = FakeServer { _, socket -> while (socket.getInputStream().read() >= 0) Unit }
        val sync = controller(silent.endpoint)
        val leftOver = List(2) { async(Dispatchers.IO) { controller(silent.endpoint).sync(media = false) } }
        delay(500)
        val started = System.nanoTime()
        LocalEngineApi(EngineHolder, sync).studyStart(1L)
        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(took < 10_000, "the deck took $took ms to open behind two stalled syncs")
        leftOver.forEach { assertFalse(it.await().synced) }
    }

    @Test
    fun `each sync opens a connection of its own`() = runBlocking {
        // The phone may have slept since the last one, and the connection kept from it be dead.
        val asked = CopyOnWriteArrayList<Int>()
        val server = FakeServer { connection, socket ->
            val input = socket.getInputStream().buffered()
            while (readRequest(input)) {
                asked += connection
                // Refused, politely: the connection stays open for the next request.
                socket.getOutputStream().write("HTTP/1.1 403 Forbidden\r\ncontent-length: 0\r\n\r\n".toByteArray())
            }
        }
        val sync = controller(server.endpoint)
        repeat(3) { assertFalse(sync.sync(media = false).synced) }
        assertEquals(asked.toList().distinct(), asked.toList(), "a connection was used again")
        assertEquals(3, asked.size)
    }

    @Test
    fun `reviews from a sync cut short go up with the next one`() {
        val server = ThrowawaySyncServer.start().also { closeables += AutoCloseable(it::close) }
        val card = seedCard()
        // Passes everything on to the server, until it's told to go silent.
        var silent = false
        val port = java.net.URI(server.endpoint).port
        val relay = FakeServer { _, client ->
            Socket("127.0.0.1", port).use { upstream ->
                thread(isDaemon = true) { runCatching { upstream.getInputStream().copyTo(client.getOutputStream()) } }
                val buffer = ByteArray(8192)
                while (true) {
                    val n = client.getInputStream().read(buffer)
                    if (n < 0) break
                    if (!silent) upstream.getOutputStream().write(buffer, 0, n)
                }
            }
        }
        val sync = controller(relay.endpoint, ThrowawaySyncServer.USER, ThrowawaySyncServer.PW)
        val api = LocalEngineApi(EngineHolder, sync)
        runBlocking {
            sync.fullSync(upload = true)
            assertTrue(sync.sync(media = false).synced)

            silent = true
            val syncing = async(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) { sync.sync(media = false) }
            val (status, took) = grade(api) { syncing.start(); delay(500) }
            assertEquals("applied", status)
            assertTrue(took < 5_000, "the grade took $took ms")
            assertFalse(syncing.await().synced)

            silent = false
            val next = sync.sync(media = false)
            assertTrue(next.synced, next.detail)
            assertFalse(sync.needsAttention.value)
            assertEquals(1, reviews(card))

            // Another device sees it.
            val other = Files.createTempDirectory("recall-sync-other")
            closeables += AutoCloseable { other.toFile().deleteRecursively() }
            withContext(EngineHolder.lane) { EngineHolder.openCollection(other.resolve("collection.anki2").toString()) }
            controller(server.endpoint, ThrowawaySyncServer.USER, ThrowawaySyncServer.PW).fullSync(upload = false)
            assertEquals(1, reviews(card), "the review never reached the server")
        }
    }

    /** Reads one HTTP/1.1 request to its end; false when the connection is over. */
    private fun readRequest(input: InputStream): Boolean {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) return false
            head.append(b.toChar())
        }
        val length = Regex("(?i)content-length: *(\\d+)").find(head)?.groupValues?.get(1)?.toInt()
        if (length != null) {
            input.readNBytes(length)
        } else if (head.contains("chunked", ignoreCase = true)) {
            while (true) {
                val size = generateSequence { input.read().toChar() }.takeWhile { it != '\n' }.joinToString("").trim().toInt(16)
                input.readNBytes(size + 2)
                if (size == 0) break
            }
        }
        return true
    }
}
