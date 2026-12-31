package com.dvdutch.recall.ui

import com.dvdutch.recall.api.Deck
import com.dvdutch.recall.prefs.RecallPreferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.dvdutch.recall.engine.MediaSyncTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The deck-list Home screen routing ([RecallHomeViewModel]). Pins the three [load] routes
 * (no collection → NeedsFirstRun; diverged → NeedsAttention; else the flattened deck tree),
 * the error path, and the [toggle] expand/collapse persistence round-trip (which re-filters
 * the cached tree without reopening the collection).
 */
class RecallHomeViewModelTest {

    private fun vm(
        engineFactory: (dir: java.io.File, ds: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>) -> FakeEngine,
        seed: (androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>) -> Unit = {},
        body: (RecallHomeViewModel, FakeEngine, androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>) -> Unit,
    ) = withEnv("home-vm") { dir, _, ds ->
        seed(ds)
        val engine = engineFactory(dir, ds)
        val vm = RecallHomeViewModel(
            filesDir = dir,
            dataStore = ds,
            engine = engine,
            injectedScope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
            mainDispatcher = Dispatchers.Unconfined,
        )
        body(vm, engine, ds)
    }

    private fun deck(id: Long, name: String, new: Int = 0) = Deck(id, name, new = new, learning = 0, review = 0)

    // No collection file → bounce to first-run without opening anything.
    @Test
    fun `load with no collection routes to NeedsFirstRun`() {
        vm({ dir, ds -> FakeEngine(dir, ds, collectionPresent = false) }) { vm, engine, _ ->
            vm.load()
            waitFor(message = { "NeedsFirstRun" }) { vm.uiState.value.mode is HomeMode.NeedsFirstRun }
            assertEquals(0, engine.openCalls, "no open when there's nothing to open")
        }
    }

    // A durable divergence latch on a configured controller → NeedsAttention.
    @Test
    fun `load with a diverged collection routes to NeedsAttention`() {
        vm({ dir, ds ->
            FakeEngine(dir, ds, controller = FakeSyncController(configuredResult = true), durableNeedsAttention = true)
        }) { vm, _, _ ->
            vm.load()
            waitFor(message = { "NeedsAttention" }) { vm.uiState.value.mode is HomeMode.NeedsAttention }
        }
    }

    // A live-flow divergence (not the durable pref) also routes to attention.
    @Test
    fun `load routes to NeedsAttention when only the live controller flow is latched`() {
        val controller = FakeSyncController(configuredResult = true).apply { setNeedsAttentionForTest(true) }
        vm({ dir, ds -> FakeEngine(dir, ds, controller = controller, durableNeedsAttention = false) }) { vm, _, _ ->
            vm.load()
            waitFor(message = { "NeedsAttention" }) { vm.uiState.value.mode is HomeMode.NeedsAttention }
        }
    }

    // Normal case: decks load and flatten into the collapsed-by-default tree (top-level only).
    @Test
    fun `load flattens decks into the visible tree`() {
        val decks = listOf(
            deck(10, "Spanish", new = 3),
            deck(11, "Spanish::Verbs", new = 2), // child, hidden until expanded
            deck(12, "French", new = 1),
        )
        vm({ dir, ds ->
            FakeEngine(dir, ds, controller = FakeSyncController(configuredResult = true), decks = decks)
        }) { vm, _, _ ->
            vm.load()
            waitFor(message = { "Loaded" }) { vm.uiState.value.mode is HomeMode.Loaded }
            val rows = (vm.uiState.value.mode as HomeMode.Loaded).rows
            // Default (empty expanded set) shows only top-level decks; the child is hidden.
            assertEquals(listOf("Spanish", "French"), rows.map { it.label })
            val spanish = rows.first { it.id == 10L }
            assertTrue(spanish.hasChildren, "Spanish has a ::child so it gets the expand glyph")
            assertTrue(!spanish.isExpanded)
        }
    }

