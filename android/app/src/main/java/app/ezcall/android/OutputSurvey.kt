package app.ezcall.android

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** One non-blocking, read-only survey during an explicit call audio test. Never drives routing. */
internal class OutputSurvey {
    private val rows = linkedMapOf<String, String>()
    @Volatile private var closed = false
    private var started = false

    @Synchronized private fun put(key: String, data: String) {
        if (!closed) rows[key] = data
    }

    fun start(phase: String, graph: () -> Map<String, String>) {
        if (started || closed) return
        started = true
        if (!busy.compareAndSet(false, true)) {
            put("phase", "busy")
            return
        }
        put("phase", phase)
        runCatching {
            thread(isDaemon = true, name = "ezcall-output-survey") {
                try {
                    if (closed) return@thread
                    runCatching { graph().forEach(::put) }.onFailure { put("patches", "unavailable") }
                    if (!closed) runCatching { pcm() }.onFailure { put("pcm", "unavailable") }
                    if (!closed) runCatching { mixer() }.onFailure { put("mixer", "unavailable") }
                    for ((key, service) in listOf("flinger" to "media.audio_flinger", "policy" to "media.audio_policy")) {
                        if (closed) break
                        runCatching {
                            val (status, text) = readProcess("/system/bin/dumpsys", "-t", "1", service)
                            put(key, dump(status, text))
                        }.onFailure { put(key, "unavailable") }
                    }
                } finally {
                    busy.set(false)
                }
            }
        }.onFailure { busy.set(false); put("phase", "error") }
    }

    @Synchronized fun finish(): String? {
        closed = true
        if (!started) return null
        if (rows["phase"] !in setOf("busy", "error")) {
            for (key in listOf("pcm", "mixer", "flinger", "policy")) rows.putIfAbsent(key, "pending")
        }
        return rows.entries.joinToString("/") { "${it.key}:${it.value}" }
    }

    private fun pcm() {
        val text = File("/proc/asound/pcm").bufferedReader().use { it.takeText(32768) }
        put("pcm", playback(text) { card, device ->
            val base = File("/proc/asound/card$card/pcm${device}p")
            val states = base.listFiles()?.filter { it.name.matches(Regex("sub[0-9]{1,3}")) }
                ?.take(16)?.mapNotNull { dir ->
                    runCatching { File(dir, "status").bufferedReader().use { it.readLine() } }.getOrNull()
                }.orEmpty()
            when {
                states.any { it.trim() == "state: RUNNING" } -> "running"
                states.isEmpty() -> "unknown"
                states.all { it.trim() == "closed" } -> "closed"
                else -> "open"
            }
        })
    }

    private fun mixer() {
        val apk = File(checkNotNull(System.getenv("CLASSPATH"))).canonicalFile
        check(apk.name == "base.apk" && apk.path.startsWith("/data/app/"))
        val binary = listOf("arm64", "arm", "x86_64", "x86").map {
            File(apk.parentFile, "lib/$it/libezcall_survey.so")
        }.first { it.isFile && it.canExecute() && it.canonicalFile == it }
        val (status, text) = readProcess(binary.absolutePath)
        put("mixer", controls(status, text))
    }

    // The child's environment must not include the audio bridge token. No shell, files or raw log output.
    private fun readProcess(vararg command: String): Pair<String, String> {
        val child = ProcessBuilder(*command).apply {
            environment().clear()
            redirectErrorStream(true)
        }.start()
        val expired = AtomicBoolean()
        val kill = timer.schedule({ expired.set(true); child.destroyForcibly(); Unit }, 400, TimeUnit.MILLISECONDS)
        try {
            child.outputStream.close()
            val text = child.inputStream.bufferedReader().use { it.takeText(384 * 1024) }
            val status = when {
                expired.get() -> "timeout"
                text.length >= 384 * 1024 -> "limit"
                text.contains("Permission Denial", true) || text.contains("Permission denied", true) -> "denied"
                !child.waitFor(30, TimeUnit.MILLISECONDS) -> "timeout"
                child.exitValue() != 0 -> "error"
                text.isBlank() -> "empty"
                else -> "ok"
            }
            return status to text
        } finally {
            kill.cancel(false)
            if (child.isAlive) child.destroyForcibly()
        }
    }

    private fun java.io.Reader.takeText(limit: Int): String {
        val buf = CharArray(4096)
        val result = StringBuilder()
        while (result.length < limit) {
            val n = read(buf, 0, minOf(buf.size, limit - result.length))
            if (n <= 0) break
            result.append(buf, 0, n)
        }
        return result.toString()
    }

