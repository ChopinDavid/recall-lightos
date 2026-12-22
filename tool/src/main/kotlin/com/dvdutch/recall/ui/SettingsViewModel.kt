package com.dvdutch.recall.ui

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.lifecycle.viewModelScope
import com.dvdutch.recall.engine.RecallEngine
import com.dvdutch.recall.engine.SyncFailure
import com.dvdutch.recall.prefs.RecallPreferences
import com.dvdutch.recall.prefs.TextSanitizer
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SimpleLightScreen
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class SettingsUiState(
    val endpoint: String = RecallPreferences.DEFAULT_SYNC_ENDPOINT,
    val username: String = "",
    val password: String = "",
    /** The last-login/test status line under the fields (null = nothing yet). */
    val statusLine: String? = null,
    /** The last clean sync time, shown as a relative label; null = never synced. */
    val lastSync: Long? = null,
    val testing: Boolean = false,
)

/**
 * ViewModel for [SettingsScreen]. Sync-era: three fields (endpoint / username /
 * password) persisted to DataStore exactly as weather does, plus a "Test login"
 * action that runs a real `syncLogin` through [RecallEngine]/[SyncController] and
 * reports the outcome via [SettingsMessages].
 */
class SettingsViewModel(
    private val filesDir: File,
    private val dataStore: DataStore<Preferences>,
    // Test seams (default-args keep production call sites unchanged): inject the engine
    // for the "Test login" path (fake controller) and the scope/dispatchers so the
    // coroutine bodies run deterministically without an Android Main dispatcher.
    private val engine: RecallEngine = RecallEngine(filesDir, dataStore),
    // Null in production → resolves to [viewModelScope]; tests pass their own scope.
    injectedScope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) : LightViewModel<Unit>() {

    private val scope: CoroutineScope = injectedScope ?: viewModelScope

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        scope.launch(ioDispatcher) {
            runCatching { loadStoredState() }
        }
    }

    private suspend fun loadStoredState() {
        val prefs = dataStore.data.first()
        val endpoint = prefs[RecallPreferences.SYNC_ENDPOINT] ?: RecallPreferences.DEFAULT_SYNC_ENDPOINT
        val username = prefs[RecallPreferences.SYNC_USERNAME].orEmpty()
        val password = prefs[RecallPreferences.SYNC_PASSWORD].orEmpty()
        val lastSync = prefs[RecallPreferences.LAST_SYNC_MILLIS]
        updateState { it.copy(endpoint = endpoint, username = username, password = password, lastSync = lastSync) }
    }

    private suspend fun updateState(transform: (SettingsUiState) -> SettingsUiState) {
        withContext(mainDispatcher) { _uiState.update(transform) }
    }

    // The SDK editor inserts a newline for the return key and never trims; sanitize
    // at our boundary so a stray return or edge whitespace can't break sync login.
    fun submitEndpoint(raw: CharSequence) =
        submitField(RecallPreferences.SYNC_ENDPOINT, TextSanitizer.sanitizeEndpoint(raw)) { s, v -> s.copy(endpoint = v) }

    fun submitUsername(raw: CharSequence) =
        submitField(RecallPreferences.SYNC_USERNAME, TextSanitizer.sanitizeCredential(raw)) { s, v -> s.copy(username = v) }

    fun submitPassword(raw: CharSequence) =
        submitField(RecallPreferences.SYNC_PASSWORD, TextSanitizer.sanitizeCredential(raw)) { s, v -> s.copy(password = v) }

    private fun submitField(
        key: Preferences.Key<String>,
        value: String,
        apply: (SettingsUiState, String) -> SettingsUiState,
    ) {
        _uiState.update { apply(it, value).copy(statusLine = null) }
        persist(key, value)
    }

    private fun persist(key: Preferences.Key<String>, value: String) {
        scope.launch(ioDispatcher) {
            runCatching { dataStore.edit { prefs -> prefs[key] = value } }
        }
    }

    /**
     * Runs a live `syncLogin` and maps the outcome onto [SettingsMessages]. While it runs the
     * Login row itself reads "testing…" ([SettingsUiState.testing]), so the status line under
     * the fields is cleared rather than saying it a second time; it shows the outcome once
     * the login returns.
     */
    fun testLogin() {
        val state = _uiState.value
        if (state.testing) return
        _uiState.update { it.copy(testing = true, statusLine = null) }
        scope.launch(ioDispatcher) {
            val controller = engine.controller()
            val line = if (!controller.configured) {
                "fill in endpoint, username and password first"
            } else {
                try {
                    controller.login()
                    SettingsMessages.loginOkLine()
                } catch (t: Throwable) {
                    // The same plain-language reasons the study and home screens use
                    // (wrong network, server not answering, rejected credentials).
                    SettingsMessages.loginFailedLine(SyncFailure.classify(t, state.endpoint).loginReason)
                }
            }
            updateState { it.copy(testing = false, statusLine = line) }
        }
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
    }
}
