package app.ezcall.android

import java.io.Closeable
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Chunked AES-256-GCM at-rest format for recordings:
 * `[MAGIC 6][salt 8][4-byte length LE][ciphertext + 16-byte tag]...`
 *
 * Each 64 KiB plaintext chunk gets a unique nonce from the 8-byte random file salt plus its 4-byte
 * chunk index. Chunk sizes are explicit so the player can seek to any chunk without decrypting the
 * whole recording. The same format is used for sender storage and later receiver transfers.
 */
internal object RecordingChunkCipher {
    const val MAGIC = "EZREC1"
    const val SALT_BYTES = 8
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16
    const val CHUNK_BYTES = 64 * 1024
    const val HEADER_BYTES = MAGIC.length + SALT_BYTES
    private const val TAG_BITS = 128

    fun header(salt: ByteArray): ByteArray {
        require(salt.size == SALT_BYTES)
        return byteArrayOf(*MAGIC.toByteArray(Charsets.US_ASCII), *salt)
    }

    fun nonce(salt: ByteArray, index: Int): ByteArray {
        require(salt.size == SALT_BYTES)
        val nonce = ByteArray(NONCE_BYTES)
        salt.copyInto(nonce, 0)
        ByteBuffer.wrap(nonce, SALT_BYTES, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(index)
        return nonce
    }

    private fun aad(salt: ByteArray, index: Int): ByteArray =
        ByteBuffer.allocate(HEADER_BYTES + 4).put(MAGIC.toByteArray(Charsets.US_ASCII)).put(salt).putInt(index).array()

    fun seal(key: SecretKey, salt: ByteArray, index: Int, plain: ByteArray, offset: Int, length: Int): ByteArray {
        require(length in 0..CHUNK_BYTES)
        require(offset >= 0 && offset + length <= plain.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce(salt, index)))
        cipher.updateAAD(aad(salt, index))
        return cipher.doFinal(plain, offset, length)
    }

    fun open(key: SecretKey, salt: ByteArray, index: Int, stored: ByteArray, offset: Int, length: Int): ByteArray {
        require(length >= TAG_BYTES && length <= CHUNK_BYTES + TAG_BYTES)
        require(offset >= 0 && offset + length <= stored.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce(salt, index)))
        cipher.updateAAD(aad(salt, index))
        return cipher.doFinal(stored, offset, length)
    }
}

/** Streams [OggOpusWriter] output into the chunked encrypted recording format. */
internal class EncryptedRecordingOutputStream(
    private val sink: OutputStream,
    private val key: SecretKey,
    private val random: SecureRandom = SecureRandom(),
) : OutputStream() {
    private val salt = ByteArray(RecordingChunkCipher.SALT_BYTES).also(random::nextBytes)
    private val buffer = ByteArray(RecordingChunkCipher.CHUNK_BYTES)
    private var used = 0
    private var index = 0
    private var writeClosed = false
    private var flushed = false
    private var sinkClosed = false

    init {
        sink.write(RecordingChunkCipher.header(salt))
    }

    override fun write(value: Int) {
        ensureWritable()
        buffer[used++] = value.toByte()
        if (used == buffer.size) flushChunk()
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        ensureWritable()
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size)
        var position = offset
        var remaining = length
        while (remaining > 0) {
            val copy = minOf(remaining, buffer.size - used)
            bytes.copyInto(buffer, used, position, position + copy)
            used += copy
            position += copy
            remaining -= copy
            if (used == buffer.size) flushChunk()
        }
    }

    private fun flushChunk() {
        if (used == 0) return
        val chunkIndex = index
        val sealed = RecordingChunkCipher.seal(key, salt, chunkIndex, buffer, 0, used)
        sink.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(sealed.size).array())
        sink.write(sealed)
        index = chunkIndex + 1
        used = 0
    }

    override fun flush() {
        ensureWritable()
        // Do not emit a short chunk on flush; close() emits the final partial chunk.
        sink.flush()
    }

    override fun close() {
        // Once closing starts no more bytes may enter the stream, even if sink.close() must be
        // retried. The final partial chunk is still emitted at most once.
        writeClosed = true
        if (!flushed) {
            try {
                flushChunk()
                flushed = true
            } catch (error: Throwable) {
                flushed = true
                runCatching { sink.close() }
                sinkClosed = true
                throw error
            }
        }
        if (sinkClosed) return
        try {
            sink.close()
            sinkClosed = true
        } catch (error: Throwable) {
            // Keep sinkClosed=false so a later close() retries only sink.close(), never the final
            // chunk or any newly written bytes; writes and flushes are already rejected.
            throw error
        }
    }

    private fun ensureWritable() {
        check(!writeClosed) { "Recording stream is closed" }
    }
}

