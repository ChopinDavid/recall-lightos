package com.dvdutch.recall.audio

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Card audio must follow the phone's volume, which on Android comes down to the usage it is
 * played with (see [CardAudioAttributes]).
 *
 * [RealMediaPlayback] needs the Android runtime, so like
 * [com.dvdutch.recall.ui.SyncSetupNavWiringTest] these read the source: coarse, but they fail
 * loudly if card audio goes back to the media volume, or to the notification volume, which
 * Android 14 separated from the ringer's.
 */
class CardAudioVolumeWiringTest {

    // Tests run with the module dir as the working directory.
    private val source = File("src/main/kotlin/com/dvdutch/recall/audio/CardAudioPlayer.kt").readText()

    @Test
    fun `the real player is told what card audio is`() {
        assertTrue(
            source.contains("MediaPlayer().apply { setAudioAttributes(CardAudioAttributes.build()) }"),
            "RealMediaPlayback must play with CardAudioAttributes; a bare MediaPlayer plays at the media volume",
        )
    }

    @Test
    fun `card audio plays as a system sound, whose volume is the ringer's`() {
        val usages = Regex("""setUsage\(AudioAttributes\.(\w+)\)""").findAll(source).map { it.groupValues[1] }.toList()
        assertTrue(
            usages == listOf("USAGE_ASSISTANCE_SONIFICATION"),
            "card audio must play on the stream that follows the ringer, got $usages",
        )
    }
}
