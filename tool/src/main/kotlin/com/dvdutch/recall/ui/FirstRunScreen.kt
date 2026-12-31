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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.textentry.LightTextEditResult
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
 * The first-run download screen, reached from [RecallHomeScreen] when no collection
 * file exists yet. It explains what's about to happen, collects the sync config
 * (endpoint / username / password), then runs a full download to pull the whole
 * collection down; a progress phase is shown throughout. On success it goes back to
 * Home (which re-checks and now finds the collection); on failure it shows the
 * reason and offers a retry.
 */
class FirstRunScreen(sealedActivity: SealedLightActivity) :
    LightScreen<Unit, FirstRunViewModel>(sealedActivity) {

    override val viewModelClass: Class<FirstRunViewModel>
        get() = FirstRunViewModel::class.java

    override fun createViewModel(): FirstRunViewModel =
        FirstRunViewModel(lightContext.filesDir, lightContext.dataStore)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.state.collectAsState()

        // The download completed — the collection is on disk; return to Home.
        LaunchedEffect(state.phase) {
            if (state.phase is FirstRunPhase.Done) goBack()
        }

        LightTheme(colors = themeColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    LightTopBar(
                        center = LightTopBarCenter.Text("Welcome"),
                        modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
                    )
                    when (val phase = state.phase) {
                        is FirstRunPhase.Downloading -> CenteredMessage("downloading your collection…")
                        is FirstRunPhase.Done -> CenteredMessage("done")
                        else -> IntroBody(
                            state = state,
                            failure = (phase as? FirstRunPhase.Failed)?.reason,
                            onEdit = { field -> editField(field, state) },
                            onDownload = viewModel::startDownload,
                            onOpenHelp = { navigateTo(::SyncSetupScreen) },
                        )
                    }
                }
            }
        }
    }

    /**
     * Opens the SDK's text entry for [field], straight from the tap. LightOS sends the user
     * to the system keyboard when there is one and otherwise shows the embedded editor, so
     * this code never has to care which.
     */
    private fun editField(field: FirstRunField, state: FirstRunState) {
        val initial = when (field) {
            FirstRunField.Endpoint -> state.endpoint
            FirstRunField.Username -> state.username
            FirstRunField.Password -> state.password
        }
        editText(
            title = field.title,
            text = initial,
            // SDK 0.4.x capitalizes by default; the 0.2.0 editor never did, and URLs and
            // credentials are case-sensitive, so keep typing exactly as entered.
            autoCapitalize = false,
            submitIcon = LightIcons.ACCEPT,
        ) { result ->
            if (result is LightTextEditResult.Submitted) {
                viewModel.submitField(field, result.text)
            }
        }
    }
}

@Composable
private fun IntroBody(
    state: FirstRunState,
    failure: String?,
    onEdit: (FirstRunField) -> Unit,
    onDownload: () -> Unit,
    onOpenHelp: () -> Unit,
) {
    // Scrollable: the help row below is the LAST thing on this screen, and with a
    // long endpoint value plus the http warning plus a download-failure line the
    // fixed column could push it off a 1080px screen. On a browserless phone an
    // unreachable help row is the same as no help at all.
    val scrollState = rememberScrollState()
    LightScrollView(
        scrollState = scrollState,
        modifier = Modifier
            .fillMaxWidth()
            .scrollInsets(scrollState, start = 1f, end = 1f),
    ) {
        LightText(
            text = "Recall studies your Anki cards on this phone. Enter your sync " +
                "account below and we'll download your collection.",
            variant = LightTextVariant.Copy,
            modifier = Modifier.padding(bottom = 1f.gridUnitsAsDp()),
        )

        FirstRunRow("Sync endpoint", state.endpoint.ifBlank { "not set" }) { onEdit(FirstRunField.Endpoint) }
        if (com.dvdutch.recall.prefs.TextSanitizer.isInsecureEndpoint(state.endpoint)) {
            LightText(
                text = "http — traffic is unencrypted; use https if your server supports it",
                variant = LightTextVariant.Detail,
                lighten = true,
                modifier = Modifier.padding(bottom = 0.5f.gridUnitsAsDp()),
            )
        }
        FirstRunRow("Username", state.username.ifBlank { "not set" }) { onEdit(FirstRunField.Username) }
        FirstRunRow(
            "Password",
            if (state.password.isBlank()) "not set" else "•".repeat(state.password.length.coerceIn(4, 8)),
        ) { onEdit(FirstRunField.Password) }

        failure?.let {
            LightText(
                text = "download failed: $it",
                variant = LightTextVariant.Copy,
                modifier = Modifier.padding(vertical = 0.75f.gridUnitsAsDp()),
            )
        }

        if (state.canDownload) {
            LightText(
                text = if (failure != null) "retry download" else "download collection",
                variant = LightTextVariant.Heading,
                underline = true,
                modifier = Modifier
                    .clickable(onClick = onDownload)
                    .padding(vertical = 1f.gridUnitsAsDp()),
            )
        }

        // The only setup guidance reachable from the device — this phone has no
        // browser, so a user who doesn't yet know what to type here has nowhere
        // else to go. Kept unconditional (not gated on canDownload): the user who
        // has entered nothing is exactly the one who needs it.
        LightText(
            text = SyncSetupMessages.FIRST_RUN_ROW_LABEL,
            variant = LightTextVariant.Copy,
            underline = true,
            modifier = Modifier
                .clickable(onClick = onOpenHelp)
                .padding(vertical = 1f.gridUnitsAsDp()),
        )
    }
}

@Composable
private fun FirstRunRow(label: String, value: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 0.75f.gridUnitsAsDp()),
    ) {
        LightText(text = label, variant = LightTextVariant.Detail, lighten = true)
        LightText(text = value, variant = LightTextVariant.Heading)
    }
}

@Composable
private fun CenteredMessage(text: String) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        LightText(text = text, variant = LightTextVariant.Copy, align = TextAlign.Center)
    }
}

/** The editor title for a first-run field. */
private val FirstRunField.title: String
    get() = when (this) {
        FirstRunField.Endpoint -> "Sync endpoint"
        FirstRunField.Username -> "Sync username"
        FirstRunField.Password -> "Sync password"
    }
