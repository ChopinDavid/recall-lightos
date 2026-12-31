package com.dvdutch.recall.ui

import com.dvdutch.recall.api.CardPayload
import com.dvdutch.recall.api.UnsupportedNode

/**
 * The ordered `[sound:]` media filenames to play when the side of [card] currently on
 * screen appears: the question's, then, once it's revealed, the ones the answer adds. As in
 * Anki, a question repeated on the back by `{{FrontSide}}` isn't played again.
 *
 * Pure and Compose-free so the front/back selection is unit-testable without the
 * Android runtime or a live study session.
 */
fun activeSideAudio(card: CardPayload, showBack: Boolean): List<String> =
    if (showBack) card.backAudio else card.frontAudio

/**
 * The sounds that can be replayed on the side of [card] currently on screen, in the order its
 * glyphs' tracks count them. The back can repeat the question, so there they're the question's
 * and then the answer's own.
 */
fun replayableAudio(card: CardPayload, showBack: Boolean): List<String> =
    if (showBack) card.frontAudio + card.backAudio else card.frontAudio

/**
 * The single-element play list for the inline replay glyph at track [track] within
 * [sideAudio] (see [replayableAudio]). Returns exactly that one track's
 * filename so a tap plays THAT sound only — a word-audio glyph plays the word file, a
 * sentence-audio glyph the sentence file. An out-of-range index yields an empty list (a
 * safe no-op), so a defensive/positionless marker can never crash the tap. Pure and
 * Compose-free so the index→filename map is unit-tested without a live player.
 */
fun trackFilenames(sideAudio: List<String>, track: Int): List<String> =
    sideAudio.getOrNull(track)?.let { listOf(it) } ?: emptyList()

/**
 * Whether the currently-shown side needs the AGGREGATE bottom "REPLAY AUDIO" row. With
 * inline per-sound glyphs (AnkiDroid parity) every av tag normally gets an inline home, so
 * this is false and no bottom row appears. It is true ONLY when the engine appended the
 * defensive aggregate marker [UnsupportedNode]`("audio")` — i.e. some av tag was
 * positionless — so those sides keep the whole-side replay affordance as a fallback. Pure
 * and Compose-free so the gating is unit-tested.
 */
fun sideNeedsAggregateReplay(card: CardPayload, showBack: Boolean): Boolean =
    (if (showBack) card.back else card.front)
        .any { it is UnsupportedNode && it.kind == "audio" }
