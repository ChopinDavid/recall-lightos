package com.dvdutch.recall.engine

import anki.sync.SyncAuth
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import net.ankiweb.rsdroid.testing.RustBackendLoader
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

class EngineHolderTest {

    /**
     * rslib's media sync thread takes the collection for granted. Closed before the thread got
     * to it, the thread crashed and the engine refused every call after that. Many rounds,
     * since it takes the right moment; the endpoint doesn't matter, so nothing answers there.
     */
    @Test
    fun `closing the collection right after a media sync starts leaves the engine working`() {
        EngineHolder.nativeLoader = { RustBackendLoader.ensureSetup() }
        val dir = Files.createTempDirectory("recall-engine-holder")
        val path = dir.resolve("collection.anki2").toString()
        val auth = SyncAuth.newBuilder().setHkey("key").setEndpoint("http://127.0.0.1:1/").build()
        try {
            runBlocking {
                withContext(EngineHolder.lane) {
                    repeat(50) {
                        EngineHolder.openCollection(path)
                        EngineHolder.backend().syncMedia(auth)
                        EngineHolder.closeCollection()
                    }
                    EngineHolder.openCollection(path)
                    assertTrue(EngineHolder.backend().deckTree(0).childrenCount >= 1)
                    EngineHolder.closeCollection()
                }
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
