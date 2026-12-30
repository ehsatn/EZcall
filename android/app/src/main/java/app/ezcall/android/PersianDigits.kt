package app.ezcall.android

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** No microphone permission or network input. Only the bounded SIM reply from an explicit test. */
internal object PersianDigits {
    private const val GRAMMAR = """["صفر","یک","دو","سه","چهار","پنج","شش","هفت","هشت","نه","یه","[unk]"]"""
    private val worker = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private var release: ScheduledFuture<*>? = null
    private var model: Model? = null

    fun hasFiles(context: Context) = DigitModelStore(context.noBackupFilesDir).hasFiles()
    fun installed(context: Context) = DigitModelStore(context.noBackupFilesDir).ready()

    fun install(context: Context, progress: (Int) -> Unit, cancelled: () -> Boolean, done: (Boolean) -> Unit) {
        worker.execute {
            val result = runCatching {
                val store = DigitModelStore(context.noBackupFilesDir)
                store.install(progress, cancelled)
                if (!cancelled()) load(context)
            }.onFailure(::report)
            if (!cancelled()) done(result.isSuccess)
        }
    }

    fun remove(context: Context, done: (Boolean) -> Unit) {
        worker.execute {
            val result = runCatching {
                release?.cancel(false)
                model?.close()
                model = null
                DigitModelStore(context.noBackupFilesDir).clear()
            }.onFailure(::report)
            done(result.isSuccess)
        }
    }

    private fun load(context: Context): Model {
        release?.cancel(false)
        release = worker.schedule({
            model?.close()
            model = null
        }, 60, TimeUnit.SECONDS)
        return model ?: run {
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            val store = DigitModelStore(context.noBackupFilesDir)
            check(store.ready())
            Model(store.directory.absolutePath).also {
                model = it
                // Only retire the previous extracted model after its replacement opened successfully.
                File(context.noBackupFilesDir, DigitModelStore.ORIGINAL).takeIf { old -> old.isDirectory }?.deleteRecursively()
            }
        }
    }

    fun prepare(context: Context) {
        worker.execute { runCatching { load(context) }.onFailure(::report) }
    }

    private fun report(error: Throwable) {
        Log.w("EzcallRelay", "Number recognizer unavailable: ${error.javaClass.simpleName}")
    }

    fun recognize(context: Context, reply: ByteArray, current: () -> Boolean, done: (Int?, Boolean) -> Unit) {
        worker.execute {
            try {
                if (!current()) return@execute
                val result = runCatching { decode(load(context), reply) }.onFailure(::report)
                if (current()) done(result.getOrNull(), result.isSuccess)
            } finally {
                reply.fill(0)
            }
        }
    }

    private fun decode(model: Model, reply: ByteArray): Int? {
        val frame = ByteArray(AudioBridge.FRAME_BYTES)
        val converter = checkNotNull(TelephonyPcm.converter(16000, false, frame.size))
        val data = ByteArray(reply.size / 3 + 32000) // 200 ms leading and 800 ms trailing silence
        try {
            var offset = 6400
            for (i in reply.indices step frame.size) {
                reply.copyInto(frame, 0, i, i + frame.size)
                val downsampled = converter.convert(frame)
                downsampled.copyInto(data, offset)
                offset += downsampled.size
            }
            Recognizer(model, 16000f, GRAMMAR).use { recognizer ->
                recognizer.setWords(true)
                recognizer.acceptWaveForm(data, data.size)
                val words = JSONObject(recognizer.finalResult).optJSONArray("result") ?: return null
                if (words.length() != 2) return null
                var pair = 0
                for (i in 0..1) {
                    val item = words.getJSONObject(i)
                    val value = digit(item.optString("word"), item.optDouble("conf"),
                        item.optDouble("end") - item.optDouble("start")) ?: return null
                    pair = pair * 10 + value
                }
                return pair
            }
        } finally {
            frame.fill(0)
            data.fill(0)
        }
    }

    private val names = listOf("صفر", "یک", "دو", "سه", "چهار", "پنج", "شش", "هفت", "هشت", "نه")
    internal fun digit(word: String, confidence: Double, duration: Double): Int? {
        if (confidence !in 0.8..1.0 || duration !in 0.09..2.0) return null
        return if (word == "یه") 1 else names.indexOf(word).takeIf { it >= 0 }
    }
}
