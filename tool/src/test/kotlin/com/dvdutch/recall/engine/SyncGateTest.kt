package com.dvdutch.recall.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** When a sync is cut short for someone waiting on the engine, and when it's left alone ([SyncGate]). */
class SyncGateTest {

    /** A gate over a stand-in sync, which holds its thread until it's aborted. */
    private class Lab {
        val clock = AtomicLong(1_000_000)
        val aborts = AtomicInteger()
        @Volatile var stopped = CountDownLatch(1)
        val gate = SyncGate(abort = { aborts.incrementAndGet(); stopped.countDown() }, now = clock::get)

        /** Runs a sync that never gets an answer; true once it was stopped. */
        fun stalledSync(): Boolean = gate.running { stopped.await(10, TimeUnit.SECONDS) }
    }

    private fun millis(block: () -> Unit): Long {
        val started = System.nanoTime()
        block()
        return (System.nanoTime() - started) / 1_000_000
    }

    @Test
    fun `a stalled sync is stopped once the caller has waited long enough`() = runBlocking {
        val lab = Lab()
        val sync = async(Dispatchers.IO) { lab.stalledSync() }
        val waited = millis { runBlocking { lab.gate.withPatience(300) { assertTrue(sync.await(), "the sync was never stopped") } } }
        assertTrue(waited in 250..3_000, "waited $waited ms")
    }

    @Test
    fun `a sync that has gone on since before the phone slept is stopped at once`() = runBlocking {
        val lab = Lab()
        val sync = async(Dispatchers.IO) { lab.stalledSync() }
        delay(100)
        lab.clock.addAndGet(3 * 60 * 60 * 1000L)
        val waited = millis { runBlocking { lab.gate.withPatience(60_000) { assertTrue(sync.await()) } } }
        assertTrue(waited < 3_000, "waited $waited ms for a sync three hours old")
    }

    @Test
    fun `a sync that finishes in time is left alone`() = runBlocking {
        val lab = Lab()
        val sync = async(Dispatchers.IO) { lab.gate.running { Thread.sleep(200); "synced" } }
        assertEquals("synced", lab.gate.withPatience(5_000) { sync.await() })
        assertEquals(0, lab.aborts.get())
    }

    @Test
    fun `nobody waiting, nothing stopped`() = runBlocking {
        val lab = Lab()
        lab.gate.withPatience(0) { delay(50) } // an earlier caller, long done
        lab.gate.running { Thread.sleep(400) }
        assertEquals(0, lab.aborts.get())
    }

    @Test
    fun `whatever else has the engine is never stopped`() = runBlocking {
        val lab = Lab()
        // A full download, say: not run through the gate.
        lab.gate.withPatience(0) { delay(400) }
        assertEquals(0, lab.aborts.get())
    }

    @Test
    fun `every sync queued ahead of the caller is stopped`() = runBlocking {
        val lab = Lab()
        val syncs = async(Dispatchers.IO) {
            (1..3).map { lab.stopped = CountDownLatch(1); lab.stalledSync() }
        }
        val waited = millis { runBlocking { lab.gate.withPatience(200) { assertEquals(listOf(true, true, true), syncs.await()) } } }
        assertTrue(waited < 5_000, "waited $waited ms")
    }

    @Test
    fun `an abort that fails doesn't reach the caller`() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val gate = SyncGate(abort = { release.complete(Unit); error("no") })
        val sync = launch(Dispatchers.IO) { gate.running { runBlocking { release.await() } } }
        assertEquals("ok", gate.withPatience(100) { sync.join(); "ok" })
    }
}
