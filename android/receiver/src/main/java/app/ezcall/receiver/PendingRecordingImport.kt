package app.ezcall.receiver

import app.ezcall.android.RecordingLanOffer
import app.ezcall.android.RecordingMeta
import app.ezcall.android.RecordingStore

/**
 * One Receiver LAN import being prepared between the recording I/O worker and the main thread.
 *
 * [stageImport] and [cancel] share [lock], so service teardown either sees the staged import and
 * aborts it on the I/O worker, or cancels the token before the import is accepted and the worker
 * aborts it in the same task that opened it. The one-use offer key is wiped unless the import was
 * already handed off to its RecordingDownload/RecordingLanClient owner.
 */
internal class PendingRecordingImport(
    val generation: Long,
    val requestId: String,
    val meta: RecordingMeta,
    val offer: RecordingLanOffer,
    val startedAt: Long,
    val progressAt: Long,
) {
    private val lock = Any()
    private var cancelled = false
    private var handedOff = false
    private var imported: RecordingStore.ActiveImport? = null

    /** Called on the recording I/O worker after beginImport; false means teardown cancelled it. */
    fun stageImport(active: RecordingStore.ActiveImport): Boolean = synchronized(lock) {
        if (cancelled || handedOff) return false
        imported = active
        true
    }

    /** Claims the staged import for the active download; returns null when stale or cancelled. */
    fun claim(valid: Boolean): RecordingStore.ActiveImport? = synchronized(lock) {
        if (!valid || cancelled || handedOff) return null
        val staged = imported ?: return null
        imported = null
        handedOff = true
        staged
    }

    /**
     * Cancels preparation on teardown/reset and returns any staged import for the I/O worker to
     * abort. Wipes the offer key if ownership was not handed to the download client.
     */
    fun cancel(): RecordingStore.ActiveImport? = synchronized(lock) {
        cancelled = true
        val staged = imported
        imported = null
        if (!handedOff) offer.key.fill(0)
        if (handedOff) null else staged
    }

    /** Records a worker-side beginImport failure and wipes the unowned offer key. */
    fun preparationFailed() {
        synchronized(lock) {
            imported = null
            if (!handedOff) offer.key.fill(0)
        }
    }
}

/**
 * Runs one beginImport preparation task on the recording I/O worker. If the token was cancelled
 * (for example because the service is being destroyed), the newly opened import is aborted on this
 * same worker without hopping back through the main handler.
 */
internal class RecordingImportPreparation(
    private val store: RecordingStore,
    private val token: PendingRecordingImport,
    private val onPrepared: () -> Unit,
    private val onFailed: () -> Unit,
) {
    fun run() {
        var imported: RecordingStore.ActiveImport? = null
        var staged = false
        try {
            val begun = store.beginImport(token.meta)
            imported = begun
            if (!token.stageImport(begun)) return
            staged = true
            imported = null
            onPrepared()
        } catch (_: Throwable) {
            val leftover = if (staged) token.cancel() else null
            (imported ?: leftover)?.let { runCatching { store.abortImport(it) } }
            if (!staged) token.preparationFailed()
            onFailed()
        } finally {
            imported?.let { runCatching { store.abortImport(it) } }
        }
    }
}
