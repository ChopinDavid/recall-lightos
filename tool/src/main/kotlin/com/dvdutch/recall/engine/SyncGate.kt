package com.dvdutch.recall.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.TimeSource

/**
 * How long a grade, or anything else done in the middle of studying, waits for a sync that has
 * the engine before cutting it short. Most syncs are over well within this.
 */
internal const val SESSION_PATIENCE_MS = 1_000L

/**
 * How long opening a deck, or Home's deck list, waits for a sync before going on without it.
 * Longer than [SESSION_PATIENCE_MS]: here a sync is worth some waiting, for it may bring reviews
 * from another device, or be the one taking the last session's to the server.
 */
internal const val OPEN_PATIENCE_MS = 5_000L

/**
 * How long a sync can go on before anyone who needs the engine cuts it short at once. In real
 * time, unlike rslib's own timeout, whose clock stands still while the phone sleeps: a sync that
 * was cut off by the phone going to sleep is long past this when it wakes.
 */
internal const val SYNC_STALLED_MS = 10_000L

/** How often a waiting caller looks whether it's time to cut the sync short. */
private const val CHECK_EVERY_MS = 100L

/**
 * Lets someone who is waiting for the engine cut a normal sync short.
 *
 * rslib holds the collection, and [EngineHolder.lane] with it, for the whole of a sync. When the
 * server stops answering partway, that lasts until its 30 s stall timeout. Studying never needs
 * the server, so it doesn't have to wait: rslib stops the sync and rolls it back, and the next
 * one brings the same changes.
 *
 * Only a sync started through [running] is ever stopped. rslib's abort would also stop a full
 * upload or download, which has to be left to finish.
 */
class SyncGate(
    /** Stops the network exchange rslib is in, if any. Called off the lane; it must not block. */
    private val abort: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    /** When the sync now running began, or null when there is none. Guarded by [lock]. */
    private var startedAt: Long? = null

    /** Runs [sync], a normal sync, on the lane, letting those who wait for the lane stop it. */
    fun <T> running(sync: () -> T): T {
        synchronized(lock) { startedAt = now() }
        try {
            return sync()
        } finally {
            // Under the lock, so an abort can't land on whatever the engine does next.
            synchronized(lock) { startedAt = null }
        }
    }

    /**
     * Runs [block], which needs the engine, and stops any sync that keeps it waiting: after
     * [patienceMs], or at once if the sync has been going for [SYNC_STALLED_MS].
     */
    suspend fun <T> withPatience(patienceMs: Long, block: suspend () -> T): T = coroutineScope {
        val watch = launch(Dispatchers.IO) {
            val waiting = TimeSource.Monotonic.markNow()
            // Again and again, not once: several syncs may be queued ahead, and a sync between
            // its login and the exchange itself has nothing to stop yet.
            while (isActive) {
                stopSync(patienceGone = waiting.elapsedNow().inWholeMilliseconds >= patienceMs)
                delay(CHECK_EVERY_MS)
            }
        }
        try {
            block()
        } finally {
            watch.cancel()
        }
    }

    private fun stopSync(patienceGone: Boolean) = synchronized(lock) {
        val began = startedAt ?: return
        if (patienceGone || now() - began >= SYNC_STALLED_MS) runCatching(abort)
    }
}