    // A load failure surfaces the Error mode with the message.
    @Test
    fun `a load failure routes to Error`() {
        vm({ dir, ds ->
            FakeEngine(dir, ds, controller = FakeSyncController(configuredResult = true)).apply {
                openError = RuntimeException("torn collection")
            }
        }) { vm, _, _ ->
            vm.load()
            waitFor(message = { "Error" }) { vm.uiState.value.mode is HomeMode.Error }
            assertEquals("torn collection", (vm.uiState.value.mode as HomeMode.Error).message)
        }
    }

    // ---- Manual sync (the SYNC bottom-bar action) ----------------------------------------

    // A tap runs the normal sync on the controller seam, shows in-flight (ghosted) while it
    // runs, then on success reloads the deck list and returns to idle.
    @Test
    fun `manual sync runs the controller sync, reloads decks, and clears in-flight on success`() {
        val controller = FakeSyncController(configuredResult = true)
        val firstDecks = listOf(deck(10, "Spanish", new = 1))
        val engine = { dir: java.io.File, ds: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> ->
            object : FakeEngine(dir, ds, controller = controller, decks = firstDecks) {
                var deckCalls = 0
                override suspend fun decks(sync: com.dvdutch.recall.engine.SyncController?): List<Deck> {
                    deckCalls++
                    // After the sync, a new deck has appeared on the server → the reload sees it.
                    return if (deckCalls <= 1) firstDecks else firstDecks + deck(11, "French", new = 2)
                }
            }
        }
        vm(engine) { vm, _, _ ->
            vm.load()
            waitFor(message = { "initial Loaded" }) { vm.uiState.value.mode is HomeMode.Loaded }
            controller.blockNextSync()

            vm.sync()
            waitFor(message = { "in-flight" }) { vm.uiState.value.syncState == SyncState.InFlight }

            controller.releaseSync()
            waitFor(message = { "back to idle" }) { vm.uiState.value.syncState == SyncState.Idle }
            assertEquals(1, controller.syncCalls)
            val rows = (vm.uiState.value.mode as HomeMode.Loaded).rows
            assertEquals(listOf("Spanish", "French"), rows.map { it.label }, "deck list refreshed after sync")
        }
    }

    // A failed sync sets the error line; the next successful sync clears it.
    @Test
    fun `manual sync failure sets the error line, cleared on next success`() {
        val controller = FakeSyncController(configuredResult = true)
        vm({ dir, ds -> FakeEngine(dir, ds, controller = controller, decks = listOf(deck(10, "Spanish", new = 1))) }) { vm, _, _ ->
            vm.load()
            waitFor(message = { "Loaded" }) { vm.uiState.value.mode is HomeMode.Loaded }

            controller.syncResult = com.dvdutch.recall.api.SyncInfo(synced = false, detail = "sync failed: boom")
            vm.sync()
            waitFor(message = { "error line" }) { vm.uiState.value.syncState is SyncState.Failed }

            controller.syncResult = com.dvdutch.recall.api.SyncInfo(synced = true, detail = "ok")
            vm.sync()
            waitFor(message = { "error cleared" }) { vm.uiState.value.syncState == SyncState.Idle }
        }
    }

    // A sync that latches a FULL_* divergence routes Home to NeedsAttention (the AttentionScreen).
    @Test
    fun `manual sync that diverges routes to NeedsAttention`() {
        val controller = FakeSyncController(configuredResult = true).apply {
            syncLatchesAttention = true
            syncResult = com.dvdutch.recall.api.SyncInfo(synced = false, detail = "needs attention: full sync required")
        }
        vm({ dir, ds -> FakeEngine(dir, ds, controller = controller, decks = listOf(deck(10, "Spanish", new = 1))) }) { vm, _, _ ->
            vm.load()
            waitFor(message = { "Loaded" }) { vm.uiState.value.mode is HomeMode.Loaded }

            vm.sync()
            waitFor(message = { "NeedsAttention" }) { vm.uiState.value.mode is HomeMode.NeedsAttention }
        }
    }

