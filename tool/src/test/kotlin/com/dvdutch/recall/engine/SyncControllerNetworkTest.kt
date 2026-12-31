package com.dvdutch.recall.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.ankiweb.rsdroid.testing.RustBackendLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sync against a server that isn't there. Unlike [SyncControllerTest] this needs no
 * throwaway sync server, so it runs everywhere (CI included): it pins that the real
 * backend raises its network error for an unreachable endpoint, which is what lets
 * [SyncFailure] explain the failure instead of showing rslib's raw text, and that a
 * server that never answers is given up on in seconds ([serverAnswers]) rather than after
 * rslib's 30 s stall timeout.
 */
class SyncControllerNetworkTest {

    private lateinit var tmpDir: Path

    @BeforeTest
    fun setUp() {
        EngineHolder.nativeLoader = { RustBackendLoader.ensureSetup() }
        tmpDir = Files.createTempDirectory("recall-sync-net")
        val colPath = tmpDir.resolve("collection.anki2").toString()
        runBlocking { withContext(EngineHolder.lane) { EngineHolder.openCollection(colPath) } }
    }

    @AfterTest
    fun tearDown() {
        runBlocking { withContext(EngineHolder.lane) { EngineHolder.closeCollection() } }
        tmpDir.toFile().deleteRecursively()
    }

    @Test
    fun `an unreachable server is explained, not shown as a raw error`() {
        // Port 1 on loopback refuses immediately; nothing listens there.
        val config = SyncConfig("http://127.0.0.1:1/", "user", "pass")
        // Past the reachability check, so rslib's own client meets the refusal.
        val controller = SyncController(
            config,
            EngineHolder,
            networks = { listOf(LocalNetwork(0x0A00020F, 24)) },
            reachable = { true },
        )
        val info = runBlocking { controller.sync(media = false) }
        assertFalse(info.synced)
        assertEquals(SyncFailure.ServerUnreachable("127.0.0.1:1").syncDetail, info.detail)
    }

    @Test
    fun `a server that never answers is given up on in seconds`() {
        // 192.0.2.1 is TEST-NET-1: nothing there answers, so a connect just waits. Without
        // the reachability check rslib would sit on it for its 30 s stall timeout.
        val config = SyncConfig("http://192.0.2.1:8080/", "user", "pass")
        val controller = SyncController(config, EngineHolder, networks = { listOf(LocalNetwork(0x0A00020F, 24)) })
        val started = System.nanoTime()
        val info = runBlocking { controller.sync(media = false) }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertFalse(info.synced)
        assertEquals(SyncFailure.ServerUnreachable("192.0.2.1:8080").syncDetail, info.detail)
        assertTrue(elapsedMs < 10_000, "an unreachable server held the sync for $elapsedMs ms")
    }

    @Test
    fun `a sync to a server that doesn't answer skips the engine and explains why`() {
        val asked = mutableListOf<String>()
        val config = SyncConfig("http://192.168.1.20:8080/", "user", "pass")
        val controller = SyncController(
            config,
            EngineHolder,
            // The phone is on another network than the server's.
            networks = { listOf(LocalNetwork(0x0A00020F, 24)) },
            reachable = { asked += it; false },
        )
        val info = runBlocking { controller.sync(media = true) }
        assertEquals(listOf("http://192.168.1.20:8080/"), asked)
        assertFalse(info.synced)
        assertEquals(SyncFailure.NotOnServerNetwork("192.168.1.20").syncDetail, info.detail)
        assertFalse(controller.needsAttention.value)
        assertNull(controller.lastSync.value)
    }

    @Test
    fun `a login to a server that doesn't answer fails at once with a network reason`() {
        val config = SyncConfig("http://192.168.1.20:8080/", "user", "pass")
        val networks = { listOf(LocalNetwork(0xC0A8010A.toInt(), 24)) } // on the server's subnet
        val controller = SyncController(config, EngineHolder, networks = networks, reachable = { false })
        val error = assertFailsWith<SyncServerUnreachableException> { runBlocking { controller.login() } }
        assertEquals(
            SyncFailure.NoAnswerOnNetwork("192.168.1.20:8080"),
            SyncFailure.classify(error, config.endpoint, networks),
        )
        assertNull(controller.cachedAuthForTest())
    }

    @Test
    fun `every exchange with the server shows as a sync, from waiting its turn until it fails`() {
        val controller = SyncController(
            SyncConfig("http://127.0.0.1:1/", "user", "pass"),
            EngineHolder,
            collectionFile = { tmpDir.resolve("collection.anki2").toFile() },
            networks = { emptyList() },
            reachable = { true },
        )
        val exchanges = mapOf<String, suspend () -> Any>(
            "sync" to { controller.sync(media = false) },
            "login" to { controller.login() },
            "media sync" to { controller.startMediaSync() },
            "full sync" to { controller.fullSync(upload = true) },
            "full download" to { controller.fullDownload(force = false) },
        )
        for ((name, exchange) in exchanges) runBlocking {
            val active = EngineHolder.syncActivity.active
            assertFalse(active.first(), "nothing is syncing before the $name")
            val engineBusy = CountDownLatch(1)
            val busy = launch(EngineHolder.lane) { engineBusy.await() }
            val running = launch(Dispatchers.IO) { runCatching { exchange() } }
            withTimeout(5_000) { active.first { it } }
            engineBusy.countDown()
            joinAll(busy, running)
            assertFalse(active.first(), "the $name is over")
        }
    }
}
