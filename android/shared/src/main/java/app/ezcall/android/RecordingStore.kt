package app.ezcall.android

import android.content.Context
import android.media.MediaDataSource
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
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

internal data class RecordingSweepResult(val removedParts: Int, val removedRecordings: Int)

/**
 * Cleans the app-private recording directory at startup. `.part` files are always abandoned.
 * Finalized `.ezrec` files are only swept when the metadata index was read successfully (an empty
 * or missing index yields an empty set). When [indexedIds] is null the index was unreadable or the
 * vault key was unavailable, so finalized recordings must be preserved.
 */
internal fun sweepRecordingDirectory(directory: File, indexedIds: Set<String>?): RecordingSweepResult {
    var removedParts = 0
    var removedRecordings = 0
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
    return RecordingSweepResult(removedParts, removedRecordings)
}

/** Startup sweep where a thrown index/key error preserves finalized recordings. */
internal fun sweepRecordingDirectory(directory: File, loadIndexedIds: () -> Set<String>): RecordingSweepResult =
    sweepRecordingDirectory(directory, runCatching(loadIndexedIds).getOrNull())

/**
 * Owns the app-private recording directory and its encrypted metadata index. Only finalized
 * recordings appear in the index; an interrupted `.part` file is removed when the store next runs.
 * Finalization writes the index before renaming the `.part` file, so a crash between the two steps
 * never leaves an unindexed finalized file for startup cleanup to mistake for a stray copy.
 */
internal class RecordingStore private constructor(context: Context) {
    private val context = context.applicationContext
    private val vault = RecordingVault(this.context)
    private val directory = File(this.context.noBackupFilesDir, RecordingVault.DIR).also { it.mkdirs() }
    private val indexFile = AtomicFile(File(directory, "index.ezidx"))
    private val lock = Any()

    private sealed class IndexLoad {
        object Missing : IndexLoad()
        class Loaded(val entries: List<RecordingMeta>) : IndexLoad()
        class Unreadable(val error: Throwable) : IndexLoad()
    }

    init {
        // Any abandoned partial recording cannot be trusted after a process crash. Finalized files
        // missing from the encrypted index are stray copies, but only when the index itself could
        // be read: a missing vault key or corrupt index must never trigger deletion of recordings.
        sweepRecordingDirectory(directory) {
            when (val state = loadIndex()) {
                is IndexLoad.Loaded -> state.entries.mapTo(mutableSetOf()) { it.id }
                is IndexLoad.Missing -> emptySet()
                is IndexLoad.Unreadable -> throw state.error
            }
        }
    }

    data class ActiveRecording(
        val id: String,
        val meta: RecordingMeta,
        val partFile: File,
        val finalFile: File,
        val ogg: OggOpusWriter,
        val encrypted: EncryptedRecordingOutputStream,
    )

    fun create(callId: String, number: String, name: String?, direction: String?, sim: Int?): ActiveRecording {
        val id = java.util.UUID.randomUUID().toString()
        val startedAt = System.currentTimeMillis()
        val finalFile = File(directory, "$id.ezrec")
        val partFile = File(directory, "$id.ezrec.part")
        val encrypted = EncryptedRecordingOutputStream(partFile.outputStream().buffered(16 * 1024), vault.key())
        val serial = SecureRandom().nextInt()
        val ogg = OggOpusWriter(encrypted, serial)
        return ActiveRecording(
            id = id,
            meta = RecordingMeta(id, callId, number.take(80), name?.take(160), direction, sim, startedAt, 0L, 0L, 0L),
            partFile = partFile,
            finalFile = finalFile,
            ogg = ogg,
            encrypted = encrypted,
        )
    }

    fun finish(active: ActiveRecording, durationMs: Long): RecordingMeta? {
        try {
            active.ogg.finish()
            active.encrypted.close()
        } catch (error: Throwable) {
            abort(active)
            throw error
        }
        val meta = active.meta.copy(endedAt = System.currentTimeMillis(), durationMs = durationMs.coerceAtLeast(0L),
            bytes = active.partFile.length())
        // Commit the metadata first. If the process stops before the rename, startup removes the
        // abandoned .part file and list() drops the metadata whose final file does not exist.
        synchronized(lock) {
            val entries = readIndexOrThrow().toMutableList()
            entries.removeAll { it.id == meta.id }
            entries.add(meta)
            writeIndex(entries)
        }
        if (!active.partFile.renameTo(active.finalFile)) {
            runCatching { removeIndexEntry(meta.id) }
            abort(active)
            error("Could not finalize recording file")
        }
        return meta.copy(bytes = active.finalFile.length())
    }

