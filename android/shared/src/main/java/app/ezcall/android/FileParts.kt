package app.ezcall.android

import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/** The transfer ID and approval stay on the control link. Disk paths are always local. */
internal object FileParts {
    const val BLOCK = 2 * 1024 * 1024
    const val MAX = 256 * 1024 * 1024
    val hashPattern = Regex("[a-f0-9]{64}")

    fun length(total: Int, offset: Int): Int {
        require(total in 1..MAX && offset in 0 until total && offset % BLOCK == 0)
        return minOf(BLOCK, total - offset)
    }

    fun temp(cache: File): File {
        val dir = File(cache, "nearby").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60_000L
        dir.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        return File.createTempFile("transfer-", ".part", dir)
    }

    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }

    fun stage(cache: File, source: InputStream): Pair<File, String> {
        val file = temp(cache)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    require(count > 0 && total + count <= MAX)
                    total += count
                    digest.update(buffer, 0, count)
                    out.write(buffer, 0, count)
                }
                require(total > 0)
            }
            return file to digest.hex()
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    fun load(source: File?, start: Int, count: Int): ByteArray {
        require(count in 1..NearbyFiles.LIMIT && start in 0..MAX - count)
        val block = ByteArray(count)
        if (source != null) RandomAccessFile(source, "r").use {
            it.seek(start.toLong())
            it.readFully(block)
        }
        return block
    }

    fun store(file: File, start: Int, data: ByteArray, total: Int, hash: String?) {
        require(data.size == if (hash == null && start == 0 && total <= NearbyFiles.LIMIT) total else length(total, start))
        val end = start + data.size
        java.nio.channels.FileChannel.open(file.toPath(), java.nio.file.StandardOpenOption.WRITE).use { out ->
            require(out.size() in start.toLong()..end.toLong())
            out.position(start.toLong())
            val buffer = java.nio.ByteBuffer.wrap(data)
            while (buffer.hasRemaining()) check(out.write(buffer) > 0)
        }
        if (end == total && hash != null) {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            require(file.length() == total.toLong() && digest.hex() == hash)
        }
    }
}