/** Random-access reader for a finished or crash-recovered recording file. Not thread-safe. */
internal class EncryptedRecordingFile(
    private val file: RandomAccessFile,
    private val key: SecretKey,
) : Closeable {
    private val salt: ByteArray
    private val offsets: IntArray
    private val lengths: IntArray
    private val plaintextLengths: IntArray
    private val totalPlain: Long
    private var cachedIndex = -1
    private var cachedPlain: ByteArray? = null

    init {
        val fileLength = file.length()
        require(fileLength >= RecordingChunkCipher.HEADER_BYTES) { "Recording header is incomplete" }
        val header = ByteArray(RecordingChunkCipher.HEADER_BYTES)
        file.seek(0)
        file.readFully(header)
        require(String(header, 0, RecordingChunkCipher.MAGIC.length, Charsets.US_ASCII) == RecordingChunkCipher.MAGIC) {
            "Not an encrypted recording"
        }
        salt = header.copyOfRange(RecordingChunkCipher.MAGIC.length, RecordingChunkCipher.HEADER_BYTES)
        val offsetList = ArrayList<Int>()
        val lengthList = ArrayList<Int>()
        val plainList = ArrayList<Int>()
        var position = RecordingChunkCipher.HEADER_BYTES.toLong()
        while (position < fileLength) {
            if (fileLength - position < 4) break // interrupted trailing write
            val lengthBytes = ByteArray(4)
            file.seek(position)
            file.readFully(lengthBytes)
            val length = ByteBuffer.wrap(lengthBytes).order(ByteOrder.LITTLE_ENDIAN).int
            if (length < RecordingChunkCipher.TAG_BYTES ||
                length > RecordingChunkCipher.CHUNK_BYTES + RecordingChunkCipher.TAG_BYTES) break
            val payloadAt = position + 4
            if (payloadAt + length > fileLength) break // interrupted trailing chunk
            offsetList.add(payloadAt.toInt())
            lengthList.add(length)
            plainList.add(length - RecordingChunkCipher.TAG_BYTES)
            position = payloadAt + length
        }
        offsets = offsetList.toIntArray()
        lengths = lengthList.toIntArray()
        plaintextLengths = plainList.toIntArray()
        var total = 0L
        for (plainLength in plaintextLengths) total += plainLength
        totalPlain = total
        // Only the final chunk may be shorter than the fixed plaintext chunk size.
        for (index in 0 until plaintextLengths.size - 1) {
            require(plaintextLengths[index] == RecordingChunkCipher.CHUNK_BYTES) { "Malformed recording chunk" }
        }
    }

    val size: Long get() = totalPlain

    /** Reads plaintext bytes starting at [position], returning the count or -1 at end of stream. */
    fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
        require(offset >= 0 && length >= 0 && offset + length <= destination.size)
        if (position < 0 || position >= totalPlain) return -1
        if (length == 0) return 0
        var sourcePosition = position
        var destinationOffset = offset
        var remaining = minOf(length.toLong(), totalPlain - position).toInt()
        var written = 0
        while (remaining > 0) {
            val chunk = (sourcePosition / RecordingChunkCipher.CHUNK_BYTES).toInt()
            if (chunk >= plaintextLengths.size) break
            val within = (sourcePosition % RecordingChunkCipher.CHUNK_BYTES).toInt()
            val plain = chunk(chunk)
            val copy = minOf(remaining, plain.size - within)
            if (copy <= 0) break
            plain.copyInto(destination, destinationOffset, within, within + copy)
            destinationOffset += copy
            sourcePosition += copy
            remaining -= copy
            written += copy
        }
        return written
    }

    private fun chunk(index: Int): ByteArray {
        cachedPlain?.takeIf { cachedIndex == index }?.let { return it }
        file.seek(offsets[index].toLong())
        val stored = ByteArray(lengths[index])
        file.readFully(stored)
        val plain = RecordingChunkCipher.open(key, salt, index, stored, 0, stored.size)
        cachedIndex = index
        cachedPlain = plain
        return plain
    }

    override fun close() = file.close()
}
