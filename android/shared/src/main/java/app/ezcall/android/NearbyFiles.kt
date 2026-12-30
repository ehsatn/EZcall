package app.ezcall.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID
import kotlin.concurrent.thread

/** One bounded, explicitly accepted transfer. The SIM phone always hosts the Wi-Fi socket.
 * Only metadata and acknowledgements travel over the existing authenticated control link. */
internal class NearbyFiles(
    context: Context,
    private val host: Boolean,
    private val send: (String, JSONObject) -> Boolean,
    private val changed: () -> Unit,
) {
    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private var socket: Closeable? = null
    private var pending: Transfer? = null
    private var timer: Runnable? = null
    private var generation = 0
    private var failures = 0
    // Re-acknowledge a lost final response even if the user already saved the file.
    private data class Receipt(val peer: String, val id: String, val bytes: Int)
    private var receipt: Receipt? = null
    var retrying = false
        private set
    var result: Boolean? = null
        private set
    var received: File? = null
        private set
    val current get() = pending

    class Transfer(val id: String, val peer: String, val name: String, val bytes: Int,
                   val upload: File?, val hash: String?, var modern: Boolean = hash != null) {
        var accepted = false
        var served = false
        var acknowledged = false
        var destination: File? = null
        var offset = 0
        val length get() = if (modern) FileParts.length(bytes, offset) else bytes
        fun packet(type: String) = JSONObject().put("type", type).put("id", id)
        fun dispose() {
            upload?.delete()
            destination?.delete()
        }
    }

    private fun schedule(ms: Long, task: () -> Unit) {
        timer?.let(handler::removeCallbacks)
        timer = Runnable { task() }.also { handler.postDelayed(it, ms) }
    }

    private fun resetSocket() {
        generation++
        socket?.close()
        socket = null
        timer?.let(handler::removeCallbacks)
        timer = null
    }

    private fun begin(item: Transfer) {
        pending = item
        failures = 0
        retrying = false
        result = null
        schedule(90_000) { cancel() }
    }

    fun offer(peer: String, name: String, file: File, hash: String) {
        if (pending != null || file.length() !in 1L..FileParts.MAX.toLong()) {
            file.delete()
            return
        }
        val item = Transfer(UUID.randomUUID().toString(), peer, cleanName(name), file.length().toInt(), file, hash)
        begin(item)
        if (!send(peer, item.packet("file_invite").put("name", item.name).put("bytes", item.bytes)
                .put("parts", 2).put("sha256", hash))) finish(false)
        else changed()
    }

    fun handle(peer: String, message: JSONObject) {
        val id = message.optString("id")
        val type = message.optString("type")
        val modern = message.opt("parts") == 2
        val last = receipt
        if (modern && last != null && peer == last.peer && id == last.id &&
            (host && type == "file_done" || !host && type == "file_lan")) {
            send(peer, JSONObject().put("type", "file_done").put("id", id)
                .put("parts", 2).put("offset", last.bytes))
            return
        }
        if (type == "file_invite") {
            val size = message.opt("bytes") as? Int ?: return
            val name = message.opt("name") as? String ?: return
            val hash = if (modern) message.optString("sha256").takeIf(FileParts.hashPattern::matches) ?: return else null
            if (size !in 1..(if (modern) FileParts.MAX else LIMIT) || !validId(id)) return
            if (pending != null) {
                if (pending?.id != id || pending?.peer != peer)
                    send(peer, JSONObject().put("type", "file_cancel").put("id", id))
                return
            }
            begin(Transfer(id, peer, cleanName(name), size, null, hash))
            changed()
            return
        }
        val item = pending?.takeIf { it.peer == peer && it.id == id } ?: return
        if (received != null) {
            if (type == "file_lan" && !host && modern) acknowledge(item)
            return
        }
        when (type) {
            "file_cancel" -> finish(false)
            "file_accept" -> if (host && !item.accepted && item.upload != null) {
                if (!modern && item.bytes > LIMIT) return cancel()
                item.modern = modern
                item.accepted = true
                serve(item)
            }
            "file_lan" -> if (!host && socket == null && (item.upload != null || item.accepted)) {
                if (!item.accepted && !modern && item.bytes <= LIMIT) item.modern = false
                if (modern != item.modern) return cancel()
                val offset = if (modern) message.opt("offset") as? Int ?: return else 0
                if (offset < item.offset) {
                    if (offset < 0 || offset != (item.offset - 1) / FileParts.BLOCK * FileParts.BLOCK) return
                    // A client upload can finish on the wire just before the host loses its disk commit.
                    if (item.upload == null) return acknowledge(item)
                    item.offset = offset
                }
                if (offset != item.offset || offset == item.bytes) return
                val offer = RecordingLanOffer.read(message) ?: return cancel()
                if (offer.bytes != item.length.toLong() || offer.recordingId != item.id) {
                    offer.key.fill(0)
                    return cancel()
                }
                item.accepted = true
                prepare(item, offer)
                changed()
            }
            "file_done" -> if (host && item.accepted) {
                if (item.modern && (!modern || message.opt("offset") != item.offset + item.length)) return
                item.acknowledged = true
                if (item.served) advance(item)
            } else if (modern && item.upload != null && item.offset == item.bytes &&
                message.opt("offset") == item.bytes) finish(true)
        }
    }

    fun accept() {
        val item = pending?.takeIf { it.upload == null && !it.accepted } ?: return
        item.destination = runCatching { FileParts.temp(app.cacheDir) }.getOrNull() ?: return cancel()
        item.accepted = true
        if (host) serve(item)
        else {
            val packet = item.packet("file_accept")
            if (item.modern) packet.put("parts", 2)
            if (!send(item.peer, packet)) return cancel()
            changed()
        }
    }

    private fun acknowledge(item: Transfer) {
        val packet = item.packet("file_done")
        if (item.modern) packet.put("parts", 2).put("offset", item.offset)
        send(item.peer, packet)
    }

    // Only the SIM phone retries. Each offer has a new socket and a new one-use key.
    private fun retry() {
        val item = pending ?: return
        if (!item.modern || !item.accepted || ++failures > 24) return cancel(notify = false)
        resetSocket()
        retrying = true
        if (!host && item.offset == item.bytes) {
            schedule(4000) { awaitReceipt(item) }
            return
        }
        changed()
        schedule(if (host) 3000 else 120_000) { if (host) serve(item) else cancel() }
    }

    private fun prepare(item: Transfer, offer: RecordingLanOffer? = null) {
        resetSocket()
        val attempt = generation
        val start = item.offset
        val count = item.length
        schedule(25_000) { retry() }
        thread(name = "ezcall-file-part", isDaemon = true) {
            val data = runCatching { FileParts.load(item.upload, start, count) }.getOrNull()
            val server = if (host && data != null) runCatching {
                RecordingLanServer.file(data, item.upload == null, LanAudio.wifiAddresses(app))
            }.getOrNull() else null
            handler.post {
                if (attempt != generation) {
                    server?.close()
                    offer?.key?.fill(0)
                    return@post
                }
                if (data == null) { server?.close(); cancel(); return@post }
                val done: (Boolean) -> Unit = { ok ->
                    handler.post {
                        if (attempt == generation) {
                            if (ok) commit(item, attempt, start, data) else retry()
                        }
                    }
                }
                if (offer != null) {
                    val client = RecordingLanClient(offer, upload = data.takeIf { item.upload != null })
                    socket = client
                    var position = 0
                    client.start(app, { chunk ->
                        chunk.copyInto(data, position)
                        position += chunk.size
                    }, done)
                } else {
                    if (server == null) { retry(); return@post }
                    socket = server
                    val outbound = server.offer(item.id)
                    val packet = outbound.write(item.packet("file_lan"))
                    outbound.key.fill(0)
                    if (item.modern) packet.put("parts", 2).put("offset", start)
                    if (!send(item.peer, packet)) { retry(); return@post }
                    server.start(done)
                }
            }
        }
    }

    private fun serve(item: Transfer) { prepare(item); changed() }

    private fun commit(item: Transfer, attempt: Int, start: Int, data: ByteArray) {
        val destination = item.destination
        if (destination == null) return committed(item)
        thread(name = "ezcall-file-write", isDaemon = true) {
            val ok = runCatching {
                FileParts.store(destination, start, data, item.bytes, item.hash)
            }.isSuccess
            handler.post {
                if (attempt == generation) {
                    if (ok) committed(item) else cancel()
                }
            }
        }
    }

    private fun committed(item: Transfer) {
        if (host) {
            item.served = true
            if (item.acknowledged || !item.modern && item.upload == null) advance(item)
            else schedule(6000) { retry() }
        } else advance(item)
    }

    private fun advance(item: Transfer) {
        resetSocket()
        failures = 0
        retrying = false
        item.offset += item.length
        item.served = false
        item.acknowledged = false
        val complete = item.offset == item.bytes
        if (complete && item.modern && item.destination != null) {
            receipt = Receipt(item.peer, item.id, item.bytes)
        }
        if (!host || complete && item.modern && item.destination != null) acknowledge(item)
        when {
            complete && !host && item.modern && item.upload != null -> {
                // Transport success precedes the destination's whole-file digest check.
                schedule(4000) { awaitReceipt(item) }
                changed()
            }
            complete -> finish(true, item.destination)
            host -> serve(item)
            else -> { schedule(120_000) { cancel() }; changed() }
        }
    }

    private fun awaitReceipt(item: Transfer) {
        if (++failures > 15) return cancel()
        acknowledge(item)
        schedule(4000) { awaitReceipt(item) }
    }

    fun cancel(notify: Boolean = true) {
        val item = pending ?: return
        if (notify && received == null) send(item.peer, item.packet("file_cancel"))
        finish(false)
    }

    fun saved() = finish(true)

    private fun finish(ok: Boolean, data: File? = null) {
        resetSocket()
        received = data
        if (data == null) {
            pending?.dispose()
            pending = null
        }
        result = ok
        changed()
    }

    companion object {
        const val LIMIT = 8 * 1024 * 1024
        private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        fun validId(id: String) = uuid.matches(id)
        fun cleanName(raw: String) = raw.filter { it !in "/\\:" && !it.isISOControl() &&
            it !in '\u202a'..'\u202e' && it !in '\u2066'..'\u2069' }.trim(' ', '.').take(100).ifBlank { "file" }

        // Accepting offers requires the transfer screen on both phones. No background file imports.
        private var screen: WeakReference<NearbyFiles>? = null
        var open: NearbyFiles?
            get() = screen?.get()
            set(value) { screen = value?.let { WeakReference(it) } }
        fun dispatch(peer: String, message: JSONObject, busy: Boolean, reply: (JSONObject) -> Unit) {
            val target = open
            if (busy || target == null) {
                val id = message.optString("id")
                if (message.optString("type") == "file_invite" && validId(id))
                    reply(JSONObject().put("type", "file_cancel").put("id", id))
            } else target.handle(peer, message)
        }
        fun interrupted(peer: String? = null) {
            open?.let { screen ->
                if (screen.received == null && (peer == null || peer == screen.current?.peer))
                    screen.retry()
            }
        }
    }
}
