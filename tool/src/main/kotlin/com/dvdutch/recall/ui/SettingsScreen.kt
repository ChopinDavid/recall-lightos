package com.dvdutch.recall.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp

/**
 * Recall settings, sync-era: the sync endpoint, username and password (masked),
 * a "Test login" action that runs a real `syncLogin` and reports the outcome via
 * [SettingsMessages], a last-sync line, and the dev row into the render gallery.
 * Mirrors the weather example's Screen/ViewModel pairing; text entry goes through the
 * SDK's [editText], opened straight from the row tap.
 *
 * The initial screen is [RecallHomeScreen]; Settings is reached from there via the
 * gear row.
 */
class SettingsScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, SettingsViewModel>(sealedActivity) {

    override val viewModelClass: Class<SettingsViewModel>
        get() = SettingsViewModel::class.java

    override fun createViewModel(): SettingsViewModel =
        SettingsViewModel(lightContext.filesDir, lightContext.dataStore)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.uiState.collectAsState()

        LightTheme(colors = themeColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                SettingsMain(
                    endpoint = state.endpoint,
                    username = state.username,
                    password = state.password,
                    statusLine = state.statusLine,
                    lastSync = state.lastSync,
                    testing = state.testing,
                    onBack = { goBack() },
                    onEditEndpoint = {
                        editField("Sync endpoint", state.endpoint, viewModel::submitEndpoint)
                    },
                    onEditUsername = {
                        editField("Sync username", state.username, viewModel::submitUsername)
                    },
                    onEditPassword = {
                        editField("Sync password", state.password, viewModel::submitPassword)
                    },
                    onTestLogin = viewModel::testLogin,
                    onOpenGallery = { navigateTo(::GalleryScreen) },
                    onOpenHelp = { navigateTo(::SyncSetupScreen) },
                )
            }
        }
    }

    /**
     * Opens the SDK's text entry for one field, straight from the row tap. LightOS sends the
     * user to the system keyboard when there is one and otherwise shows the embedded editor.
     */
    private fun editField(title: String, current: String, onSubmit: (CharSequence) -> Unit) {
        editText(
            title = title,
            text = current,
            // SDK 0.4.x capitalizes by default; the 0.2.0 editor never did, and URLs and
            // credentials are case-sensitive, so keep typing exactly as entered.
            autoCapitalize = false,
            submitIcon = LightIcons.ACCEPT,
        ) { result ->
            if (result is LightTextEditResult.Submitted) onSubmit(result.text)
        }
    }
}

@Composable
private fun SettingsMain(
    endpoint: String,
    username: String,
    password: String,
    statusLine: String?,
    lastSync: Long?,
    testing: Boolean,
    onBack: () -> Unit,
    onEditEndpoint: () -> Unit,
    onEditUsername: () -> Unit,
    onEditPassword: () -> Unit,
    onTestLogin: () -> Unit,
    onOpenGallery: () -> Unit,
    onOpenHelp: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        LightTopBar(
            leftButton = LightBarButton.LightIcon(
                icon = LightIcons.BACK,
                onClick = onBack,
            ),
            center = LightTopBarCenter.Text("Settings"),
            modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
        )

        // The rows scroll under the fixed top bar: with the http warning, a status line and
        // the help and Developer rows they run past the bottom of the LP3's screen. The
        // scroll bar's gutter is the trailing inset, as on Home's deck list.
        val scrollState = rememberScrollState()
        LightScrollView(
            scrollState = scrollState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .scrollInsets(scrollState, start = 1f, end = 0f),
        ) {
            SettingRow(
                label = "Sync endpoint",
                value = endpoint.ifBlank { "not set" },
                onClick = onEditEndpoint,
            )
            if (com.dvdutch.recall.prefs.TextSanitizer.isInsecureEndpoint(endpoint)) {
                LightText(
                    text = "http — traffic is unencrypted; use https if your server supports it",
                    variant = LightTextVariant.Fine,
                    lighten = true,
                    modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
                )
            }
            SettingRow(
                label = "Username",
                value = username.ifBlank { "not set" },
                onClick = onEditUsername,
            )
            SettingRow(
                label = "Password",
                value = if (password.isBlank()) "not set" else maskSecret(password),
                onClick = onEditPassword,
            )
            SettingRow(
                label = "Login",
                value = if (testing) "testing…" else "Test login",
                onClick = onTestLogin,
            )

            statusLine?.let { line ->
                LightText(
                    text = line,
                    variant = LightTextVariant.Copy,
                    modifier = Modifier.padding(vertical = 0.75f.gridUnitsAsDp()),
                )
            }

            LightText(
                text = SettingsMessages.lastSyncLine(lastSync),
                variant = LightTextVariant.Fine,
                lighten = true,
                modifier = Modifier.padding(vertical = 0.5f.gridUnitsAsDp()),
            )

            // The same sync-setup onboarding the first-run screen offers, reachable
            // later from Settings — a user re-pointing Recall at a new server (or
            // rebuilding one) needs the commands again, and on a browserless phone
            // this screen is the only place to get them. NOT DEBUG-gated: release
            // users are precisely the audience.
            LightText(
                text = SyncSetupMessages.SETTINGS_ROW_LABEL,
                variant = LightTextVariant.Copy,
                underline = true,
                modifier = Modifier
                    .clickable(onClick = onOpenHelp)
                    .padding(vertical = 1f.gridUnitsAsDp()),
            )

            // Dev-only row into the render-node gallery — DEBUG builds only. The
            // comment used to claim dev-only without enforcing it; David found the
            // row on a release build (exactly what Light's vetting would flag).
            if (com.dvdutch.recall.BuildConfig.DEBUG) {
                SettingRow(
                    label = "Developer",
                    value = "Render gallery",
                    onClick = onOpenGallery,
                )
            }
        }
    }
}

@Composable
private fun SettingRow(
    label: String,
    value: String,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 0.75f.gridUnitsAsDp()),
    ) {
        LightText(
            text = label,
            variant = LightTextVariant.Detail,
            lighten = true,
        )
        LightText(
            text = value,
            variant = LightTextVariant.Heading,
        )
    }
}

/** Masks a secret so it is present-but-not-exposed (all dots; length hidden). */
private fun maskSecret(secret: String): String = "•".repeat(secret.length.coerceIn(4, 8))
