package com.dvdutch.recall.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [SyncActivity] is on from the start of the first sync to the end of the last one. */
class SyncActivityTest {

    private val activity = SyncActivity()

    @Test
    fun `it lasts until the last of several syncs is over`() = runBlocking {
        assertFalse(activity.active.first())
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        val a = async(start = CoroutineStart.UNDISPATCHED) { activity.during { first.await() } }
        val b = async(start = CoroutineStart.UNDISPATCHED) { activity.during { second.await() } }
        assertTrue(activity.active.first())

        first.complete("a")
        assertEquals("a", a.await())
        assertTrue(activity.active.first(), "the second one is still going")

        second.complete("b")
        assertEquals("b", b.await())
        assertFalse(activity.active.first())
    }

    @Test
    fun `a sync that fails or is cancelled is over too`() = runBlocking {
        assertFailsWith<IllegalStateException> { activity.during { error("no answer") } }
        assertFalse(activity.active.first())

        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { activity.during { CompletableDeferred<Unit>().await() } }
        assertTrue(activity.active.first())
        cancelled.cancel()
        runCatching { cancelled.await() }
        assertFalse(activity.active.first())
    }
}
