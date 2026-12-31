package com.dvdutch.recall.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import com.dvdutch.recall.api.BridgeError
import com.dvdutch.recall.api.CardPayload
import com.dvdutch.recall.api.Counts
import com.dvdutch.recall.api.Leech
import com.dvdutch.recall.api.DetailsNode
import com.dvdutch.recall.api.RenderNode
import com.dvdutch.recall.api.StudyQueue
import com.dvdutch.recall.api.RuleNode
import com.dvdutch.recall.api.TextNode
import com.dvdutch.recall.api.SyncInfo
import com.dvdutch.recall.api.TodayStats
import com.dvdutch.recall.audio.SdkMediaPlayback
import com.dvdutch.recall.study.FailCause
import com.dvdutch.recall.study.StudyState
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.textentry.LightTextEditResult
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.gridUnitsAsDp
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first

/**
 * The study session screen for one deck. It renders whichever [StudyState] the
 * [StudyViewModel]'s [com.dvdutch.recall.study.StudyMachine] currently exposes:
 * Loading → a line saying what it waits for; ShowingFront → the card front + a "Reveal" bar;
 * ShowingBack → the card back + four grade buttons (again/hard/good/easy);
 * Finished → a summary; Failed → mapped copy with a retry when retriable.
 * A slim session-counts header sits under the top bar throughout. Leaving the
 * screen (back or hide) best-effort finishes the session, except while the
 * type-answer editor covers it.
 */
