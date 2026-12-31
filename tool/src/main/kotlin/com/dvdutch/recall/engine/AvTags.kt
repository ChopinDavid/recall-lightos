package com.dvdutch.recall.engine

import anki.card_rendering.AVTag

/**
 * Extracts the ordered list of playable media filenames from a card side's
 * [AVTag]s (as returned by `Backend.extractAvTags(...).avTagsList`).
 *
 * Each `[sound:x]`/`[sound:x.mp3]` reference becomes a `SOUND_OR_VIDEO` tag whose
 * `.soundOrVideo` is the bare filename (resolved via `RecallStorage.mediaFile`
 * later, exactly like image `src`). Order is preserved so playback follows the
 * card's authored sequence. TTS tags (and any future non-sound cases) are skipped:
 * on-device TTS is out of scope for Recall's audio path.
 */
fun soundFilenames(tags: List<AVTag>): List<String> =
    tags.filter { it.hasSoundOrVideo() }.map { it.soundOrVideo }

private val PLAY_MARKER = Regex("""\[anki:play:([qa]):(\d+)]""")

/**
 * The answer's [text] with its own play markers renumbered to follow the question's
 * [questionSounds]. The question's markers and the answer's both count from 0, and a back
 * with `{{FrontSide}}` has both; on the back, a track is an index into the question's sounds
 * followed by the answer's.
 */
internal fun answerTracksAfter(questionSounds: Int, text: String): String =
    PLAY_MARKER.replace(text) { m ->
        val (side, track) = m.destructured
        if (side == "a") "[anki:play:a:${track.toInt() + questionSounds}]" else m.value
    }

/** The track of every play marker in [text]. */
internal fun playMarkerTracks(text: String): List<Int> =
    PLAY_MARKER.findAll(text).map { it.groupValues[2].toInt() }.toList()