    fun abort(active: ActiveRecording) {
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
        val existing = entries.filter { runCatching { finalFile(it.id).exists() }.getOrDefault(false) }
        if (existing.size != entries.size) writeIndex(existing)
        existing.sortedByDescending { it.startedAt }
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val entries = when (val state = loadIndex()) {
            is IndexLoad.Loaded -> state.entries.toMutableList()
            is IndexLoad.Missing -> mutableListOf()
            is IndexLoad.Unreadable -> null
        }
        val removed = entries?.removeAll { it.id == id } ?: false
        finalFile(id).delete()
        if (removed) {
            writeIndex(entries!!)
            notifyChanged()
        }
        removed
    }

    /** Removes every local recording, for example when the Receiver forgets the Sending phone. */
    fun clearAll() {
        synchronized(lock) {
            directory.listFiles()?.forEach { file ->
                if (file.isFile && (file.name.endsWith(".ezrec") || file.name.endsWith(".part") ||
                        file.name.startsWith("index.ezidx"))) file.delete()
            }
            // Delete the index explicitly as well, including AtomicFile's transaction files.
            runCatching { indexFile.delete() }
            runCatching { indexFile.baseFile.delete() }
            runCatching { File(indexFile.baseFile.path + ".bak").delete() }
            runCatching { File(indexFile.baseFile.path + ".new").delete() }
        }
        notifyChanged()
    }

    fun fileFor(id: String): File = finalFile(id)

    /** Opens a decrypted random-access view; the caller must close it. */
    fun open(id: String): EncryptedRecordingFile {
        val file = finalFile(id)
        check(file.exists()) { "Recording is missing" }
        return EncryptedRecordingFile(RandomAccessFile(file, "r"), vault.key())
    }

    fun dataSource(id: String): MediaDataSource = RecordingDataSource(this, id)

    class ActiveImport(
        val meta: RecordingMeta,
        val partFile: File,
        val finalFile: File,
        val output: EncryptedRecordingOutputStream,
    )

    /** Opens a local encrypted file for a recording downloaded from the paired Sender. */
    fun beginImport(meta: RecordingMeta): ActiveImport {
        val id = meta.id
        require(id.matches(Regex("[0-9a-fA-F-]{36}"))) { "Invalid recording id" }
        val finalFile = File(directory, "$id.ezrec")
        val partFile = File(directory, "$id.ezrec.part")
        val output = EncryptedRecordingOutputStream(partFile.outputStream().buffered(16 * 1024), vault.key())
        return ActiveImport(meta, partFile, finalFile, output)
    }

    fun appendImport(active: ActiveImport, bytes: ByteArray) {
        active.output.write(bytes)
    }

    fun finishImport(active: ActiveImport): RecordingMeta? {
        try {
            active.output.close()
        } catch (error: Throwable) {
            abortImport(active)
            throw error
        }
        val meta = active.meta.copy(bytes = active.partFile.length(), endedAt = active.meta.endedAt.takeIf { it > 0 }
            ?: System.currentTimeMillis())
        try {
            synchronized(lock) {
                val entries = readIndexOrThrow().toMutableList()
                entries.removeAll { it.id == meta.id }
                entries.add(meta)
                writeIndex(entries)
            }
        } catch (error: Throwable) {
            abortImport(active)
            throw error
        }
        if (!active.partFile.renameTo(active.finalFile)) {
            runCatching { removeIndexEntry(meta.id) }
            abortImport(active)
            error("Could not finalize downloaded recording")
        }
        notifyChanged()
        return meta.copy(bytes = active.finalFile.length())
    }

    fun abortImport(active: ActiveImport) {
        runCatching { active.output.close() }
        runCatching { active.partFile.delete() }
        runCatching { active.finalFile.delete() }
    }

    private fun finalFile(id: String): File {
        require(id.matches(Regex("[0-9a-fA-F-]{36}"))) { "Invalid recording id" }
        return File(directory, "$id.ezrec")
    }

    private fun loadIndex(): IndexLoad {
        val base = indexFile.baseFile
        // AtomicFile may still be able to restore its .bak after an interrupted replacement.
        if (!base.exists() && !File(base.path + ".bak").exists()) return IndexLoad.Missing
        return try {
            val stored = indexFile.readFully()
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
        val sealed = sealIndex(plain, vault.key())
        val stream = indexFile.startWrite()
        try {
            stream.write(sealed)
            indexFile.finishWrite(stream)
        } catch (error: Throwable) {
            indexFile.failWrite(stream)
            throw error
        }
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
        cipher.init(Cipher.DECRYPT_MODE, vault.key(), GCMParameterSpec(128, nonce))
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