class StudyScreen(
    sealedActivity: SealedLightActivity,
    private val deckId: Long,
) : LightScreen<Unit, StudyViewModel>(sealedActivity) {

    private val audio: LightAudio = DefaultLightAudio(sealedActivity)

    override val viewModelClass: Class<StudyViewModel>
        get() = StudyViewModel::class.java

    override fun createViewModel(): StudyViewModel =
        StudyViewModel(
            deckId = deckId,
            filesDir = lightContext.filesDir,
            dataStore = lightContext.dataStore,
            newPlayback = { SdkMediaPlayback(audio) },
        )

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val state by viewModel.state.collectAsState()
        val mediaLoader by viewModel.mediaLoader.collectAsState()
        val syncRunning by viewModel.syncRunning.collectAsState()

        // Whether the card-actions menu (bury / suspend / mark) is open. Local UI state:
        // it only ever opens over a live card and closes the moment an action fires.
        var actionsOpen by remember { mutableStateOf(false) }

        // "Toggle Masks" peek state (AnkiDroid parity). A pure Compose view state — NOT a
        // StudyMachine/engine concern — so it lives here, keyed on the current card id: it
        // spans a card's FRONT and back (both sides read the same cardId) yet resets to
        // masks-shown the instant the card advances (a new cardId re-seeds `remember`). Only
        // ever consulted on occlusion sides; harmless otherwise.
        val currentCardId = state.currentCardId()
        var masksHidden by remember(currentCardId) { mutableStateOf(false) }

        // The card's opened/closed <details> sections, held here rather than in the card body
        // so the MORE menu (which takes the body's place) doesn't fold them back up. A new
        // card starts fresh.
        val disclosures = remember(currentCardId) { DisclosureState() }

        LaunchedEffect(Unit) { viewModel.begin() }

        CompositionLocalProvider(LocalDisclosureState provides disclosures) {
        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                // Recall's OWN top bar (RecallTopBar). Study needs two right-slot actions
                // (undo + MORE), which the SDK's LightTopBar can't carry — its single-button
                // slot is BY DESIGN (Light issue #75), and Light explicitly permitted spinning
                // our own TopBar. RecallTopBar is pixel-faithful to LightTopBar (same 3-unit
                // height, 1-unit padding, BACK icon, centered "Study" title) but exposes a real
                // two-action right slot. The 0.25-unit bottom pad preserves the old gap to the
                // counts header.
                val undoable = state.undoAvailable()
                Box(modifier = Modifier.padding(bottom = 0.25f.gridUnitsAsDp())) {
                    RecallTopBar(
                        title = "Study",
                        onBack = { goBack() },
                        rightSlot = {
                            if (state.hasCard() || undoable) {
                                StudyTopBarActions(
                                    undoable = undoable,
                                    onUndo = viewModel::undo,
                                    showMore = state.hasCard(),
                                    onMore = { actionsOpen = true },
                                )
                            }
                        },
                    )
                }

                CountsHeader(state.currentCounts(), state.marked(), state.currentQueue())

                if (actionsOpen && state.hasCard()) {
                    // The card-actions menu takes over the body while open. Each action
                    // dispatches the backend op via the ViewModel and closes the menu;
                    // bury/suspend advance to the next card, mark just toggles the star.
                    ActionsMenu(
                        marked = state.marked(),
                        onBury = { viewModel.buryCard(); actionsOpen = false },
                        onSuspend = { viewModel.suspendCard(); actionsOpen = false },
                        onToggleMark = { viewModel.toggleMark(); actionsOpen = false },
                        onCancel = { actionsOpen = false },
                    )
                    return@Column
                }

                // After a grade that made its card a leech, say what became of it (AnkiDroid's
                // leech message) on the next card, until it is graded in turn.
                state.leech()?.let { LeechNotice(it) }

                when (val s = state) {
                    is StudyState.Loading -> CenteredMessage(openingDeckLine(syncRunning))

                    is StudyState.ShowingFront -> CardBody(
                        card = s.card,
                        showBack = false,
                        mediaLoader = mediaLoader,
                        onAutoPlay = viewModel::playAudio,
                        onReplay = viewModel::playAudio,
                        masksHidden = masksHidden,
                        onToggleMasks = { masksHidden = !masksHidden },
                        // A type-answer card ({{type:Field}}) shows the TYPE ANSWER row above
                        // REVEAL; a normal card leaves this null and shows no affordance.
                        onTypeAnswer = if (s.typeAnswerExpected != null) {
                            { openTypeAnswerEditor() }
                        } else {
                            null
                        },
                        bottom = {
                            LightBottomBar(
                                items = listOf(
                                    LightBarButton.Text(
                                        text = "REVEAL",
                                        onClick = viewModel::reveal,
                                    ),
                                ),
                            )
                        },
                    )

                    is StudyState.ShowingBack -> CardBody(
                        card = s.card,
                        showBack = true,
                        mediaLoader = mediaLoader,
                        onAutoPlay = viewModel::playAudio,
                        onReplay = viewModel::playAudio,
                        masksHidden = masksHidden,
                        onToggleMasks = { masksHidden = !masksHidden },
                        // The type-answer result block (diff or expected-answer line) sits at
                        // the top of the back; null for a normal card.
                        typeAnswerReveal = s.typeAnswer,
                        bottom = {
                            GradeBar(
                                buttons = gradeButtons(s.card.nextDueLabels),
                                onGrade = viewModel::grade,
                            )
                        },
                    )

                    is StudyState.Finished -> FinishedBody(
                        reviewed = s.reviewed,
                        sync = s.sync,
                        counts = s.counts,
                        today = s.today,
                        onBack = { goBack() },
                    )

                    is StudyState.Failed -> FailedBody(
                        cause = s.cause,
                        retriable = s.retriable,
                        onRetry = viewModel::retry,
                        onBack = { goBack() },
                    )
                }
            }
        }
        }
    }

    /**
     * Opens the SDK's text entry for a type-answer card, straight from the TYPE ANSWER tap.
     * LightOS sends the user to the system keyboard when there is one and otherwise shows the
     * embedded editor on a screen of its own, which hides this one; [StudyViewModel.startTypeAnswer]
     * keeps that hide from ending the session. It starts empty each time; cancelling leaves the
     * front unrevealed, and submitting records the answer and reveals the back.
     */
    private fun openTypeAnswerEditor() {
        viewModel.startTypeAnswer()
        editText(
            title = "Type your answer",
            text = "",
            // SDK 0.4.x capitalizes by default; the 0.2.0 editor never did. Anki compares
            // typed answers case-sensitively, so a forced capital would mark them wrong.
            autoCapitalize = false,
            submitIcon = LightIcons.ACCEPT,
        ) { result ->
            if (result is LightTextEditResult.Submitted) {
                viewModel.submitTypeAnswer(result.text)
            } else {
                viewModel.cancelTypeAnswer()
            }
        }
    }
}

