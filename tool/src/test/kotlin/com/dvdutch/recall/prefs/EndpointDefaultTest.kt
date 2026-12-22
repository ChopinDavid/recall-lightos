package com.dvdutch.recall.prefs

import com.dvdutch.recall.BuildConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The sync-endpoint default is BUILD-TYPE scoped (a publishing gate): the shipping
 * (RELEASE) build must ship NO dev server, while DEBUG keeps the host-local emulator
 * hub prefilled so the emulator workflow stays one-tap. The value is threaded through
 * `BuildConfig.DEV_DEFAULT_ENDPOINT`, set per build type in tool/build.gradle.kts.
 *
 * `./gradlew check` runs this suite once per build type (`testDebugUnitTest` and
 * `testReleaseUnitTest`), each time against that build type's own BuildConfig, so it holds
 * both halves of the gate: the dev hub in debug, and an EMPTY endpoint in release.
 */
class EndpointDefaultTest {

    @Test
    fun `debug builds default to the host-local dev hub and release builds to no server`() {
        val expected = if (BuildConfig.DEBUG) "http://10.0.2.2:8080/" else ""
        assertEquals(expected, RecallPreferences.DEFAULT_SYNC_ENDPOINT)
    }

    @Test
    fun `RecallPreferences default mirrors BuildConfig field`() {
        assertEquals(BuildConfig.DEV_DEFAULT_ENDPOINT, RecallPreferences.DEFAULT_SYNC_ENDPOINT)
    }

    @Test
    fun `the default is a valid endpoint`() {
        assertTrue(TextSanitizer.isValidEndpoint(RecallPreferences.DEFAULT_SYNC_ENDPOINT))
    }
}