    companion object {
        private val busy = AtomicBoolean()
        private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "survey-limit").apply { isDaemon = true } }
        private val routeWords = ("voice speech call incall modem md phone telephony uplink downlink ul dl tx rx " +
            "bgs sidetone playback output out inject loopback pcm afe adda i2s tdm dai mux switch mixer " +
            "usb bt bluetooth sco a2dp ble bus proxy fm speaker spk earpiece receiver headset headphone " +
            "wired hdmi line aux dock remote submix digital spdif hearing aid safe default primary " +
            "arc earc headset headphones accessory analog a2dp car carkit speaker earpiece broadcast " +
            "telephony hfp sub sco aif spkdl btpcm aoip bluetooth usb codec external mixout dp " +
            "deep fast direct offload voip music dac adc mic echo codec ext int virtual dsp mtk qcom " +
            "samsung exynos cellular handset path route pin enable mute on off normal none").split(' ').toSet()
        private val critical = setOf("voice", "speech", "modem", "md", "telephony", "call", "incall", "phone",
            "ul", "uplink", "tx", "bgs", "inject")
        private val word = Regex("(?:i2s|a2dp|[a-z]+)[0-9]{0,2}")
        private val number = Regex("(c[0-9]{1,3}|n[0-9]{1,5}|p[0-9]{1,3}|t[0-9]{1,3}|x[0-9a-f]{1,8})")
        private val states = setOf("before","playing","redirect","busy","pending","ok","denied","error",
            "empty","unavailable","limit","timeout","other","unknown","open","running","closed",
            "active","inactive","selected","partial","hal","patch","mix","device")
        private val keys = setOf("phase", "public", "raw", "patches", "mixer", "pcm", "flinger", "policy")
        private fun known(s: String) = word.matches(s) && s.trimEnd { it.isDigit() } in routeWords
        private fun tags(s: String) = word.findAll(s.lowercase()).map { it.value }.filter(::known).distinct().take(7).toList()
        private fun candidate(tags: List<String>) = tags.any { it.trimEnd { c -> c.isDigit() } in critical }

        fun bounded(items: Iterable<String>, limit: Int): String {
            val result = StringBuilder()
            for (item in items) {
                if (result.length + item.length + 7 > limit) {
                    if (result.isNotEmpty()) result.append(',')
                    result.append("limit")
                    break
                }
                if (result.isNotEmpty()) result.append(',')
                result.append(item)
            }
            return result.toString().ifEmpty { "empty" }
        }

        fun decode(encoded: String): Map<String, List<String>>? {
            if (encoded.length !in 1..4608) return null
            val result = linkedMapOf<String, List<String>>()
            for (row in encoded.split('/')) {
                val key = row.substringBefore(':')
                if (key !in keys || key in result) return null
                val values = row.substringAfter(':', "").split(',')
                if (values.any { v -> v.split('.').any { it !in states && !number.matches(it) && !known(it) } }) return null
                result[key] = values
            }
            return result.takeIf { "phase" in it }
        }

        fun controls(status: String, text: String): String {
            val cards = mutableListOf<String>()
            val found = mutableListOf<Pair<Int, String>>()
            var total = 0
            for (line in text.lineSequence()) {
                val f = line.split(' ')
                if (f.size == 3 && f[0] == "s" && f[1].length == 1 && f[1][0] in '0'..'7' && f[2] in setOf("ok","denied","error","limit")) {
                    cards.add("c${f[1]}.${f[2]}")
                    continue
                }
                if (f.size != 6 || f[0] != "m") continue
                val card = f[1].toIntOrNull()?.takeIf { it in 0..7 } ?: continue
                val index = f[2].toIntOrNull()?.takeIf { it in 1..65535 } ?: continue
                total++
                val label = tags(f[3])
                val selected = if (f[4] == "e") tags(f[5]) else emptyList()
                if (label.isEmpty() && selected.isEmpty()) continue
                val value = when (f[4]) {
                    "1" -> "on"
                    "0" -> "off"
                    "e" -> "selected." + selected.joinToString(".").ifEmpty { "other" }
                    else -> "unknown"
                }
                val score = (if (candidate(label + selected)) 4 else 0) + (if (value == "on") 2 else if (f[4] == "e") 1 else 0)
                found.add(score to "c$card.n$index.${label.joinToString(".").ifEmpty { "other" }}.$value")
            }
            val state = when {
                status != "ok" -> status
                !text.trimEnd().endsWith("done") -> "partial"
                cards.isEmpty() -> "unavailable"
                else -> "ok"
            }
            return bounded(listOf(state, "n$total") + cards + found.sortedByDescending { it.first }.map { it.second }, 1600)
        }

        fun playback(text: String, state: (Int, Int) -> String): String {
            val pattern = Regex("""^(\d{1,3})-(\d{1,3}):\s*(.*?)\s*:\s*playback\s+[1-9]""")
            val items = text.lineSequence().mapNotNull { line ->
                val (c, d, name) = pattern.find(line.trim())?.destructured ?: return@mapNotNull null
                val labels = tags(name)
                val active = state(c.toInt(), d.toInt())
                val score = (if (candidate(labels)) 2 else 0) + (if (active == "running") 4 else 0)
                score to "c${c.toInt()}.p${d.toInt()}.$active.${labels.joinToString(".").ifEmpty { "other" }}"
            }.sortedByDescending { it.first }.map { it.second }.toList()
            return bounded(items, 720)
        }

        private val outputMask = Regex("""(?:output device\(s\)|output devices?|out_device|out device|routing)\s*[:=]\s*0x([0-9a-f]{1,8})\b""")

        // AudioFlinger includes the HAL dump on some builds. Mentions are hints, not proof of an active sink.
        fun dump(status: String, text: String): String {
            if (status !in setOf("ok", "limit", "timeout")) return status
            val mentions = linkedSetOf<String>()
            for (line in text.lineSequence()) {
                val s = line.trim().lowercase()
                if (s.length > 512 || s.contains("package") || s.contains("client")) continue
                outputMask.find(s)?.let { mentions.add("x" + it.groupValues[1]) }
                if (s.contains("hal dump") || s.contains("audio hal") || s.contains("hardware module")) mentions.add("hal")
                if (s.contains("audio_device_out_") || s.contains("output device") || s.contains("routing:") ||
                    s.contains("telephony_tx") || s.contains("voice_tx") || s.contains("speech") ||
                    s.contains("incall_music") || s.contains("voice call") || s.contains("modem")) {
                    val labels = tags(s.substringAfter("audio_device_out_"))
                    if (labels.isNotEmpty()) mentions.add(labels.joinToString("."))
                }
            }
            return bounded(listOf(status) + mentions.sortedByDescending { candidate(it.split('.')) }, 480)
        }
    }
}