/** The most recent server counts for the header, whichever state we're in. */
private fun StudyState.currentCounts(): Counts? = when (this) {
    is StudyState.ShowingFront -> counts
    is StudyState.ShowingBack -> counts
    is StudyState.Finished -> counts
    else -> null
}

/** Whether the UNDO control should be shown for the current review state. */
private fun StudyState.undoAvailable(): Boolean = when (this) {
    is StudyState.ShowingFront -> undoAvailable
    is StudyState.ShowingBack -> undoAvailable
    else -> false
}

/** What the previous grade did to its card if it made it a leech, else null. */
private fun StudyState.leech(): Leech? = when (this) {
    is StudyState.ShowingFront -> leech
    is StudyState.ShowingBack -> leech
    else -> null
}

/** Whether a live card is currently showing (front or back) — gates the MORE control. */
private fun StudyState.hasCard(): Boolean =
    this is StudyState.ShowingFront || this is StudyState.ShowingBack

/**
 * The current card's id, or null when no card is showing. Used to key the per-card
 * "Toggle Masks" peek state so it spans front→back yet resets when the card advances.
 */
private fun StudyState.currentCardId(): Long? = when (this) {
    is StudyState.ShowingFront -> card.cardId
    is StudyState.ShowingBack -> card.cardId
    else -> null
}

/** Whether the current note is marked — drives the ★ indicator in the counts header. */
private fun StudyState.marked(): Boolean = when (this) {
    is StudyState.ShowingFront -> marked
    is StudyState.ShowingBack -> marked
    else -> false
}

/** The queue the shown card comes from, whose count the header underlines; null with no card up. */
private fun StudyState.currentQueue(): StudyQueue? = when (this) {
    is StudyState.ShowingFront -> card.queue
    is StudyState.ShowingBack -> card.queue
    else -> null
}


/**
 * Slim `new · learning · review` header sitting under the top bar. The count the shown card
 * comes from ([queue]) is underlined, as in AnkiDroid's reviewer, so you can tell a new card
 * from a review or a relearning one (relearning cards count as learning). A leading ★ appears
 * when the current note is [marked] (AnkiDroid's Mark Note) — a subtle, monochrome cue.
 *
 * Each piece is its own [LightText] (it takes no spans), in a [FlowRow] so a header too wide
 * for the screen wraps between pieces rather than inside one.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CountsHeader(counts: Counts?, marked: Boolean, queue: StudyQueue?) {
    val modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp())
    if (counts == null) {
        // Nothing counted yet: a blank line keeps the header's height.
        LightText(text = " ", variant = LightTextVariant.Fine, lighten = true, modifier = modifier)
        return
    }
    FlowRow(modifier = modifier) {
        countsHeaderSegments(counts, marked, queue).forEach { segment ->
            LightText(
                text = segment.text,
                variant = LightTextVariant.Fine,
                lighten = true,
                underline = segment.underlined,
            )
        }
    }
}

/** One piece of the counts header: its text, and whether it is the shown card's count. */
data class CountsSegment(val text: String, val underlined: Boolean = false)

/**
 * The counts header in order: an optional ★, then `N new`, `N learning` and `N review`
 * between ` · ` separators, with the count of the shown card's [queue] underlined. The
 * separators carry the spaces, so the underline runs under just the count and its word.
 * Pure and unit-tested.
 */
fun countsHeaderSegments(counts: Counts, marked: Boolean, queue: StudyQueue?): List<CountsSegment> =
    buildList {
        if (marked) add(CountsSegment("★ "))
        add(CountsSegment("${counts.new} new", underlined = queue == StudyQueue.NEW))
        add(CountsSegment(" · "))
        add(CountsSegment("${counts.learning} learning", underlined = queue == StudyQueue.LEARNING))
        add(CountsSegment(" · "))
        add(CountsSegment("${counts.review} review", underlined = queue == StudyQueue.REVIEW))
    }

