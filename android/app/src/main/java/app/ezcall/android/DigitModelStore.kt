package app.ezcall.android

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** Only PersianDigits' single worker writes here. The old bundled installer used the same directory. */
internal class DigitModelStore(private val root: File) {
    companion object {
        const val NAME = "vosk-fa-digits-0.42-v1"
        const val ORIGINAL = "vosk-model-small-fa-0.42"
        const val SIZE = 30_511_641L
        const val SHA256 = "ee738296a864ad93f231782f94927b71a280024542d6d040f038fac1c52adac9"
        const val URL = "https://raw.githubusercontent.com/ehsatn/EZcall/4c4da336cb8e0ff0dd88aa20289a93b61ea94568/android/app/src/main/assets/vosk-fa-digits-0.42-v1.zip"
        const val MIRROR = "https://ezcall-push.chbkn.dev/models/$NAME.zip"
        private val client by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS)
                .followRedirects(false).build()
        }
        // A blocked host may accept TCP connections and never send a byte.
        private val primary by lazy {
            client.newBuilder().connectTimeout(8, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false).build()
        }
    }

    val directory = File(root, NAME)
    private val staging = File(root, "$NAME.tmp")
    private val part = File(root, "$NAME.part")

    fun ready() = directory.isDirectory && File(directory, "am/final.mdl").length() == 15_379_548L &&
        File(directory, "ivector/final.ie").length() == 9_927_287L &&
        File(directory, "graph/HCLr.fst").length() == 33_718_634L && File(directory, "graph/Gr.fst").length() == 522L

    fun hasFiles() = directory.exists() || part.exists() || staging.exists() || File(root, ORIGINAL).exists()

    fun clear() {
        for (file in listOf(directory, part, staging, File(root, ORIGINAL))) check(file.deleteRecursively())
    }

    fun install(progress: (Int) -> Unit, cancelled: () -> Boolean, sources: List<String> = listOf(URL, MIRROR)) {
        if (ready()) return
        fun checkActive() { if (cancelled()) throw IOException("Cancelled") }
        checkActive()
        check(staging.deleteRecursively())
        require(sources.isNotEmpty())
        for ((index, url) in sources.withIndex()) {
            checkActive()
            val resume = part.length() in 1 until SIZE
            val last = index == sources.lastIndex
            val http = if (last) client else primary
            try {
                fetch(http, url, progress, ::checkActive)
                checkActive()
                progress(100)
                if (verified()) break
                check(part.delete())
                // A failed primary may have provided a bad prefix. Give the last
                // source one clean attempt before rejecting the entire download.
                if (last && resume) {
                    checkActive()
                    fetch(http, url, progress, ::checkActive)
                    checkActive()
                    if (verified()) break
                    check(part.delete())
                }
                throw IOException("Model integrity check failed")
            } catch (error: IOException) {
                if (last || cancelled()) throw error
                // Keep partial bytes. All sources must match the same SHA-256.
            }
        }
        checkActive()
        // Only unpack the pinned archive. Never expose an incomplete directory to Vosk.
        try {
            ZipInputStream(part.inputStream().buffered()).use { zip ->
                while (true) {
                    checkActive()
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    require(entry.name.startsWith("$ORIGINAL/"))
                    val file = File(staging, entry.name.substringAfter('/'))
                    require(file.canonicalPath.startsWith(staging.canonicalPath + File.separator))
                    file.parentFile?.mkdirs()
                    file.outputStream().buffered().use { zip.copyTo(it) }
                }
            }
            checkActive()
            check(directory.deleteRecursively() && staging.renameTo(directory))
            part.delete()
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    private fun fetch(http: OkHttpClient, url: String, progress: (Int) -> Unit, checkActive: () -> Unit) {
        if (part.length() > SIZE) check(part.delete())
        val offset = part.length()
        if (offset < SIZE) {
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity").apply {
                if (offset > 0) header("Range", "bytes=$offset-")
            }.build()
            http.newCall(request).execute().use { response ->
                val append = response.code == 206
                if (append) {
                    if (response.header("Content-Range") != "bytes $offset-${SIZE - 1}/$SIZE")
                        throw IOException("Unexpected model range")
                } else if (response.code != 200) throw IOException("Model unavailable")
                val body = response.body ?: throw IOException("Missing model")
                var bytes = if (append) offset else 0L
                if (body.contentLength() !in listOf(-1L, SIZE - bytes)) throw IOException("Unexpected length")
                val input = body.byteStream()
                val buffer = ByteArray(64 * 1024)
                var last = -1
                checkActive()
                java.io.FileOutputStream(part, append).buffered().use { output ->
                    while (bytes < SIZE) {
                        checkActive()
                        val count = input.read(buffer)
                        if (count < 0 || bytes + count > SIZE) throw IOException("Incomplete model")
                        output.write(buffer, 0, count)
                        bytes += count
                        val percent = (bytes * 100 / SIZE).toInt()
                        if (percent != last) progress(percent)
                        last = percent
                    }
                }
            }
        }
    }

    private fun verified(): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        part.inputStream().buffered().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == SHA256
    }
}
