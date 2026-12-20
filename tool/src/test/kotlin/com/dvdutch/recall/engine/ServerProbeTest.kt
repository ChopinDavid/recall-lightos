package com.dvdutch.recall.engine

import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [probeTarget] and [serverAnswers]: the quick check that a sync server is there at all. */
class ServerProbeTest {

    @Test
    fun `the target is the endpoint's host and port`() {
        assertEquals(ProbeTarget("192.168.1.20", 8080), probeTarget("http://192.168.1.20:8080/"))
        assertEquals(ProbeTarget("sync.example.com", 27701), probeTarget(" https://sync.example.com:27701/ "))
    }

    @Test
    fun `an endpoint without a port uses its scheme's`() {
        assertEquals(ProbeTarget("sync.example.com", 443), probeTarget("https://sync.example.com/"))
        assertEquals(ProbeTarget("10.0.2.2", 80), probeTarget("http://10.0.2.2/"))
    }

    @Test
    fun `an endpoint that isn't an http URL has no target`() {
        assertNull(probeTarget(""))
        assertNull(probeTarget("not a url"))
        assertNull(probeTarget("ftp://example.com/"))
    }

    @Test
    fun `a listening server answers`() {
        ServerSocket(0).use { server ->
            assertTrue(runBlocking { serverAnswers("http://127.0.0.1:${server.localPort}/") })
        }
    }

    @Test
    fun `a port nobody listens on doesn't`() {
        val port = ServerSocket(0).use { it.localPort } // bound, then closed again
        assertFalse(runBlocking { serverAnswers("http://127.0.0.1:$port/") })
    }

    @Test
    fun `an endpoint it can't read is left for rslib to report`() {
        assertTrue(runBlocking { serverAnswers("not a url") })
    }
}