/**
 * The card-actions menu: BURY CARD / SUSPEND CARD / MARK (or UNMARK) NOTE / CANCEL, each a
 * tappable LightText row matching the SettingsScreen aesthetic. All are backend ops applied
 * to the CURRENT card/note; bury and suspend advance to the next card, mark toggles the ★.
 */
@Composable
private fun androidx.compose.foundation.layout.ColumnScope.ActionsMenu(
    marked: Boolean,
    onBury: () -> Unit,
    onSuspend: () -> Unit,
    onToggleMark: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .padding(horizontal = 1f.gridUnitsAsDp()),
    ) {
        ActionRow(label = "BURY CARD", onClick = onBury)
        ActionRow(label = "SUSPEND CARD", onClick = onSuspend)
        ActionRow(label = if (marked) "UNMARK NOTE" else "MARK NOTE", onClick = onToggleMark)
        // Full-white like every other row: in a monochrome text UI a greyed row reads as
        // DISABLED, not "secondary" (and AttentionScreen's CANCEL is white — consistency).
        ActionRow(label = "CANCEL", onClick = onCancel)
    }
}

/** One tappable action row in [ActionsMenu]. */
@Composable
private fun ActionRow(label: String, onClick: () -> Unit, lighten: Boolean = false) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 0.75f.gridUnitsAsDp()),
    ) {
        LightText(
            text = label,
            variant = LightTextVariant.Heading,
            lighten = lighten,
        )
    }
}

/**
 * The line under the counts after a grade made its card a leech, in the counts header's
 * small print: what rslib did under the deck's leech action. Pure and unit-tested.
 */
fun leechNotice(leech: Leech): String = when (leech) {
    Leech.TAGGED -> "last card was a leech"
    Leech.SUSPENDED -> "last card was a leech and has been suspended"
}

