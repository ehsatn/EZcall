package app.ezcall.android

import android.content.Context
import android.media.MediaDataSource
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class RecordingMeta(
    val id: String,
    val callId: String,
    val number: String,
    val name: String?,
    val direction: String?,
    val sim: Int?,
    val startedAt: Long,
    val endedAt: Long,
    val durationMs: Long,
    val bytes: Long,
) {
    fun label(): String = name?.takeIf { it.isNotBlank() } ?: number.takeIf { it.isNotBlank() } ?: "Unknown caller"
}

internal fun RecordingMeta.toWire(): JSONObject = JSONObject().apply {
    put("recording", id)
    put("call_id", callId)
    put("number", number)
    if (!name.isNullOrBlank()) put("name", name)
    direction?.takeIf { it.isNotBlank() }?.let { put("direction", it) }
    sim?.let { put("sim", it) }
    put("started_at", startedAt)
    put("ended_at", endedAt)
    put("duration_ms", durationMs)
    put("bytes", bytes)
}

internal data class RecordingSweepResult(val removedParts: Int, val removedRecordings: Int, val recoveredParts: Int = 0)

/** True only when [file] has a complete EZREC1 header and chunk framing up to its exact length. */
internal fun isCompleteEncryptedRecording(file: File): Boolean = runCatching {
    val length = file.length()
    if (length < RecordingChunkCipher.HEADER_BYTES) return false
    RandomAccessFile(file, "r").use { input ->
        val header = ByteArray(RecordingChunkCipher.HEADER_BYTES)
        input.readFully(header)
        if (String(header, 0, RecordingChunkCipher.MAGIC.length, Charsets.US_ASCII) != RecordingChunkCipher.MAGIC) return false
        var position = RecordingChunkCipher.HEADER_BYTES.toLong()
        var chunks = 0
        var lastPlain = 0
        while (position < length) {
            if (length - position < 4) return false
            input.seek(position)
            val lengthBytes = ByteArray(4)
            input.readFully(lengthBytes)
            val chunkLength = java.nio.ByteBuffer.wrap(lengthBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
            if (chunkLength < RecordingChunkCipher.TAG_BYTES ||
                chunkLength > RecordingChunkCipher.CHUNK_BYTES + RecordingChunkCipher.TAG_BYTES) return false
            val plain = chunkLength - RecordingChunkCipher.TAG_BYTES
            if (plain <= 0) return false
            if (chunks > 0 && lastPlain != RecordingChunkCipher.CHUNK_BYTES) return false
            val payloadAt = position + 4
            if (payloadAt + chunkLength > length) return false
            lastPlain = plain
            chunks++
            position = payloadAt + chunkLength
        }
        position == length && chunks > 0 && lastPlain in 1..RecordingChunkCipher.CHUNK_BYTES
    }
}.getOrDefault(false)

/**
 * Cleans the app-private recording directory at startup. A complete `.part` whose ID is in a
 * readable index is first promoted to `.ezrec`: the finalization path commits the index before
 * renaming, so this recovers a crash in that window. Remaining `.part` files are abandoned.
 * Finalized `.ezrec` files are only swept when the metadata index was read successfully (an empty
 * or missing index yields an empty set). When [indexedIds] is null the index was unreadable or the
 * vault key was unavailable, so finalized recordings must be preserved.
 */
internal fun sweepRecordingDirectory(directory: File, indexedIds: Set<String>?): RecordingSweepResult {
    var removedParts = 0
    var removedRecordings = 0
    var recoveredParts = 0
    if (indexedIds != null) {
        indexedIds.forEach { id ->
            if (!id.matches(Regex("[0-9a-fA-F-]{36}"))) return@forEach
            val finalFile = File(directory, "$id.ezrec")
            if (finalFile.exists()) return@forEach
            val partFile = File(directory, "$id.ezrec.part")
            if (partFile.isFile && isCompleteEncryptedRecording(partFile) && partFile.renameTo(finalFile)) {
                recoveredParts++
            }
        }
    }
    directory.listFiles()?.forEach { file ->
        if (!file.isFile) return@forEach
        when {
            file.name.endsWith(".part") -> if (file.delete()) removedParts++
            file.name.endsWith(".ezrec") && indexedIds != null -> {
                val id = file.name.removeSuffix(".ezrec")
                if (id !in indexedIds && file.delete()) removedRecordings++
            }
        }
    }
    return RecordingSweepResult(removedParts, removedRecordings, recoveredParts)
}

/** Startup sweep where a thrown index/key error preserves finalized recordings. */
internal fun sweepRecordingDirectory(directory: File, loadIndexedIds: () -> Set<String>): RecordingSweepResult =
    sweepRecordingDirectory(directory, runCatching(loadIndexedIds).getOrNull())

internal interface RecordingIndexStorage {
    fun exists(): Boolean
    fun readFully(): ByteArray
    fun write(bytes: ByteArray)
    fun delete()
}

private class AtomicRecordingIndexStorage(private val file: AtomicFile) : RecordingIndexStorage {
    override fun exists(): Boolean =
        file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

    override fun readFully(): ByteArray = file.readFully()

    override fun write(bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (error: Throwable) {
            file.failWrite(stream)
            throw error
        }
    }

    override fun delete() {
        runCatching { file.delete() }
        runCatching { file.baseFile.delete() }
        runCatching { File(file.baseFile.path + ".bak").delete() }
        runCatching { File(file.baseFile.path + ".new").delete() }
    }
}

/** Plain-Java atomic index storage used by unit tests without Android framework classes. */
internal class FileRecordingIndexStorage(file: File) : RecordingIndexStorage {
    private val base = file
    private val backup = File(file.path + ".bak")
    private val fresh = File(file.path + ".new")

    override fun exists(): Boolean = base.exists() || backup.exists()

    override fun readFully(): ByteArray {
        if (base.exists()) return base.readBytes()
        if (backup.exists()) {
            val bytes = backup.readBytes()
            runCatching { backup.renameTo(base) }
            return bytes
        }
        throw IOException("Recording index is missing")
    }

    override fun write(bytes: ByteArray) {
        fresh.delete()
        FileOutputStream(fresh).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        backup.delete()
        if (base.exists() && !base.renameTo(backup)) throw IOException("Could not back up recording index")
        if (!fresh.renameTo(base)) {
            if (backup.exists()) backup.renameTo(base)
            throw IOException("Could not replace recording index")
        }
        backup.delete()
    }

    override fun delete() {
        runCatching { base.delete() }
        runCatching { backup.delete() }
        runCatching { fresh.delete() }
    }
}

private fun recordingStorageDirectory(context: Context): File =
    File(context.applicationContext.noBackupFilesDir, RecordingVault.DIR)

/**
 * Owns the app-private recording directory and its encrypted metadata index. Only finalized
 * recordings appear in the index. Finalization commits the index and renames the `.part` file in
 * one store-wide transition lock scope so `list()`/`clearAll()` cannot observe an indexed entry
 * without its final file and prune it as an orphan; startup recovery promotes a complete indexed
 * `.part` left by a crash between those two disk operations. Encrypted stream writes and closes
 * use per-import/per-recording locks and happen outside that transition lock.
 */
internal class RecordingStore internal constructor(
    storageDirectory: File,
    private val keyProvider: () -> SecretKey,
    private val indexStorage: RecordingIndexStorage,
    private val onIndexCommitted: (() -> Unit)? = null,
) {
    private val directory = storageDirectory.also { it.mkdirs() }
    private val lock = Any()
    private val activeImports = mutableSetOf<String>()

    constructor(context: Context) : this(
        storageDirectory = recordingStorageDirectory(context),
        keyProvider = RecordingVault(context)::key,
        indexStorage = AtomicRecordingIndexStorage(AtomicFile(File(recordingStorageDirectory(context), "index.ezidx"))),
    )

    private sealed class IndexLoad {
        object Missing : IndexLoad()
        class Loaded(val entries: List<RecordingMeta>) : IndexLoad()
        class Unreadable(val error: Throwable) : IndexLoad()
    }

    init {
        // Any abandoned partial recording cannot be trusted after a process crash. Finalized files
        // missing from the encrypted index are stray copies, but only when the index itself could
        // be read: a missing vault key or corrupt index must never trigger deletion of recordings.
        val indexedIds: Set<String>? = when (val state = loadIndex()) {
            is IndexLoad.Loaded -> state.entries.mapTo(mutableSetOf()) { it.id }
            is IndexLoad.Unreadable -> null
            is IndexLoad.Missing -> {
                if (!hasFinalizedFiles()) emptySet()
                // A missing index is treated as empty only when the vault key is still available;
                // otherwise preserve finalized files like an unreadable index until key access returns.
                else if (runCatching { keyProvider() }.isSuccess) emptySet() else null
            }
        }
        sweepRecordingDirectory(directory, indexedIds)
    }

    private fun hasFinalizedFiles(): Boolean =
        directory.listFiles()?.any { it.isFile && it.name.endsWith(".ezrec") } == true

    data class ActiveRecording(
        val id: String,
        val meta: RecordingMeta,
        val partFile: File,
        val finalFile: File,
        val ogg: OggOpusWriter,
        val encrypted: EncryptedRecordingOutputStream,
        internal var completed: Boolean = false,
    ) {
        internal val ioLock = Any()
    }

    fun create(callId: String, number: String, name: String?, direction: String?, sim: Int?): ActiveRecording {
        val id = java.util.UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        val finalFile = File(directory, "$id.ezrec")
        val partFile = File(directory, "$id.ezrec.part")
        synchronized(lock) {
            val encrypted = openEncryptedPart(partFile)
            val serial = SecureRandom().nextInt()
            val ogg = try {
                OggOpusWriter(encrypted, serial)
            } catch (error: Throwable) {
                runCatching { encrypted.close() }
                runCatching { partFile.delete() }
                throw error
            }
            return ActiveRecording(
                id = id,
                meta = RecordingMeta(id, callId, number.take(80), name?.take(160), direction, sim, startedAt, 0L, 0L, 0L),
                partFile = partFile,
                finalFile = finalFile,
                ogg = ogg,
                encrypted = encrypted,
            )
        }
    }

    fun finish(active: ActiveRecording, durationMs: Long): RecordingMeta {
        synchronized(active.ioLock) {
            if (active.completed) error("Recording is already finalized")
            try {
                active.ogg.finish()
                active.encrypted.close()
            } catch (error: Throwable) {
                abortActive(active)
                throw error
            }
            val meta = active.meta.copy(endedAt = System.currentTimeMillis(), durationMs = durationMs.coerceAtLeast(0L),
                bytes = active.partFile.length())
            // Commit the index and rename the .part file in the same lock scope so list()/clearAll()
            // cannot observe an indexed entry without its final file and prune it as an orphan. The
            // encrypted stream is already closed above, outside the store-wide transition lock.
            val outcome: Result<RecordingMeta> = synchronized(lock) {
                // Test seam: a process crash after this index commit leaves the complete .part for startup recovery.
                val previous = try {
                    readIndexOrThrow()
                } catch (error: Throwable) {
                    return@synchronized Result.failure(error)
                }
                val entries = previous.toMutableList().apply {
                    removeAll { it.id == meta.id }
                    add(meta)
                }
                try {
                    writeIndex(entries)
                } catch (error: Throwable) {
                    return@synchronized Result.failure(error)
                }
                onIndexCommitted?.invoke()
                if (!active.partFile.renameTo(active.finalFile)) {
                    runCatching { writeIndex(previous) }
                    return@synchronized Result.failure(IOException("Could not finalize recording file"))
                }
                val finalized = meta.copy(bytes = active.finalFile.length())
                active.completed = true
                Result.success(finalized)
            }
            return outcome.getOrElse { error ->
                abortActive(active)
                throw error
            }
        }
    }

    fun abort(active: ActiveRecording) {
        synchronized(active.ioLock) { abortActive(active) }
    }

    private fun abortActive(active: ActiveRecording) {
        if (active.completed) return
        runCatching { active.ogg.finish() }
        runCatching { active.encrypted.close() }
        runCatching { active.partFile.delete() }
        runCatching { active.finalFile.delete() }
    }

    fun list(): List<RecordingMeta> = synchronized(lock) {
        val entries = when (val state = loadIndex()) {
            is IndexLoad.Loaded -> state.entries
            // Never rewrite an unreadable index as empty; that would discard metadata for files
            // that may still be recoverable once the vault key is available.
            is IndexLoad.Missing, is IndexLoad.Unreadable -> return emptyList()
        }
        val existing = entries.filter { meta ->
            if (runCatching { finalFile(meta.id).exists() }.getOrDefault(false)) true
            else recoverIndexedPart(meta.id)
        }
        if (existing.size != entries.size) writeIndex(existing)
        existing.sortedByDescending { it.startedAt }
    }

    private fun recoverIndexedPart(id: String): Boolean {
        val finalFile = finalFile(id)
        if (finalFile.exists()) return true
        val partFile = File(directory, "$id.ezrec.part")
        return partFile.isFile && isCompleteEncryptedRecording(partFile) && partFile.renameTo(finalFile)
    }

    fun delete(id: String): Boolean {
        val removed = synchronized(lock) {
            val entries = when (val state = loadIndex()) {
                is IndexLoad.Loaded -> state.entries.toMutableList()
                is IndexLoad.Missing -> mutableListOf()
                is IndexLoad.Unreadable -> null
            }
            val removed = entries?.removeAll { it.id == id } ?: false
            finalFile(id).delete()
            if (removed) writeIndex(entries!!)
            removed
        }
        if (removed) notifyChanged()
        return removed
    }

    /**
     * Removes every local recording, for example when the Receiver forgets the Sending phone.
     * Callers must stop/abort active imports and wait for their I/O tasks to drain first; the
     * Receiver does this on the recording worker before clearing.
     */
    fun clearAll() {
        synchronized(lock) {
            directory.listFiles()?.forEach { file ->
                if (file.isFile && (file.name.endsWith(".ezrec") || file.name.endsWith(".part") ||
                        file.name.startsWith("index.ezidx"))) file.delete()
            }
            // Delete the index explicitly as well, including AtomicFile's transaction files.
            runCatching { indexStorage.delete() }
        }
        notifyChanged()
    }

    fun fileFor(id: String): File = finalFile(id)

    /** Opens a decrypted random-access view; the caller must close it. */
    fun open(id: String): EncryptedRecordingFile {
        val file = finalFile(id)
        check(file.exists()) { "Recording is missing" }
        return EncryptedRecordingFile(RandomAccessFile(file, "r"), keyProvider())
    }

    fun dataSource(id: String): MediaDataSource = RecordingDataSource(this, id)

    class ActiveImport(
        val meta: RecordingMeta,
        val partFile: File,
        val finalFile: File,
        val output: EncryptedRecordingOutputStream,
        internal var completed: Boolean = false,
        internal var aborted: Boolean = false,
    ) {
        internal val ioLock = Any()
    }

    /** Opens a local encrypted file for a recording downloaded from the paired Sender. */
    fun beginImport(meta: RecordingMeta): ActiveImport {
        val id = meta.id
        require(id.matches(Regex("[0-9a-fA-F-]{36}"))) { "Invalid recording id" }
        synchronized(lock) {
            val finalFile = File(directory, "$id.ezrec")
            check(!finalFile.exists()) { "Recording already exists" }
            check(id !in activeImports) { "Recording import is already active" }
            val partFile = File(directory, "$id.ezrec.part")
            val output = openEncryptedPart(partFile)
            activeImports += id
            return ActiveImport(meta, partFile, finalFile, output)
        }
    }

    fun appendImport(active: ActiveImport, bytes: ByteArray) {
        // Encryption and the buffered file write are serialized only with this import's own
        // finalize/abort, never with the store-wide index transition lock or other imports.
        synchronized(active.ioLock) {
            check(!active.completed && !active.aborted) { "Recording import is already finalized" }
            active.output.write(bytes)
        }
    }

    fun finishImport(active: ActiveImport): RecordingMeta {
        val result = synchronized(active.ioLock) {
            if (active.completed || active.aborted) error("Recording import is already finalized")
            try {
                active.output.close()
            } catch (error: Throwable) {
                abortImportLocked(active)
                throw error
            }
            val meta = active.meta.copy(bytes = active.partFile.length(), endedAt = active.meta.endedAt.takeIf { it > 0 }
                ?: System.currentTimeMillis())
            val outcome: Result<RecordingMeta> = synchronized(lock) {
                val previous = try {
                    readIndexOrThrow()
                } catch (error: Throwable) {
                    return@synchronized Result.failure(error)
                }
                val entries = previous.toMutableList().apply {
                    removeAll { it.id == meta.id }
                    add(meta)
                }
                try {
                    writeIndex(entries)
                } catch (error: Throwable) {
                    return@synchronized Result.failure(error)
                }
                if (active.finalFile.exists() || !active.partFile.renameTo(active.finalFile)) {
                    runCatching { writeIndex(previous) }
                    return@synchronized Result.failure(IOException("Could not finalize downloaded recording"))
                }
                val finalized = meta.copy(bytes = active.finalFile.length())
                active.completed = true
                activeImports.remove(meta.id)
                Result.success(finalized)
            }
            outcome.getOrElse { error ->
                abortImportLocked(active)
                throw error
            }
        }
        notifyChanged()
        return result
    }

    fun abortImport(active: ActiveImport) {
        synchronized(active.ioLock) { abortImportLocked(active) }
    }

    /** Requires [ActiveImport.ioLock]. Keeps the id reserved until close and delete complete. */
    private fun abortImportLocked(active: ActiveImport) {
        if (active.completed || active.aborted) return
        active.aborted = true
        runCatching { active.output.close() }
        runCatching { active.partFile.delete() }
        // A finalized file is only created by this import inside finishImport's lock scope; an
        // existing pre-finalized file is refused in beginImport and never deleted here.
        synchronized(lock) { activeImports.remove(active.meta.id) }
    }

    private fun openEncryptedPart(partFile: File): EncryptedRecordingOutputStream {
        val sink = try {
            partFile.outputStream().buffered(16 * 1024)
        } catch (error: Throwable) {
            runCatching { partFile.delete() }
            throw error
        }
        return try {
            EncryptedRecordingOutputStream(sink, keyProvider())
        } catch (error: Throwable) {
            runCatching { sink.close() }
            runCatching { partFile.delete() }
            throw error
        }
    }

    private fun finalFile(id: String): File {
        require(id.matches(Regex("[0-9a-fA-F-]{36}"))) { "Invalid recording id" }
        return File(directory, "$id.ezrec")
    }

    private fun loadIndex(): IndexLoad {
        // AtomicFile/file storage may still be able to restore its .bak after an interrupted replacement.
        if (!indexStorage.exists()) return IndexLoad.Missing
        return try {
            val stored = indexStorage.readFully()
            require(stored.isNotEmpty()) { "Recording index is empty" }
            val plain = openIndex(stored)
            val array = JSONArray(String(plain, Charsets.UTF_8))
            val entries = buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    add(
                        RecordingMeta(
                            id = item.getString("id"),
                            callId = item.optString("callId"),
                            number = item.optString("number"),
                            name = item.optString("name").takeIf { it.isNotBlank() },
                            direction = item.optString("direction").takeIf { it.isNotBlank() },
                            sim = item.optInt("sim", -1).takeIf { it >= 0 },
                            startedAt = item.optLong("startedAt"),
                            endedAt = item.optLong("endedAt"),
                            durationMs = item.optLong("durationMs"),
                            bytes = item.optLong("bytes"),
                        )
                    )
                }
            }
            IndexLoad.Loaded(entries)
        } catch (error: Throwable) {
            IndexLoad.Unreadable(error)
        }
    }

    /** Returns the metadata for a write operation; never treats an unreadable index as empty. */
    private fun readIndexOrThrow(): List<RecordingMeta> = when (val state = loadIndex()) {
        is IndexLoad.Loaded -> state.entries
        is IndexLoad.Missing -> emptyList()
        is IndexLoad.Unreadable -> throw IOException("Recording index is unreadable", state.error)
    }

    private fun removeIndexEntry(id: String) {
        synchronized(lock) {
            val entries = readIndexOrThrow().toMutableList()
            if (entries.removeAll { it.id == id }) writeIndex(entries)
        }
    }

    private fun writeIndex(entries: List<RecordingMeta>) {
        val array = JSONArray()
        entries.forEach { meta ->
            array.put(JSONObject().apply {
                put("id", meta.id)
                put("callId", meta.callId)
                put("number", meta.number)
                put("name", meta.name.orEmpty())
                put("direction", meta.direction.orEmpty())
                if (meta.sim != null) put("sim", meta.sim)
                put("startedAt", meta.startedAt)
                put("endedAt", meta.endedAt)
                put("durationMs", meta.durationMs)
                put("bytes", meta.bytes)
            })
        }
        val plain = array.toString().toByteArray(Charsets.UTF_8)
        val sealed = sealIndex(plain, keyProvider())
        indexStorage.write(sealed)
    }

    private fun sealIndex(plain: ByteArray, key: SecretKey): ByteArray {
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        val body = cipher.doFinal(plain)
        return byteArrayOf(*INDEX_MAGIC.toByteArray(Charsets.US_ASCII), *nonce, *body)
    }

    private fun openIndex(stored: ByteArray): ByteArray {
        require(stored.size >= IndexFormat.HEADER + 16) { "Recording index is incomplete" }
        require(String(stored, 0, INDEX_MAGIC.length, Charsets.US_ASCII) == INDEX_MAGIC) { "Recording index magic mismatch" }
        val nonce = stored.copyOfRange(INDEX_MAGIC.length, IndexFormat.HEADER)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(128, nonce))
        return cipher.doFinal(stored, IndexFormat.HEADER, stored.size - IndexFormat.HEADER)
    }

    private object IndexFormat {
        const val HEADER = 5 + 12
    }

    companion object {
        private const val INDEX_MAGIC = "EZIX1"
        private val listeners = CopyOnWriteArrayList<() -> Unit>()
        @Volatile private var instance: RecordingStore? = null

        fun readWire(packet: JSONObject): RecordingMeta? {
            val id = (packet.opt("recording") as? String)?.takeIf { it.matches(Regex("[0-9a-fA-F-]{36}")) }
                ?: return null
            val startedAt = packet.optLong("started_at")
            val durationMs = packet.optLong("duration_ms")
            val bytes = packet.optLong("bytes")
            if (startedAt <= 0 || durationMs !in 0..86_400_000L || bytes !in 0..1_000_000_000L) return null
            return RecordingMeta(
                id = id,
                callId = packet.optString("call_id").take(40),
                number = packet.optString("number").take(80),
                name = packet.optString("name").takeIf { it.isNotBlank() }?.take(160),
                direction = packet.optString("direction").takeIf { it.isNotBlank() }?.take(16),
                sim = (packet.opt("sim") as? Int)?.takeIf { it >= 0 },
                startedAt = startedAt,
                endedAt = packet.optLong("ended_at").coerceAtLeast(startedAt),
                durationMs = durationMs,
                bytes = bytes,
            )
        }

        fun get(context: Context): RecordingStore {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                return RecordingStore(context).also { instance = it }
            }
        }

        fun addListener(listener: () -> Unit) { listeners.addIfAbsent(listener) }
        fun removeListener(listener: () -> Unit) { listeners.remove(listener) }
        fun notifyChanged() { listeners.forEach { it() } }
    }
}

/** MediaDataSource that decrypts recording chunks on demand for MediaPlayer/MediaExtractor. */
internal class RecordingDataSource(
    private val store: RecordingStore,
    private val id: String,
) : MediaDataSource() {
    private val reader = store.open(id)

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
        reader.readAt(position, buffer, offset, size)

    // MediaDataSource reports long sizes; keep the full 64-bit length for playback/seek.
    override fun getSize(): Long = reader.size

    override fun close() = reader.close()
}