    // A tap while a sync is already in-flight is a no-op — no second controller.sync call.
    @Test
    fun `manual sync while in-flight does not fire a second sync`() {
        val controller = FakeSyncController(configuredResult = true)
        vm({ dir, ds -> FakeEngine(dir, ds, controller = controller, decks = listOf(deck(10, "Spanish", new = 1))) }) { vm, _, _ ->
            vm.load()
            waitFor(message = { "Loaded" }) { vm.uiState.value.mode is HomeMode.Loaded }
            controller.blockNextSync()

            vm.sync()
            waitFor(message = { "in-flight" }) { vm.uiState.value.syncState == SyncState.InFlight }
            vm.sync() // second tap while ghosted — must be ignored

            controller.releaseSync()
            waitFor(message = { "idle" }) { vm.uiState.value.syncState == SyncState.Idle }
            assertEquals(1, controller.syncCalls, "the in-flight tap must not fire a second sync")
        }
    }

    // toggle expands a parent: it persists the id and re-filters the cached tree so the
    // child becomes visible — without reopening the collection.
    @Test
    fun `toggle expands a parent, persists the id, and reveals children without reopening`() {
        val decks = listOf(
            deck(10, "Spanish", new = 3),
            deck(11, "Spanish::Verbs", new = 2),
        )
        vm({ dir, ds ->
            FakeEngine(dir, ds, controller = FakeSyncController(configuredResult = true), decks = decks)
        }) { vm, engine, ds ->
            vm.load()
            waitFor(message = { "Loaded" }) { vm.uiState.value.mode is HomeMode.Loaded }
            val openCallsAfterLoad = engine.openCalls

            vm.toggle(10L) // expand Spanish

            waitFor(message = { "child revealed" }) {
                (vm.uiState.value.mode as? HomeMode.Loaded)?.rows?.any { it.label == "Verbs" } == true
            }
            val rows = (vm.uiState.value.mode as HomeMode.Loaded).rows
            assertEquals(listOf("Spanish", "Verbs"), rows.map { it.label })
            assertTrue(rows.first { it.id == 10L }.isExpanded)
            assertEquals(openCallsAfterLoad, engine.openCalls, "toggle must NOT reopen the collection")

            // The expanded id was persisted.
            val persisted = runBlocking { ds.data.first() }[RecallPreferences.EXPANDED_DECK_IDS]
            assertEquals(setOf("10"), persisted)

            // Toggling again collapses and removes the id.
            vm.toggle(10L)
            waitFor(message = { "collapsed" }) {
                (vm.uiState.value.mode as? HomeMode.Loaded)?.rows?.none { it.label == "Verbs" } == true
            }
            val after = runBlocking { ds.data.first() }[RecallPreferences.EXPANDED_DECK_IDS]
            assertTrue(after.isNullOrEmpty(), "collapse removes the id, was $after")
        }
    }

    // Why the decks aren't here yet, once a sync has run long enough to be the reason.
    @Test
    fun `Home knows when a sync is holding up its decks`() {
        val activity = MutableStateFlow(false)
        vm({ dir, ds -> object : FakeEngine(dir, ds) { override val syncing = activity } }) { vm, _, _ ->
            assertEquals(false, vm.syncRunning.value)
            activity.value = true
            assertEquals(false, vm.syncRunning.value, "a sync that's over in a moment isn't worth a line")
            waitFor(timeoutMs = SYNC_LINE_DELAY_MS + 3_000, message = { "sync mentioned" }) { vm.syncRunning.value }
            activity.value = false
            waitFor(message = { "sync over" }) { !vm.syncRunning.value }
        }
    }