/** [leechNotice] under the counts header, set like the header itself. */
@Composable
private fun LeechNotice(leech: Leech) {
    LightText(
        text = leechNotice(leech),
        variant = LightTextVariant.Fine,
        lighten = true,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
    )
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.CardBody(
    card: CardPayload,
    showBack: Boolean,
    mediaLoader: MediaLoader?,
    onAutoPlay: (List<String>) -> Unit,
    onReplay: (List<String>) -> Unit,
    bottom: @Composable () -> Unit,
    masksHidden: Boolean = false,
    onToggleMasks: (() -> Unit)? = null,
    onTypeAnswer: (() -> Unit)? = null,
    typeAnswerReveal: com.dvdutch.recall.study.TypeAnswerReveal? = null,
) {
    val sideAudio = replayableAudio(card, showBack)
    // The MASKS peek control appears ONLY on a side that actually carries an occlusion image.
    val sideHasOcclusion = (if (showBack) card.back else card.front)
        .any { it is com.dvdutch.recall.api.OcclusionNode }

    // Auto-play the current side's audio once per (card, side) transition — front on
    // show, back on reveal (Anki's default). Keyed so it fires on the transition, not on
    // every recomposition; an empty list only stops what the other side was playing.
    LaunchedEffect(card.cardId, showBack) {
        onAutoPlay(activeSideAudio(card, showBack))
    }

    // We own the card body's scroll offset (via our CardScrollView, since the SDK's
    // LightScrollView keeps its scrollState private) so we can auto-scroll a TALL card's
    // answer into view on reveal. Anchor: the window-space top of the scroll viewport and of
    // the answer-boundary node (the first back node past the {{FrontSide}} prefix — the <hr>
    // rule when present, else the first answer node), captured via onGloballyPositioned; their
    // difference plus the current scroll gives that boundary's position in content space,
    // which revealScrollTarget turns into a scroll offset.
    val scrollState = rememberScrollState()
    val density = LocalDensity.current
    // The gap left above the divider after an auto-scroll (one grid unit). Resolved here in
    // composable scope; gridUnitsAsDp is @Composable and cannot be called inside the effect.
    val topMargin = with(density) { 1f.gridUnitsAsDp().toPx() }.roundToInt()
    var viewportTopY by remember { mutableStateOf(0f) }
    var viewportH by remember { mutableStateOf(0) }
    var dividerWindowY by remember(card.cardId) { mutableStateOf<Float?>(null) }

    // On the front→back transition (and only then), if the divider sits below the fold,
    // smooth-scroll it to a small margin below the viewport top. Keyed STRICTLY on
    // (card, showBack): the divider/viewport measurements are AWAITED inside the effect
    // (snapshotFlow) rather than used as keys — onGloballyPositioned re-reports the
    // divider's window Y on every USER scroll, and keying on it made this effect re-fire
    // mid-scroll and yank the viewport back to the answer anchor (a fling to the top
    // warped straight back to the bottom). One reveal → one scroll; after that the user
    // owns the viewport. A short card whose divider is already visible yields a null
    // target and does not move (the common case, no motion). A quick animated scroll
    // (not an instant jump) reads best on the Light aesthetic; it runs after the answer
    // subtree has been positioned, so it composes with — never fights — the scrollbar's
    // one-frame show debounce.
    LaunchedEffect(card.cardId, showBack) {
        if (!showBack) return@LaunchedEffect
        val (dividerY, viewport) = snapshotFlow { dividerWindowY to viewportH }
            .filter { (d, v) -> d != null && v > 0 }
            .first()
        val dividerContentY = (dividerY!! - viewportTopY).roundToInt() + scrollState.value
        val target = revealScrollTarget(
            dividerY = dividerContentY,
            viewportH = viewport,
            currentScroll = scrollState.value,
            maxScroll = scrollState.maxValue,
            topMargin = topMargin,
        )
        if (target != null) scrollState.animateScrollTo(target)
    }

    CardScrollView(
        scrollState = scrollState,
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .scrollInsets(scrollState, start = 1f, end = 1f)
            .onGloballyPositioned { coords ->
                viewportTopY = coords.positionInWindow().y
                viewportH = coords.size.height
            },
    ) {
        // Inline per-sound replay: a tap on an audio glyph (track N) plays THAT track only,
        // resolved through the same play seam auto-play/replay use (never a whole-side play).
        val onPlayTrack: (Int) -> Unit = { track -> onReplay(trackFilenames(sideAudio, track)) }
        if (showBack && typeAnswerReveal != null) {
            // The type-answer result (diff or expected-answer line) sits where the template's
            // {{type:Field}} would: at the answer boundary, after the <hr> if there is one. It
            // is also the reveal's scroll anchor, so on a tall card it comes into view instead
            // of being scrolled off the top.
            val cut = typeAnswerBlockIndex(card.front, card.back)
            RenderNodeColumn(nodes = card.back.take(cut), mediaLoader = mediaLoader, masksHidden = masksHidden, onPlayTrack = onPlayTrack)
            Box(Modifier.onGloballyPositioned { coords -> dividerWindowY = coords.positionInWindow().y }) {
                TypeAnswerRevealBlock(
                    reveal = typeAnswerReveal,
                    mediaLoader = mediaLoader,
                    align = typeAnswerAlign(card.back.take(cut)),
                )
            }
            RenderNodeColumn(nodes = card.back.drop(cut), mediaLoader = mediaLoader, masksHidden = masksHidden, onPlayTrack = onPlayTrack)
        } else {
            RenderNodeColumn(
                nodes = if (showBack) card.back else card.front,
                mediaLoader = mediaLoader,
                masksHidden = masksHidden,
                onPlayTrack = onPlayTrack,
                // The answer boundary: the first back node that differs from the front. For a
                // {{FrontSide}} back that's the <hr> rule (or first answer node); for a cloze,
                // whose back re-renders the text with the answer filled in, it's the top, so the
                // revealed answer stays in view. Only meaningful on the back; −1 never fires.
                dividerIndex = if (showBack) answerStartIndex(card.front, card.back) else -1,
                onNodePositioned = if (showBack) {
                    { coords -> dividerWindowY = coords.positionInWindow().y }
                } else {
                    null
                },
            )
        }
    }
    // The AGGREGATE bottom "REPLAY AUDIO" row is now a DEFENSIVE fallback only: it appears
    // solely when some av tag was positionless (the engine's aggregate marker). With inline
    // per-sound glyphs (AnkiDroid parity) every tag normally has an inline home, so this row
    // is absent and each sound is replayed from its own glyph.
    if (sideNeedsAggregateReplay(card, showBack)) {
        ReplayAudioRow(onReplay = { onReplay(sideAudio) })
    }
    // The "Toggle Masks" peek control (AnkiDroid parity) — only on an occlusion side. Tapping
    // hides ALL masks so the full image shows, and toggles back to restore exactly; the label
    // reflects the current state so the affordance reads either way.
    if (sideHasOcclusion && onToggleMasks != null) {
        MasksToggleRow(masksHidden = masksHidden, onToggle = onToggleMasks)
    }
    // The TYPE ANSWER affordance sits just above REVEAL on a type-answer front.
    if (!showBack && onTypeAnswer != null) {
        TypeAnswerRow(onOpen = onTypeAnswer)
    }
    bottom()
}

/**
 * A tappable "▶︎ REPLAY AUDIO" row shown only when the current side has audio; a tap
 * replays that side's list from the start. Monochrome LightText in the design system,
 * sitting just above the bottom bar / grade buttons — discoverable but not intrusive.
 */
@Composable
private fun ReplayAudioRow(onReplay: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onReplay)
            .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
        horizontalArrangement = Arrangement.Center,
    ) {
        LightText(
            text = "▶︎ REPLAY AUDIO",
            variant = LightTextVariant.Fine,
            lighten = true,
            align = TextAlign.Center,
        )
    }
}

