package app.ezcall.receiver

import app.ezcall.android.FileRecordingIndexStorage
import app.ezcall.android.RecordingLanOffer
import app.ezcall.android.RecordingMeta
import app.ezcall.android.RecordingStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec

class RecordingImportPreparationTest {
    private val key = SecretKeySpec(ByteArray(32) { (it + 5).toByte() }, "AES")

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun meta(id: String) = RecordingMeta(
        id = id,
        callId = "call-1",
        number = "+10000000000",
        name = "Test",
        direction = "out",
        sim = 0,
        startedAt = 1_000L,
        endedAt = 0L,
        durationMs = 0L,
        bytes = 0L,
    )

    private fun store(directory: File): RecordingStore =
        RecordingStore(directory, { key }, FileRecordingIndexStorage(File(directory, "index.ezidx")))

    private fun token(id: String, keyBytes: ByteArray): PendingRecordingImport =
        PendingRecordingImport(
            generation = 1L,
            requestId = "request-1",
            meta = meta(id),
            offer = RecordingLanOffer(id, 10L, keyBytes, listOf(InetSocketAddress("192.168.1.5", 49152))),
            startedAt = 1_000L,
            progressAt = 2_000L,
        )

    @Test
    fun teardownBeforeQueuedPreparationAbortsOpenedImportAndWipesKey() {
        val directory = tempDir("ezcall-prep-teardown-queued")
        val store = store(directory)
        val id = "11111111-1111-1111-1111-111111111111"
        val keyBytes = ByteArray(32) { (it + 1).toByte() }
        val token = token(id, keyBytes)

        // Service teardown cancels the token before the queued I/O preparation task runs. The
        // worker still executes the already-submitted task, so it must abort beginImport itself.
        assertNull(token.cancel())
        assertTrue("offer key must be wiped on teardown", keyBytes.all { it == 0.toByte() })

        var prepared = false
        var failed = false
        RecordingImportPreparation(
            store = store,
            token = token,
            onPrepared = { prepared = true },
            onFailed = { failed = true },
        ).run()

        assertFalse(prepared)
        assertFalse(failed)
        assertTrue("cancelled preparation must not leave a .part file",
            directory.listFiles().orEmpty().none { it.name.endsWith(".part") })
        // The recording id was released, so a later retry can import it normally.
        val retry = store.beginImport(meta(id))
        store.appendImport(retry, byteArrayOf(1, 2, 3))
        assertEquals(id, store.finishImport(retry).id)
        assertTrue(File(directory, "$id.ezrec").isFile)
    }

    @Test
    fun teardownAfterStagingReturnsImportForWorkerAbortAndWipesKey() {
        val directory = tempDir("ezcall-prep-teardown-staged")
        val store = store(directory)
        val id = "22222222-2222-2222-2222-222222222222"
        val keyBytes = ByteArray(32) { (it + 2).toByte() }
        val token = token(id, keyBytes)

        var prepared = false
        RecordingImportPreparation(
            store = store,
            token = token,
            onPrepared = { prepared = true },
            onFailed = { error("preparation unexpectedly failed") },
        ).run()
        assertTrue(prepared)
        assertTrue(File(directory, "$id.ezrec.part").isFile)

        // Teardown before the main handoff cancels and hands the staged import back for abort.
        val staged = token.cancel()
        assertNotNull(staged)
        assertTrue("offer key must be wiped when handoff did not happen", keyBytes.all { it == 0.toByte() })
        assertNull("cancelled token must not hand off the import", token.claim(true))

        store.abortImport(staged!!)
        assertFalse(File(directory, "$id.ezrec.part").exists())
        val retry = store.beginImport(meta(id))
        store.abortImport(retry)
    }

    @Test
    fun handedOffImportKeepsKeyOwnershipWithDownloadClient() {
        val directory = tempDir("ezcall-prep-handoff")
        val store = store(directory)
        val id = "33333333-3333-3333-3333-333333333333"
        val keyBytes = ByteArray(32) { (it + 3).toByte() }
        val token = token(id, keyBytes)

        RecordingImportPreparation(
            store = store,
            token = token,
            onPrepared = {},
            onFailed = { error("preparation unexpectedly failed") },
        ).run()
        val claimed = token.claim(true)
        assertNotNull(claimed)
        assertNull(token.cancel())
        assertTrue("client-owned transfer key must survive a stale teardown cancel",
            keyBytes.any { it != 0.toByte() })
        keyBytes.fill(0)
        store.abortImport(claimed!!)
    }
}