    // Home's "downloading images and audio" line follows the app's media tracker, once a
    // media sync has run long enough to be worth a line (see MEDIA_LINE_DELAY_MS).
    @Test
    fun `Home says media is downloading while a media sync runs`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val running = AtomicBoolean(true)
        val tracker = MediaSyncTracker(isActive = { running.get() }, scope = scope, pollMillis = 20)
        vm({ dir, ds -> object : FakeEngine(dir, ds) { override val mediaTracker: MediaSyncTracker = tracker } }) { vm, _, _ ->
            val seen = Collections.synchronizedList(mutableListOf<Boolean>())
            val job = scope.launch { vm.mediaDownloading.collect { seen.add(it) } }
            waitFor(message = { "starts false" }) { seen.toList() == listOf(false) }

            tracker.watch()
            waitFor(timeoutMs = MEDIA_LINE_DELAY_MS + 3_000, message = { "line shown" }) { seen.lastOrNull() == true }
            running.set(false)
            waitFor(message = { "line cleared" }) { seen.lastOrNull() == false }
            job.cancel()
        }
        scope.cancel()
    }

    // ---- Coming back to Home while a sync still has the engine --------------------------

    /** An engine whose deck reads wait for [ready], and which notes what may cut a sync short. */
    private class BusyEngine(
        dir: java.io.File,
        ds: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>,
        controller: FakeSyncController,
        var current: List<Deck>,
    ) : FakeEngine(dir, ds, controller = controller) {
        @Volatile var ready = kotlinx.coroutines.CompletableDeferred(Unit)
        val impatientLoads = java.util.concurrent.atomic.AtomicInteger()

        override suspend fun decks(sync: com.dvdutch.recall.engine.SyncController?): List<Deck> {
            ready.await()
            return current
        }

        override suspend fun <T> withoutWaitingOnSync(block: suspend () -> T): T {
            impatientLoads.incrementAndGet()
            return super.withoutWaitingOnSync(block)
        }
    }

    private fun labels(vm: RecallHomeViewModel) = (vm.uiState.value.mode as? HomeMode.Loaded)?.rows?.map { it.label }

    @Test
    fun `coming back to Home keeps the decks on screen until the new ones are in`() {
        vm({ dir, ds -> BusyEngine(dir, ds, FakeSyncController(configuredResult = true), listOf(deck(10, "Spanish"))) }) { vm, engine, _ ->
            engine as BusyEngine
            vm.load()
            waitFor(message = { "Loaded" }) { labels(vm) == listOf("Spanish") }

            engine.ready = kotlinx.coroutines.CompletableDeferred()
            engine.current = listOf(deck(10, "Spanish"), deck(12, "French"))
            vm.load()
            assertEquals(listOf("Spanish"), labels(vm), "the list must not give way to an ellipsis")

            engine.ready.complete(Unit)
            waitFor(message = { "the new decks" }) { labels(vm) == listOf("Spanish", "French") }
        }
    }

    @Test
    fun `with nothing to show yet Home is loading`() {
        vm({ dir, ds -> BusyEngine(dir, ds, FakeSyncController(configuredResult = true), listOf(deck(10, "Spanish"))) }) { vm, engine, _ ->
            engine as BusyEngine
            engine.ready = kotlinx.coroutines.CompletableDeferred()
            vm.load()
            assertEquals(HomeMode.Loading, vm.uiState.value.mode)
            engine.ready.complete(Unit)
            waitFor(message = { "Loaded" }) { labels(vm) == listOf("Spanish") }
        }
    }

    @Test
    fun `Home doesn't wait out a stalled sync, unless it's the one the user started`() {
        val controller = FakeSyncController(configuredResult = true)
        vm({ dir, ds -> BusyEngine(dir, ds, controller, listOf(deck(10, "Spanish"))) }) { vm, engine, _ ->
            engine as BusyEngine
            vm.load()
            waitFor(message = { "Loaded" }) { labels(vm) == listOf("Spanish") }
            assertEquals(1, engine.impatientLoads.get())

            controller.blockNextSync()
            vm.sync()
            waitFor(message = { "in-flight" }) { vm.uiState.value.syncState == SyncState.InFlight }
            vm.load()
            assertEquals(1, engine.impatientLoads.get(), "redrawing the list must not cut the user's own sync short")
            controller.releaseSync()
            waitFor(message = { "back to idle" }) { vm.uiState.value.syncState == SyncState.Idle }
        }
    }
}
