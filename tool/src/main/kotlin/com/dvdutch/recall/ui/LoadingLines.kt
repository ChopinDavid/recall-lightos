package com.dvdutch.recall.ui

/**
 * What Home and the study screen say while there is nothing to show yet. Usually that's over in
 * a moment; when it isn't, it is nearly always because a sync has the collection, so then they
 * say that too.
 */
internal const val LOADING_DECKS_LINE = "loading your decks…"
internal const val LOADING_DECKS_AFTER_SYNC_LINE = "syncing first, then loading your decks…"
internal const val OPENING_DECK_LINE = "opening the deck…"
internal const val OPENING_DECK_AFTER_SYNC_LINE = "syncing first, then opening the deck…"

/**
 * How long a sync must have been running before a loading screen mentions it: most are over
 * within this, and the line would only flicker.
 */
internal const val SYNC_LINE_DELAY_MS = 1_000L

internal fun loadingDecksLine(syncing: Boolean): String =
    if (syncing) LOADING_DECKS_AFTER_SYNC_LINE else LOADING_DECKS_LINE

internal fun openingDeckLine(syncing: Boolean): String =
    if (syncing) OPENING_DECK_AFTER_SYNC_LINE else OPENING_DECK_LINE
