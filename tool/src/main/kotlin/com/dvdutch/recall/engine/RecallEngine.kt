package com.dvdutch.recall.engine

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.dvdutch.recall.prefs.RecallPreferences
import com.dvdutch.recall.prefs.RecallStorage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The single place the app assembles the on-device engine stack from persisted
 * config + storage: it reads the sync [SyncConfig] out of DataStore, resolves the
 * collection path via [RecallStorage], opens the collection on [EngineHolder.lane],
 * and hands back a wired [SyncController] and a [com.dvdutch.recall.engine.LocalEngineApi].
 *
 * Every screen/ViewModel that needs the engine (Home, Study, first-run, attention,
 * the periodic job) resolves it through here so there is exactly one collection-path
 * and one sync-config convention across the app.
 */
open class RecallEngine(
    private val filesDir: File,
    private val dataStore: DataStore<Preferences>,
    private val holder: EngineHolder = EngineHolder,
) {

    open val storage: RecallStorage = RecallStorage(filesDir)

    /** The app-wide follower of background media syncs (see [MediaSyncTracker]). */
    open val mediaTracker: MediaSyncTracker get() = MediaSyncTracker.shared

    /** Whether a sync is under way anywhere in the app (see [SyncActivity]). */
    open val syncing: Flow<Boolean> get() = holder.syncActivity.active

    /** Reads the persisted sync config; blank fields make the controller unconfigured. */
    open suspend fun syncConfig(): SyncConfig {
        val prefs = dataStore.data.first()
        return SyncConfig(
            endpoint = prefs[RecallPreferences.SYNC_ENDPOINT] ?: RecallPreferences.DEFAULT_SYNC_ENDPOINT,
            username = prefs[RecallPreferences.SYNC_USERNAME].orEmpty(),
            password = prefs[RecallPreferences.SYNC_PASSWORD].orEmpty(),
        )
    }

    /**
     * A [SyncController] built from the persisted config (unconfigured if fields are blank),
     * wired to persist its needs-attention latch to DataStore. The durable pref outlives the
     * controller instance, so Home can still route to attention after the session that latched
     * the divergence is long gone.
     */
    open suspend fun controller(): SyncController =
        SyncController(
            syncConfig(),
            holder,
            persistNeedsAttention = ::writeNeedsAttention,
            persistLastSync = ::writeLastSync,
            // The collection file for the empty-server download guard: a guarded
            // fullDownload backs this up before the transfer so a wipe-to-empty (or a
            // mid-transfer failure) rolls back instead of silently erasing the phone.
            collectionFile = { storage.collectionFile },
            onMediaSyncStarted = { mediaTracker.watch() },
        )

    /** The durable "collections have diverged" latch (defaults false when never written). */
    open suspend fun needsAttention(): Boolean =
        dataStore.data.first()[RecallPreferences.NEEDS_ATTENTION] ?: false

    private suspend fun writeNeedsAttention(value: Boolean) {
        dataStore.edit { it[RecallPreferences.NEEDS_ATTENTION] = value }
    }

    private suspend fun writeLastSync(millis: Long) {
        dataStore.edit { it[RecallPreferences.LAST_SYNC_MILLIS] = millis }
    }

    /**
     * Opens the on-device collection (creating its directory if needed) on the engine
     * lane, so subsequent engine calls have a live collection. Idempotent — reopening
     * the same path is a no-op in [EngineHolder.openCollection]. Returns the path opened.
     */
    open suspend fun openCollection(): String {
        val path = storage.ensureCollectionDir()
        withContext(holder.lane) {
            // Journaling recovery BEFORE the first open: an orphaned `.guard-backup` means
            // the download guard's roll-back was interrupted (crash/kill/OOM mid-copy),
            // leaving the collection half-overwritten. Recover from the backup — the last
            // known-good pre-download state — so the backend never opens a torn file
            // (finding #2). Only when the collection isn't open yet in this process: an
            // interrupted restore is always left by an EARLIER run, while a backup seen with
            // the collection open belongs to a guarded download in progress right now (e.g.
            // the hourly sync opening the collection mid-download) and must not be "recovered"
            // over the live file. Checked on the lane, so it can't race an open or close.
            if (!holder.collectionOpen) GuardBackupRecovery.recover(storage.collectionFile)
            holder.openCollection(path)
        }
        return path
    }

    /**
     * Runs [block], which gets something from the engine for the user to look at, without letting
     * a sync hold it up for longer than [OPEN_PATIENCE_MS] in all ([SyncGate]).
     */
    open suspend fun <T> withoutWaitingOnSync(block: suspend () -> T): T =
        holder.syncGate.withPatience(OPEN_PATIENCE_MS, block)

    /**
     * Builds a [LocalEngineApi] over the open collection with the given [sync]
     * controller and a best-effort backup folder under storage. Callers must have
     * called [openCollection] first.
     */
    open fun api(sync: SyncController?): LocalEngineApi =
        LocalEngineApi(holder, sync, backupFolder = storage.collectionDir.absolutePath)

    /**
     * The flattened due deck tree over the open collection, via [api]/[LocalEngineApi.decks].
     * A thin seam so the Home ViewModel's tree routing is unit-testable against a fake engine
     * without going through the concrete [LocalEngineApi] (its return type). Callers must have
     * called [openCollection] first.
     */
    open suspend fun decks(sync: SyncController?): List<com.dvdutch.recall.api.Deck> =
        api(sync).decks()

    /**
     * The number of cards in the open collection, for the needs-attention screen's
     * concrete-consequence copy ("…deletes N cards…"). An empty search string matches
     * every card, so `searchCards("")` returns all card ids; we only need its size and
     * the sort order is irrelevant (unsorted default). Cheap — one rslib query, no
     * render — and lane-confined like every other engine touch. Callers must have called
     * [openCollection] first.
     */
    open suspend fun localCardCount(): Int = withContext(holder.lane) {
        holder.backend().searchCards("", anki.search.SortOrder.getDefaultInstance()).size
    }
}
