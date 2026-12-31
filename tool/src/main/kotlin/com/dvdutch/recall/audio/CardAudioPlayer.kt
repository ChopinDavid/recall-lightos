package com.dvdutch.recall.audio

import com.thelightphone.sdk.audio.LightAudio
import com.thelightphone.sdk.audio.LightAudioUsage
import com.thelightphone.sdk.audio.LightPlaybackState
import com.thelightphone.sdk.audio.LightPlayerSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.io.File

/**
 * Plays one track. Modelling only what the queue needs lets [CardAudioPlayer] be unit-tested
 * against a fake that ends its track on demand; the real one ([SdkMediaPlayback]) needs the
 * Android runtime.
 */
interface MediaPlayback {
    /** Plays [file], and calls [onEnd] when it's over or turns out not to be playable. */
    fun play(file: File, onEnd: () -> Unit)

    /** Stops playing and frees the player. [play]'s callback isn't called after this. */
    fun release()
}

/**
 * Plays an ordered list of on-device media files sequentially, mirroring the media-resolution
 * path used by `MediaImage`/`MediaLoader`: a bare filename is turned into an on-disk [File]
 * via [resolve] (production passes `RecallStorage::mediaFile`), and a missing file is skipped
 * rather than crashing the review — the same "never silently break the review" principle.
 *
 * Playback advances one track at a time: the next track starts only when the previous one's
 * end callback fires. The SDK's player belongs to the main thread, and loads and decodes on
 * threads of its own, so every player mutation runs there by default (see [runner]).
 *
 * **Serialized player mutations (the double-grade race):** all state that a running player can
 * touch — the current player, the queue, and an epoch token — is mutated only on [runner], the
 * single serialization point. Each `play`/`stop`/`release` bumps [epoch]; a player captures the
 * epoch it was started under and its completion callback is inert if the epoch has since moved
 * on. So a new `play()` arriving mid-playback reliably releases the old player and a stale
 * late completion from a replaced/stopped/released player can never advance the current queue.
 *
 * @param resolve bare media name → on-disk [File] (or null when unknown); production uses
 *   `RecallStorage::mediaFile`. A returned file that does not exist is treated as missing.
 * @param factory builds a fresh [MediaPlayback] per track; production builds [SdkMediaPlayback].
 * @param runner serialization seam; production is the main thread, tests inject a synchronous
 *   inline runner so the queue is asserted deterministically.
 */
class CardAudioPlayer(
    private val resolve: (String) -> File?,
    private val factory: () -> MediaPlayback,
    private val runner: (Runnable) -> Unit = mainThreadRunner(),
) {
    /** The player of the current track, if any. Mutated only on [runner]. */
    private var current: MediaPlayback? = null

    /** Remaining tracks to play after the current one completes. Mutated only on [runner]. */
    private var queue: ArrayDeque<String> = ArrayDeque()

    /**
     * Monotonic token identifying the active playback session. Bumped by every `play`/`stop`/
     * `release` so a completion callback captured under an older epoch becomes a no-op.
     */
    private var epoch: Long = 0

    /** Starts (or restarts) playback of [filenames] sequentially. Missing files are skipped. */
    fun play(filenames: List<String>) {
        val toPlay = filenames.toList()
        runner {
            stopCurrentLocked()
            val session = ++epoch
            queue = ArrayDeque(toPlay)
            advanceLocked(session)
        }
    }

    /** Stops and releases the current player and cancels the queue. Idempotent. */
    fun stop() {
        runner {
            stopCurrentLocked()
            ++epoch
            queue.clear()
        }
    }

    /**
     * Releases the current player and cancels the queue. Idempotent, and the player stays usable
     * for a later [play]. (With a per-track player there is nothing extra to tear down beyond a
     * [stop]; the two share the same cleanup.)
     */
    fun release() {
        stop()
    }

    /** Releases [current], which stops it, and clears the reference. Runs only on [runner]. */
    private fun stopCurrentLocked() {
        current?.let { player -> runCatching { player.release() } }
        current = null
    }

    /**
     * Pops entries until one resolves to an existing file and plays it; its end advances the
     * queue. Skips entries that don't resolve or whose file is missing. A track that can't be
     * played (corrupt, 0-byte from an interrupted media sync, or an unsupported format) ends at
     * once, so it's skipped too. Runs only on [runner]; [session] is the epoch this advance
     * belongs to.
     */
    private fun advanceLocked(session: Long) {
        while (queue.isNotEmpty()) {
            val file = resolve(queue.removeFirst())
            if (file == null || !file.isFile) continue // missing media → skip gracefully
            try {
                val player = factory()
                current = player
                player.play(file) {
                    runner {
                        // Inert if this player was replaced/stopped/released in the meantime.
                        if (session != epoch || player !== current) return@runner
                        stopCurrentLocked()
                        advanceLocked(session)
                    }
                }
            } catch (_: Exception) {
                // An exception escaping here would crash the app over one card's sound.
                stopCurrentLocked()
                continue
            }
            return
        }
        // Nothing left to play in this session.
        if (session == epoch) current = null
    }
}

/**
 * Production [MediaPlayback]: one [com.thelightphone.sdk.audio.LightAudioPlayer] per track, the
 * only player Light lets a tool use for files. Main thread only. Keep it obvious: the queue and
 * its races live in [CardAudioPlayer].
 *
 * Card audio is mostly words and sentences read aloud, so it plays as [LightAudioUsage.Speech],
 * at the phone's media volume. While a clip plays, and for 5 seconds after, LightOS's volume
 * keys adjust that volume instead of the ringer's. No usage the SDK offers follows the ringer or
 * is muted with it, so card audio still sounds while the phone is on silent.
 */
class SdkMediaPlayback(audio: LightAudio) : MediaPlayback {
    private val player = audio.newPlayer(LightPlayerSpec(usage = LightAudioUsage.Speech))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun play(file: File, onEnd: () -> Unit) {
        player.setSource(file)
        player.play()
        scope.launch {
            merge(
                player.playbackState.filter { it == LightPlaybackState.Ended },
                player.error.filterNotNull(),
            ).first()
            onEnd()
        }
    }

    override fun release() {
        scope.cancel()
        player.release()
    }
}

/** The production [CardAudioPlayer] runner: the main thread, at once when already on it. */
private fun mainThreadRunner(): (Runnable) -> Unit {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    return { work -> scope.launch { work.run() } }
}
