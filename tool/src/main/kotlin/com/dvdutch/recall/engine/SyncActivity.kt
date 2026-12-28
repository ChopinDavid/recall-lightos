package com.dvdutch.recall.engine

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Whether the app is syncing its collection right now, whoever asked for it: a study session, Home,
 * the hourly job, or first-run. A sync keeps the engine to itself, so anything else that needs the
 * collection waits until it ends, and a screen that is waiting can say why.
 */
class SyncActivity {
    /** How many are running or waiting their turn: a session's last sync can meet the next one's first. */
    private val running = MutableStateFlow(0)

    val active: Flow<Boolean> = running.map { it > 0 }.distinctUntilChanged()

    /** Runs [sync], counting it as activity until it returns or throws. */
    suspend fun <T> during(sync: suspend () -> T): T {
        running.update { it + 1 }
        try {
            return sync()
        } finally {
            running.update { it - 1 }
        }
    }
}
