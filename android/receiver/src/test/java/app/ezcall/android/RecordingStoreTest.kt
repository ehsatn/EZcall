package app.ezcall.android

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.spec.SecretKeySpec

class RecordingStoreTest {
    private val key = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile().apply { deleteOnExit() }

    private fun meta(id: String = "11111111-1111-1111-1111-111111111111") = RecordingMeta(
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

    private class FlakyStorage(private val delegate: RecordingIndexStorage) : RecordingIndexStorage {
        var failWrite = false
        override fun exists(): Boolean = delegate.exists()
        override fun readFully(): ByteArray = delegate.readFully()
        override fun write(bytes: ByteArray) {
            if (failWrite) throw IOException("index write failed")
            delegate.write(bytes)
        }
        override fun delete() = delegate.delete()
    }

    @Test
    fun concurrentListDuringFinishWaitsForRenameAndSeesFinalizedRecording() {
        val directory = tempDir("ezcall-store-race")
        val storage = FileRecordingIndexStorage(File(directory, "index.ezidx"))
        val listStarted = CountDownLatch(1)
        val listDone = CountDownLatch(1)
        var listed: List<RecordingMeta>? = null
        lateinit var store: RecordingStore
        store = RecordingStore(directory, { key }, storage) {
            val reader = Thread {
                listStarted.countDown()
                listed = store.list()
                listDone.countDown()
            }
            reader.start()
            check(listStarted.await(1, TimeUnit.SECONDS))
            check(!listDone.await(80, TimeUnit.MILLISECONDS)) {
                "list() must not run between index commit and rename"
            }
        }
        val active = store.create("call-1", "+10000000000", "Test", "out", 0)
        active.ogg.writePacket(byteArrayOf(1, 2, 3, 4))
        val meta = store.finish(active, 20L)

        assertTrue(listDone.await(1, TimeUnit.SECONDS))
        assertTrue(File(directory, "${meta.id}.ezrec").isFile)
        assertFalse(File(directory, "${meta.id}.ezrec.part").exists())
        assertTrue(listed.orEmpty().any { it.id == meta.id })
    }

    @Test
    fun crashAfterIndexCommitRecoversCompletePartOnNextStart() {
        val directory = tempDir("ezcall-store-crash")
        val storage = FileRecordingIndexStorage(File(directory, "index.ezidx"))
        lateinit var store: RecordingStore
        store = RecordingStore(directory, { key }, storage) { throw IllegalStateException("simulated crash") }
        val active = store.create("call-1", "+10000000000", "Test", "out", 0)
        active.ogg.writePacket(byteArrayOf(5, 6, 7))

        assertTrue(runCatching { store.finish(active, 20L) }.isFailure)
        val part = File(directory, "${active.id}.ezrec.part")
        val finalFile = File(directory, "${active.id}.ezrec")
        assertTrue(part.isFile)
        assertFalse(finalFile.exists())

        val recovered = RecordingStore(directory, { key }, storage)
        assertTrue(finalFile.isFile)
        assertFalse(part.exists())
        assertTrue(recovered.list().any { it.id == active.id })
    }

    @Test
    fun missingIndexWithUnavailableKeyPreservesFinalizedRecordings() {
        val directory = tempDir("ezcall-store-missing-key")
        val id = "22222222-2222-2222-2222-222222222222"
        val finalized = File(directory, "$id.ezrec").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val storage = FileRecordingIndexStorage(File(directory, "index.ezidx"))
        var keyCalls = 0

        RecordingStore(directory, { keyCalls++; throw IllegalStateException("vault key unavailable") }, storage)
        assertEquals(1, keyCalls)
        assertTrue(finalized.isFile)

        // Once the key is available the missing index is legitimately empty, matching prior semantics.
        RecordingStore(directory, { key }, storage)
        assertFalse(finalized.exists())
    }

    @Test
    fun beginImportRefusesExistingFinalizedIdAndPreservesFile() {
        val directory = tempDir("ezcall-store-import-existing")
        val id = "33333333-3333-3333-3333-333333333333"
        val storage = FileRecordingIndexStorage(File(directory, "index.ezidx"))
        val store = RecordingStore(directory, { key }, storage)
        val finalized = File(directory, "$id.ezrec").apply { writeBytes(byteArrayOf(9, 8, 7)) }

        val result = runCatching { store.beginImport(meta(id)) }
        assertTrue(result.isFailure)
        assertArrayEquals(byteArrayOf(9, 8, 7), finalized.readBytes())
        assertFalse(File(directory, "$id.ezrec.part").exists())
    }

    @Test
    fun secondActiveImportForSameIdIsRefusedWithoutTouchingFirst() {
        val directory = tempDir("ezcall-store-import-active")
        val storage = FileRecordingIndexStorage(File(directory, "index.ezidx"))
        val store = RecordingStore(directory, { key }, storage)
        val id = "44444444-4444-4444-4444-444444444444"
        val active = store.beginImport(meta(id))
        store.appendImport(active, byteArrayOf(1, 2, 3))
        assertTrue(runCatching { store.beginImport(meta(id)) }.isFailure)
        val finalized = store.finishImport(active)
        assertEquals(id, finalized.id)
        assertTrue(File(directory, "$id.ezrec").isFile)
        store.abortImport(active)
        assertTrue("abort after successful finish must keep the finalized file", File(directory, "$id.ezrec").isFile)
    }

    @Test
    fun finishIndexWriteFailureDeletesPartFile() {
        val directory = tempDir("ezcall-store-finish-failure")
        val storage = FlakyStorage(FileRecordingIndexStorage(File(directory, "index.ezidx")))
        val store = RecordingStore(directory, { key }, storage)
        val active = store.create("call-1", "+10000000000", "Test", "out", 0)
        active.ogg.writePacket(byteArrayOf(1, 2, 3))
        storage.failWrite = true

        assertTrue(runCatching { store.finish(active, 20L) }.isFailure)
        assertFalse(File(directory, "${active.id}.ezrec.part").exists())
        assertFalse(File(directory, "${active.id}.ezrec").exists())
    }

    @Test
    fun finishImportIndexWriteFailureDeletesPartFile() {
        val directory = tempDir("ezcall-store-import-failure")
        val storage = FlakyStorage(FileRecordingIndexStorage(File(directory, "index.ezidx")))
        val store = RecordingStore(directory, { key }, storage)
        val id = "77777777-7777-7777-7777-777777777777"
        val active = store.beginImport(meta(id))
        store.appendImport(active, byteArrayOf(1, 2, 3))
        storage.failWrite = true

        assertTrue(runCatching { store.finishImport(active) }.isFailure)
        assertFalse(File(directory, "$id.ezrec.part").exists())
        assertFalse(File(directory, "$id.ezrec").exists())
        // A failed import releases its id for a later retry.
        storage.failWrite = false
        val retry = store.beginImport(meta(id))
        store.appendImport(retry, byteArrayOf(4, 5))
        assertEquals(id, store.finishImport(retry).id)
    }

    @Test
    fun finishIndexReadFailureDeletesPartFile() {
        val directory = tempDir("ezcall-store-read-failure")
        val delegate = FileRecordingIndexStorage(File(directory, "index.ezidx"))
        var failRead = false
        val storage = object : RecordingIndexStorage {
            override fun exists(): Boolean = true
            override fun readFully(): ByteArray {
                if (failRead) throw IOException("index read failed")
                return delegate.readFully()
            }
            override fun write(bytes: ByteArray) = delegate.write(bytes)
            override fun delete() = delegate.delete()
        }
        val store = RecordingStore(directory, { key }, storage)
        val active = store.create("call-1", "+10000000000", "Test", "out", 0)
        active.ogg.writePacket(byteArrayOf(1, 2, 3))
        failRead = true

        assertTrue(runCatching { store.finish(active, 20L) }.isFailure)
        assertFalse(File(directory, "${active.id}.ezrec.part").exists())
        assertFalse(File(directory, "${active.id}.ezrec").exists())
    }

    @Test
    fun createAndBeginImportCleanPartWhenKeyFails() {
        val directory = tempDir("ezcall-store-key-failure")
        val storage = FileRecordingIndexStorage(File(directory, "index.ezidx"))
        var unavailable = false
        val store = RecordingStore(directory, {
            if (unavailable) throw IllegalStateException("key locked")
            key
        }, storage)

        unavailable = true
        assertTrue(runCatching { store.create("call-1", "+10000000000", "Test", "out", 0) }.isFailure)
        assertTrue(directory.listFiles().orEmpty().none { it.name.endsWith(".part") })
        assertTrue(runCatching { store.beginImport(meta()) }.isFailure)
        assertTrue(directory.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun invalidPartIsDeletedInsteadOfRecovered() {
        val directory = tempDir("ezcall-store-bad-part")
        val id = "55555555-5555-5555-5555-555555555555"
        val storage = FileRecordingIndexStorage(File(directory, "index.ezidx"))
        val partial = File(directory, "$id.ezrec.part").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val result = sweepRecordingDirectory(directory, setOf(id))
        assertFalse(partial.exists())
        assertEquals(1, result.removedParts)
        assertEquals(0, result.recoveredParts)
    }

    @Test
    fun appendImportDoesNotWaitBehindFinalizeIndexWrite() {
        val directory = tempDir("ezcall-store-lock-split")
        val delegate = FileRecordingIndexStorage(File(directory, "index.ezidx"))
        val blockWrites = AtomicBoolean(false)
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val storage = object : RecordingIndexStorage {
            override fun exists(): Boolean = delegate.exists()
            override fun readFully(): ByteArray = delegate.readFully()
            override fun write(bytes: ByteArray) {
                if (blockWrites.get()) {
                    writeEntered.countDown()
                    check(releaseWrite.await(5, TimeUnit.SECONDS))
                }
                delegate.write(bytes)
            }
            override fun delete() = delegate.delete()
        }
        val store = RecordingStore(directory, { key }, storage)
        val idFirst = "88888888-8888-8888-8888-888888888888"
        val idSecond = "99999999-9999-9999-9999-999999999999"
        val first = store.beginImport(meta(idFirst))
        store.appendImport(first, byteArrayOf(1, 2, 3))
        val second = store.beginImport(meta(idSecond))
        store.appendImport(second, byteArrayOf(4))

        blockWrites.set(true)
        val finishError = AtomicReference<Throwable?>()
        val firstFinished = CountDownLatch(1)
        val finishThread = Thread {
            try {
                store.finishImport(first)
            } catch (error: Throwable) {
                finishError.set(error)
            }
            firstFinished.countDown()
        }.apply { start() }
        try {
            assertTrue(writeEntered.await(1, TimeUnit.SECONDS))
            val appendDone = CountDownLatch(1)
            val appendError = AtomicReference<Throwable?>()
            val appendThread = Thread {
                try {
                    store.appendImport(second, byteArrayOf(5, 6))
                } catch (error: Throwable) {
                    appendError.set(error)
                }
                appendDone.countDown()
            }.apply { start() }
            assertTrue("appendImport must not wait for the store index transition lock",
                appendDone.await(1, TimeUnit.SECONDS))
            assertNull(appendError.get())
            appendThread.join(1_000)
        } finally {
            releaseWrite.countDown()
        }
        assertTrue(firstFinished.await(2, TimeUnit.SECONDS))
        assertNull(finishError.get())
        val finalized = store.finishImport(second)
        assertEquals(idSecond, finalized.id)
        assertTrue(File(directory, "$idSecond.ezrec").isFile)
    }

    @Test
    fun deleteNotifiesListenersOutsideStoreLock() {
        val directory = tempDir("ezcall-store-listener")
        val storage = FileRecordingIndexStorage(File(directory, "index.ezidx"))
        val store = RecordingStore(directory, { key }, storage)
        val id = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
        val active = store.beginImport(meta(id))
        store.appendImport(active, byteArrayOf(1, 2))
        store.finishImport(active)

        val listenerReturnedWhileLockFree = AtomicBoolean(false)
        var worker: Thread? = null
        val listener: () -> Unit = {
            val workerDone = CountDownLatch(1)
            val thread = Thread {
                runCatching { store.list() }
                workerDone.countDown()
            }
            worker = thread
            thread.start()
            listenerReturnedWhileLockFree.set(workerDone.await(1, TimeUnit.SECONDS))
        }
        RecordingStore.addListener(listener)
        try {
            assertTrue(store.delete(id))
            assertTrue("store listeners must run outside the store lock", listenerReturnedWhileLockFree.get())
        } finally {
            RecordingStore.removeListener(listener)
            worker?.join(2_000)
        }
    }

    @Test
    fun completePartForIndexedIdIsRecoveredBySweep() {
        val directory = tempDir("ezcall-store-good-part")
        val id = "66666666-6666-6666-6666-666666666666"
        val source = File(directory, "$id.ezrec.part")
        source.outputStream().use { sink ->
            EncryptedRecordingOutputStream(sink, key).use { it.write(ByteArray(5_000) { 3 }) }
        }
        val result = sweepRecordingDirectory(directory, setOf(id))
        assertFalse(source.exists())
        assertTrue(File(directory, "$id.ezrec").isFile)
        assertEquals(1, result.recoveredParts)
        assertEquals(0, result.removedParts)
    }
}