/**
 * A tappable "☰ MASKS" / "☰ SHOW MASKS" row shown only on an occlusion side (AnkiDroid's
 * "Toggle Masks" affordance). A tap hides every mask so the studier can peek at the full
 * image, then restores them; the label reflects the current state. Same monochrome
 * [LightText] treatment as [ReplayAudioRow], sitting just above REVEAL / the grade bar.
 */
@Composable
private fun MasksToggleRow(masksHidden: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.25f.gridUnitsAsDp()),
        horizontalArrangement = Arrangement.Center,
    ) {
        LightText(
            text = if (masksHidden) "☰ SHOW MASKS" else "☰ MASKS",
            variant = LightTextVariant.Fine,
            lighten = true,
            align = TextAlign.Center,
        )
    }
}

/** The four grade buttons, evenly spaced, each a fixed word over its interval. */
@Composable
private fun GradeBar(buttons: List<GradeButton>, onGrade: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 1f.gridUnitsAsDp(), vertical = 0.5f.gridUnitsAsDp()),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        buttons.forEach { button ->
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable { onGrade(button.rating) }
                    .padding(vertical = 0.5f.gridUnitsAsDp()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                LightText(
                    text = button.word,
                    variant = LightTextVariant.Button,
                    align = TextAlign.Center,
                )
                LightText(
                    text = button.interval,
                    variant = LightTextVariant.Fine,
                    lighten = true,
                    align = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * The pure done-screen copy. The session serves cards until the engine's queue is
 * TRULY exhausted (AnkiDroid's serve-until-done model), so [StudyState.Finished] is
 * only ever reached at real exhaustion — never a fixed batch cap. The copy must
 * therefore be truthful about what, if anything, returns later today:
 *   - the reviewed count, unless nothing was: a deck opened with nothing to study had no
 *     session, so the line below is all there is to say;
 *   - if learning cards remain, they were held back only because they are scheduled a
 *     few minutes out, so they WILL be due again later today (pluralized on count);
 *   - otherwise a plain "all caught up".
 *
 * Kept as a plain object (no Compose) so the copy is unit-tested on the JVM.
 */
object FinishedCopy {
    fun lines(reviewed: Int, counts: Counts?): List<String> {
        val head = "session done — $reviewed reviewed"
        val learning = counts?.learning ?: 0
        val remaining = (counts?.new ?: 0) + (counts?.review ?: 0)
        val tail = if (remaining > 0) {
            val noun = if (remaining == 1) "card is" else "cards are"
            "$remaining $noun still due"
        } else if (learning > 0) {
            val noun = if (learning == 1) "card" else "cards"
            "$learning $noun will be due again later today"
        } else {
            "all caught up"
        }
        return if (reviewed > 0) listOf(head, tail) else listOf(tail)
    }
}

/**
 * The done screen's lines about today, from the deck's statistics ([TodayStats], rslib's own
 * figures, as on Anki's statistics screen): how much was studied and for how long, how many
 * answers were right, and today's true retention for young and mature cards. Nothing when
 * nothing was studied in the deck today; the retention line only when cards seen a day or
 * more before came up.
 *
 * Kept as a plain object (no Compose) so the copy is unit-tested on the JVM.
 */
object TodayCopy {
    fun lines(today: TodayStats): List<String> {
        if (today.answers <= 0) return emptyList()
        val cards = if (today.answers == 1) "1 card" else "${today.answers} cards"
        val again = today.answers - today.correct
        val lines = mutableListOf(
            "this deck today: $cards in ${duration(today.answerMillis)}",
            "${percent(today.correct, today.answers)}% correct · $again again",
        )
        val young = today.youngPassed + today.youngFailed
        val mature = today.maturePassed + today.matureFailed
        val retention = buildList {
            if (young > 0) add("${percent(today.youngPassed, young)}% young")
            if (mature > 0) add("${percent(today.maturePassed, mature)}% mature")
        }
        if (retention.isNotEmpty()) lines += "retention: " + retention.joinToString(" · ")
        return lines
    }

    /** Seconds under a minute, else whole minutes, as Anki words its own "studied today". */
    internal fun duration(millis: Long): String {
        val secs = (millis + 500) / 1000
        return if (secs < 60) "${secs}s" else "${(secs + 30) / 60} min"
    }

    /**
     * [part] of [whole] as a whole percentage that never rounds a miss away: 199 of 200 is
     * 99%, not 100%, and 1 of 200 is 1%, not 0%.
     */
    internal fun percent(part: Int, whole: Int): Int {
        val rounded = (part * 100.0 / whole).roundToInt()
        return when {
            part in 1 until whole -> rounded.coerceIn(1, 99)
            else -> rounded
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.FinishedBody(
    reviewed: Int,
    sync: SyncInfo?,
    counts: Counts?,
    today: TodayStats?,
    onBack: () -> Unit,
) {
    val lines = FinishedCopy.lines(reviewed, counts)
    // Scrolls if today's figures and a long sync explanation together outgrow the screen.
    // Not centred (scrollInsets): its lines start where the counts above them do.
    LightScrollView(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .padding(start = 1f.gridUnitsAsDp()),
    ) {
        LightText(
            text = lines[0],
            variant = LightTextVariant.Heading,
            modifier = Modifier.padding(top = 1f.gridUnitsAsDp()),
        )

        lines.drop(1).forEach { line ->
            LightText(
                text = line,
                variant = LightTextVariant.Copy,
                lighten = true,
                modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
            )
        }

        // Today in this deck: a small block of its own under the session summary.
        today?.let(TodayCopy::lines)?.forEachIndexed { i, line ->
            LightText(
                text = line,
                variant = LightTextVariant.Copy,
                lighten = true,
                modifier = Modifier.padding(top = if (i == 0) 1f.gridUnitsAsDp() else 0.25f.gridUnitsAsDp()),
            )
        }

        sync?.let {
            LightText(
                text = it.detail,
                variant = LightTextVariant.Fine,
                lighten = true,
                modifier = Modifier.padding(top = 0.5f.gridUnitsAsDp()),
            )
        }
    }
    LightBottomBar(
        items = listOf(
            LightBarButton.Text(text = "DONE", onClick = onBack),
        ),
    )
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.FailedBody(
    cause: FailCause,
    retriable: Boolean,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .padding(horizontal = 1f.gridUnitsAsDp()),
    ) {
        LightText(
            text = failMessage(cause),
            variant = LightTextVariant.Copy,
            modifier = Modifier.padding(top = 1f.gridUnitsAsDp()),
        )
        if (retriable) {
            LightText(
                text = "retry",
                variant = LightTextVariant.Heading,
                underline = true,
                modifier = Modifier
                    .clickable(onClick = onRetry)
                    .padding(vertical = 1f.gridUnitsAsDp()),
            )
        }
    }
    LightBottomBar(
        items = listOf(
            LightBarButton.Text(text = "BACK", onClick = onBack),
        ),
    )
}

/**
 * Maps a [FailCause] to operator copy: transport causes reuse the shared
 * [SettingsMessages] error copy; an answer rejection gets its own line. The URL
 * is not carried into the session, so the Unreachable case gets a short generic
 * line instead of the URL-interpolated Settings copy.
 */
private fun failMessage(cause: FailCause): String = when (cause) {
    is FailCause.Transport -> when (cause.error) {
        is BridgeError.Unreachable -> "sync failed — check your connection"
        // A FULL_* divergence can't be resolved mid-session — the resolution flow lives on
        // Home (AttentionScreen). Point the operator there instead of the server-facing copy.
        is BridgeError.NeedsAttention -> "collections have diverged — resolve from the home screen"
        else -> SettingsMessages.errorLine(cause.error, "")
    }
    FailCause.AnswerRejected -> "answer rejected — try again"
    is FailCause.Engine -> "something went wrong — try again"
}

@Composable
private fun androidx.compose.foundation.layout.ColumnScope.CenteredMessage(text: String) {
    Box(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        LightText(text = text, variant = LightTextVariant.Copy, align = TextAlign.Center)
    }
}

/**
 * Where the answer starts on the back: just after the front's content, wherever the back
 * repeats it. A `{{FrontSide}}<hr id=answer>{{Back}}` back repeats the question first, so
 * this is the front's size; a back that puts a heading above `{{FrontSide}}` repeats it
 * later, so this is that offset plus the front's size. When the back doesn't repeat the
 * front (a cloze re-renders the text with the answer filled in), it's the longest shared
 * prefix — 0 for a cloze, keeping the revealed answer in view. Pure and unit-tested.
 */
fun answerStartIndex(front: List<RenderNode>, back: List<RenderNode>): Int {
    // The template's own marker wins: `<hr id=answer>` is where Anki puts the answer,
    // whatever the back's layout (an etymology section above the question, say).
    val marked = back.indexOfFirst { it is RuleNode && it.answerDivider }
    if (marked >= 0) return marked
    if (front.isNotEmpty()) {
        for (k in 0..(back.size - front.size)) {
            if (front.indices.all { sameContent(front[it], back[k + it]) }) return k + front.size
        }
    }
    var i = 0
    while (i < front.size && i < back.size && sameContent(front[i], back[i])) i++
    return i
}

/**
 * Node equality ignoring layout: a back that wraps `{{FrontSide}}` in a styled div
 * (`text-align`, a font size, margins) still repeats the front's content, and that's
 * what decides where the answer starts.
 */
private fun sameContent(a: RenderNode, b: RenderNode): Boolean = when {
    a is TextNode && b is TextNode -> a.runs == b.runs
    a is RuleNode && b is RuleNode -> true
    a is DetailsNode && b is DetailsNode ->
        a.summary == b.summary && a.body.size == b.body.size &&
            a.body.indices.all { sameContent(a.body[it], b.body[it]) }
    else -> a == b
}

/**
 * Where the type-answer comparison goes on the back: at [answerStartIndex], but after
 * the `<hr id=answer>` rule when the boundary is one, matching the default
 * `{{FrontSide}}<hr id=answer>{{type:Back}}` template. Pure and unit-tested.
 */
fun typeAnswerBlockIndex(front: List<RenderNode>, back: List<RenderNode>): Int {
    val start = answerStartIndex(front, back)
    return if (back.getOrNull(start) is RuleNode) start + 1 else start
}
