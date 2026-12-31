package com.dvdutch.recall.audio

import com.thelightphone.sdk.audio.LightAudioUsage
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What card audio tells the SDK it is decides which volume it plays at, and which one the volume
 * keys adjust while it plays (see [SdkMediaPlayback]).
 *
 * [SdkMediaPlayback] needs the Android runtime, so like
 * [com.dvdutch.recall.ui.SyncSetupNavWiringTest] this reads the source: coarse, but it fails
 * loudly if card audio starts to play as an alarm or a call.
 */
class CardAudioVolumeWiringTest {

    // Tests run with the module dir as the working directory.
    private val source = File("src/main/kotlin/com/dvdutch/recall/audio/CardAudioPlayer.kt").readText()

    @Test
    fun `card audio plays as speech`() {
        val usages = Regex("""usage = LightAudioUsage\.(\w+)""").findAll(source).map { it.groupValues[1] }.toList()
        assertEquals(listOf(LightAudioUsage.Speech.name), usages)
    }
}
