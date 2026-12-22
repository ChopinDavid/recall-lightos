package com.dvdutch.recall.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/**
 * How long [serverAnswers] waits for the sync server to accept a connection. A server on the
 * home network answers in milliseconds, and one behind a VPN or a TLS proxy in well under a
 * second, so this only runs out when the server can't be reached at all.
 */
internal const val SERVER_PROBE_TIMEOUT_MS = 2_000

/** The host and port [serverAnswers] connects to for an endpoint. */
internal data class ProbeTarget(val host: String, val port: Int)

/**
 * The host and port to try for [endpoint], with the scheme's default port when it names
 * none (80 for http, 443 for https). Null when the endpoint can't be read as an http(s) URL.
 */
internal fun probeTarget(endpoint: String): ProbeTarget? {
    val uri = runCatching { URI(endpoint.trim()) }.getOrNull() ?: return null
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
    val port = when {
        uri.port > 0 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> return null
    }
    return ProbeTarget(host, port)
}

/**
 * Where probes run. A probe that outlives its wait (a slow name lookup, say) finishes here on
 * its own instead of holding up the sync that asked.
 */
private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * Whether anything accepts a connection at [endpoint]'s host and port, within [timeoutMs].
 *
 * [SyncController] asks before every sync and login. rslib's own client waits out a 30 s
 * stall timeout for a server that never answers, holding the engine lane (and, for a sync,
 * the collection) all the while, so a phone away from the server's network sat on "…" each
 * time it opened a deck. This is a plain TCP connect on [Dispatchers.IO], nowhere near the
 * engine; it proves only that the server is there, and rslib does the rest as before. An
 * endpoint that can't be read counts as answering, so rslib reports what is wrong with it.
 */
internal suspend fun serverAnswers(endpoint: String, timeoutMs: Int = SERVER_PROBE_TIMEOUT_MS): Boolean {
    val target = probeTarget(endpoint) ?: return true
    val attempt = probeScope.async {
        runCatching {
            Socket().use { it.connect(InetSocketAddress(target.host, target.port), timeoutMs) }
            true
        }.getOrDefault(false)
    }
    // The connect has its own timeout; this one also bounds the name lookup before it.
    return withTimeoutOrNull(timeoutMs + PROBE_LOOKUP_GRACE_MS) { attempt.await() } ?: run {
        attempt.cancel()
        false
    }
}

/** Extra time [serverAnswers] allows for resolving a host name before it stops waiting. */
private const val PROBE_LOOKUP_GRACE_MS = 500L

/**
 * A login skipped because nothing answered at [endpoint] ([serverAnswers]).
 * [SyncFailure.classify] explains it like rslib's own network error.
 */
class SyncServerUnreachableException(val endpoint: String) : Exception("no answer from the sync server at $endpoint")
