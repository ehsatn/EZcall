package app.ezcall.android

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

internal data class DiscoveredDesktop(val beacon: DesktopBeacon, val lastSeenMs: Long)

internal enum class DesktopPairingTestResult { NONE, OK, FAILED, OFFLINE }

internal enum class DesktopPairingNotice {
    NONE,
    FORGOTTEN,
    FORGET_FAILED,
    FORGET_KEY_CLEANUP_FAILED,
    CANCELLED
}

/**
 * Process-retained pairing state: attempt limiter, selection, discovery cache,
 * the single active pairing operation, live session and persisted record.
 * Activities reattach after rotation and receive the completed result instead
 * of dropping it. All socket/store work runs on background executors.
 */
internal class DesktopPairingCoordinator(
    private val store: DesktopPairingRecordStore,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor(daemonFactory("ezcall-desktop-pairing")),
    private val discoveryExecutor: ExecutorService = Executors.newSingleThreadExecutor(daemonFactory("ezcall-desktop-discovery-io")),
    private val notifyScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(daemonFactory("ezcall-desktop-ui")),
    private val post: (Runnable) -> Unit = { it.run() },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val discoveryFactory: ((onBeacon: (DesktopBeacon) -> Unit, onUnavailable: (Throwable?) -> Unit) -> DesktopDiscovery)? = {
        onBeacon, onUnavailable -> DesktopDiscovery(onBeacon = onBeacon, onUnavailable = onUnavailable)
    },
    private val allowLoopback: Boolean = false,
    private val coalesceMs: Long = 200
) {
    internal interface Listener {
        fun onCoordinatorChanged()
    }

    private data class ActiveOperation(
        val generation: Long,
        val endpointKey: String,
        val peerName: String,
        val cancellation: DesktopPairingCancellation
    )

    val limiter = DesktopAttemptLimiter(DESKTOP_MAX_CODE_ATTEMPTS)

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val discovered = LinkedHashMap<String, DiscoveredDesktop>()
    private val notifyLock = Any()
    private var pendingCoalesced = false

    @Volatile var pairingBusy: Boolean = false
        private set
    @Volatile var stage: DesktopPairingStage? = null
        private set
    @Volatile var lastError: DesktopPairingException? = null
        private set
    @Volatile var lastErrorEndpointKey: String? = null
        private set
    @Volatile var testBusy: Boolean = false
        private set
    @Volatile var testResult: DesktopPairingTestResult = DesktopPairingTestResult.NONE
        private set
    @Volatile var notice: DesktopPairingNotice = DesktopPairingNotice.NONE
        private set
    @Volatile var pairedRecord: DesktopPairedRecord? = null
        private set
    @Volatile var loadComplete: Boolean = false
        private set
    @Volatile var discoveryUnavailable: Boolean = false
        private set
    @Volatile var manualExpanded: Boolean = false
        private set
    @Volatile var manualText: String = ""
        private set
    @Volatile var selectedBeacon: DesktopBeacon? = null
        private set
    @Volatile var completionSequence: Long = 0L
        private set
    @Volatile var forgetBusy: Boolean = false
        private set
    @Volatile var discoveryActive: Boolean = false
        private set

    private var activeOperation: ActiveOperation? = null
    private var operationGeneration = 0L
    private var activeConnection: DesktopSessionConnection? = null
    private var testAttempt = 0L
    private var activeTestAttempt: Long? = null
    private var discovery: DesktopDiscovery? = null
    private var discoveryGeneration = 0L

    init {
        val loadTask = Runnable {
            val loaded = runCatching { store.load() }.getOrNull()
            synchronized(lock) {
                pairedRecord = loaded
                loadComplete = true
            }
            notifyListeners(coalesce = false)
        }
        try {
            executor.execute(loadTask)
        } catch (_: Throwable) {
            synchronized(lock) { loadComplete = true }
            notifyListeners(coalesce = false)
        }
    }

    fun attach(listener: Listener) {
        listeners.addIfAbsent(listener)
        post { listener.onCoordinatorChanged() }
    }

    fun detach(listener: Listener) {
        listeners.remove(listener)
    }

    fun activeConnection(): DesktopSessionConnection? = synchronized(lock) { activeConnection }

    fun openConnection(): DesktopSessionConnection? = synchronized(lock) {
        activeConnection?.takeIf { it.isOpen() }
    }

    fun discoveredSnapshot(): List<DiscoveredDesktop> {
        val now = clockMs()
        return synchronized(lock) {
            discovered.values.filter { now - it.lastSeenMs <= DISCOVERY_EXPIRY_MS }
                .sortedByDescending { it.lastSeenMs }
        }
    }

    fun updateManualText(text: String) {
        synchronized(lock) { manualText = text }
    }

    fun toggleManualExpanded(): Boolean {
        val expanded = synchronized(lock) {
            manualExpanded = !manualExpanded
            manualExpanded
        }
        notifyListeners(coalesce = false)
        return expanded
    }

    fun selectBeacon(beacon: DesktopBeacon) {
        synchronized(lock) {
            selectedBeacon = beacon
            manualText = ""
        }
        notifyListeners(coalesce = false)
    }

    fun currentTarget(): Pair<DesktopEndpoint, String>? {
        val text: String
        val beacon: DesktopBeacon?
        synchronized(lock) {
            text = manualText.trim()
            beacon = selectedBeacon
        }
        if (text.isNotEmpty()) {
            val parsed = DesktopLan.parseEndpoint(text) ?: return null
            return parsed to "EZcall Desktop"
        }
        if (beacon == null) return null
        return beacon.endpoint to DesktopLan.sanitizePeerName(beacon.name, "EZcall Desktop")
    }

    fun currentKnownNonce(): ByteArray? {
        synchronized(lock) {
            if (manualText.trim().isNotEmpty()) return null
            return selectedBeacon?.nonce?.copyOf()
        }
    }

    fun hasManualText(): Boolean = synchronized(lock) { manualText.trim().isNotEmpty() }

    fun startCodePairing(
        endpoint: DesktopEndpoint,
        codeText: String,
        knownNonce: ByteArray?,
        desktopName: String,
        peerName: String
    ): Boolean {
        val nonceCopy = knownNonce?.copyOf()
        val started = startOperation(endpoint.key, peerName, onFinally = { nonceCopy?.fill(0) }) { cancellation, onStage ->
            DesktopPairingClient(
                allowLoopback = allowLoopback,
                onStage = onStage
            ).pairWithCode(
                endpoint = endpoint,
                codeText = codeText,
                knownNonce = nonceCopy,
                desktopName = desktopName,
                peerName = peerName,
                limiter = limiter,
                cancellation = cancellation
            )
        }
        if (!started) nonceCopy?.fill(0)
        return started
    }

    fun startQrPairing(
        endpoint: DesktopEndpoint,
        secret: ByteArray,
        desktopName: String,
        peerName: String
    ): Boolean {
        val owned = secret.copyOf()
        secret.fill(0)
        val started = startOperation(endpoint.key, peerName, onFinally = { owned.fill(0) }) { cancellation, onStage ->
            DesktopPairingClient(
                allowLoopback = allowLoopback,
                onStage = onStage
            ).pairWithQr(
                endpoint = endpoint,
                secret = owned,
                desktopName = desktopName,
                peerName = peerName,
                cancellation = cancellation
            )
        }
        if (!started) owned.fill(0)
        return started
    }

    private fun startOperation(
        endpointKey: String,
        peerName: String,
        onFinally: () -> Unit = {},
        block: (DesktopPairingCancellation, (DesktopPairingStage) -> Unit) -> DesktopPairingResult
    ): Boolean {
        val operation = synchronized(lock) {
            if (activeOperation != null || pairingBusy || testBusy || forgetBusy) return false
            val generation = ++operationGeneration
            val cancellation = DesktopPairingCancellation()
            ActiveOperation(generation, endpointKey, peerName, cancellation).also {
                activeOperation = it
                pairingBusy = true
                stage = DesktopPairingStage.CONNECTING
                lastError = null
                lastErrorEndpointKey = null
                notice = DesktopPairingNotice.NONE
            }
        }
        notifyListeners(coalesce = false)
        var submissionError: Throwable? = null
        val submitted = try {
            executor.execute {
                try {
                    val result = block(operation.cancellation) { newStage ->
                        post {
                            val active = synchronized(lock) {
                                if (activeOperation?.generation == operation.generation) {
                                    stage = newStage
                                    true
                                } else false
                            }
                            if (active) notifyListeners(coalesce = false)
                        }
                    }
                    completeOperation(operation, result)
                } catch (error: Throwable) {
                    val mapped = if (error is DesktopPairingException) error else
                        DesktopPairingException(DesktopPairingError.IO_ERROR, cause = error)
                    failOperation(operation, mapped)
                } finally {
                    onFinally()
                }
            }
            true
        } catch (error: Throwable) {
            submissionError = error
            false
        }
        if (!submitted) {
            val rolledBack = synchronized(lock) {
                if (activeOperation?.generation == operation.generation) {
                    activeOperation = null
                    pairingBusy = false
                    stage = null
                    lastError = DesktopPairingException(DesktopPairingError.IO_ERROR, cause = submissionError)
                    lastErrorEndpointKey = endpointKey
                    true
                } else false
            }
            operation.cancellation.cancel()
            onFinally()
            if (rolledBack) notifyListeners(coalesce = false)
            return false
        }
        return true
    }

    private fun completeOperation(operation: ActiveOperation, result: DesktopPairingResult) {
        val accepted = synchronized(lock) {
            if (activeOperation?.generation != operation.generation) false else {
                activeOperation = null
                true
            }
        }
        if (!accepted) {
            result.connection.close()
            result.wipePsk()
            return
        }
        val previous = synchronized(lock) {
            val old = activeConnection
            activeConnection = result.connection
            testAttempt++
            activeTestAttempt = null
            testBusy = false
            old
        }
        runCatching { previous?.close() }
        val record = DesktopPairedRecord(
            result.desktopName,
            result.endpoint,
            System.currentTimeMillis(),
            peer = DesktopLan.sanitizePeerName(operation.peerName, "Android Sender")
        )
        val saved = try {
            store.save(record, result.psk)
            true
        } catch (_: Throwable) {
            false
        }
        result.wipePsk()
        synchronized(lock) {
            limiter.reset(result.endpoint.key)
            pairedRecord = if (saved) record else null
            pairingBusy = false
            stage = null
            lastError = null
            lastErrorEndpointKey = null
            notice = DesktopPairingNotice.NONE
            completionSequence++
        }
        notifyListeners(coalesce = false)
        testDesktopLink()
    }

    private fun failOperation(operation: ActiveOperation, error: DesktopPairingException) {
        val current = synchronized(lock) {
            if (activeOperation?.generation != operation.generation) false else {
                activeOperation = null
                pairingBusy = false
                stage = null
                lastError = error
                lastErrorEndpointKey = operation.endpointKey
                if (error.error == DesktopPairingError.CANCELLED) notice = DesktopPairingNotice.CANCELLED
                true
            }
        }
        if (current) notifyListeners(coalesce = false)
    }

    fun cancelActivePairing(): Boolean {
        val operation = synchronized(lock) {
            val active = activeOperation ?: return false
            activeOperation = null
            operationGeneration++
            pairingBusy = false
            stage = null
            lastError = null
            lastErrorEndpointKey = null
            notice = DesktopPairingNotice.CANCELLED
            active
        }
        operation.cancellation.cancel()
        notifyListeners(coalesce = false)
        return true
    }

    fun testDesktopLink() {
        val started = synchronized(lock) {
            if (pairingBusy || testBusy || forgetBusy) return
            val current = activeConnection?.takeIf { it.isOpen() }
            if (current == null) {
                testResult = DesktopPairingTestResult.OFFLINE
                testBusy = false
                activeTestAttempt = null
                null
            } else {
                val attempt = ++testAttempt
                testBusy = true
                activeTestAttempt = attempt
                testResult = DesktopPairingTestResult.NONE
                current to attempt
            }
        }
        if (started == null) {
            notifyListeners(coalesce = false)
            return
        }
        val (connection, attempt) = started
        notifyListeners(coalesce = false)
        val submitted = try {
            executor.execute {
                val ok = runCatching { connection.ping() }.isSuccess
                var clearConnection = false
                val changed = synchronized(lock) {
                    var updated = false
                    if (activeTestAttempt == attempt) {
                        activeTestAttempt = null
                        testBusy = false
                        updated = true
                        if (testAttempt == attempt && activeConnection === connection) {
                            if (ok) {
                                testResult = DesktopPairingTestResult.OK
                            } else {
                                testResult = DesktopPairingTestResult.FAILED
                                activeConnection = null
                                clearConnection = true
                            }
                        }
                    } else if (testBusy && activeTestAttempt == null) {
                        // Stale callback when no newer test owns the busy flag.
                        testBusy = false
                        updated = true
                    }
                    updated
                }
                if (clearConnection) runCatching { connection.close() }
                if (changed) notifyListeners(coalesce = false)
            }
            true
        } catch (_: Throwable) {
            false
        }
        if (!submitted) {
            val rolledBack = synchronized(lock) {
                if (activeTestAttempt == attempt) {
                    activeTestAttempt = null
                    testBusy = false
                    testResult = DesktopPairingTestResult.FAILED
                    true
                } else false
            }
            if (rolledBack) notifyListeners(coalesce = false)
        }
    }

    fun forgetDesktop(): Boolean {
        val connection = synchronized(lock) {
            if (pairingBusy || testBusy || forgetBusy) return false
            forgetBusy = true
            testAttempt++
            activeTestAttempt = null
            val current = activeConnection
            activeConnection = null
            current
        }
        notifyListeners(coalesce = false)
        val submitted = try {
            executor.execute {
                runCatching { connection?.close() }
                val outcome = runCatching { store.clear() }.getOrDefault(
                    DesktopPairingClearResult.RECORD_REMOVAL_FAILED
                )
                synchronized(lock) {
                    forgetBusy = false
                    testBusy = false
                    activeTestAttempt = null
                    testResult = DesktopPairingTestResult.NONE
                    when (outcome) {
                        DesktopPairingClearResult.CLEARED -> {
                            pairedRecord = null
                            limiter.clear()
                            notice = DesktopPairingNotice.FORGOTTEN
                        }
                        DesktopPairingClearResult.KEY_CLEANUP_FAILED -> {
                            pairedRecord = null
                            limiter.clear()
                            notice = DesktopPairingNotice.FORGET_KEY_CLEANUP_FAILED
                        }
                        DesktopPairingClearResult.RECORD_REMOVAL_FAILED -> {
                            notice = DesktopPairingNotice.FORGET_FAILED
                        }
                    }
                }
                notifyListeners(coalesce = false)
            }
            true
        } catch (_: Throwable) {
            false
        }
        if (!submitted) {
            val rolledBack = synchronized(lock) {
                if (forgetBusy) {
                    forgetBusy = false
                    if (activeConnection == null && connection != null) activeConnection = connection
                    notice = DesktopPairingNotice.FORGET_FAILED
                    true
                } else false
            }
            if (rolledBack) notifyListeners(coalesce = false)
            return false
        }
        return true
    }

    fun startDiscovery() {
        val factory = discoveryFactory ?: return
        val created: DesktopDiscovery
        val generation: Long
        synchronized(lock) {
            if (discovery != null) return
            generation = ++discoveryGeneration
            discoveryUnavailable = false
            created = factory(
                { beacon ->
                    val current = synchronized(lock) { discoveryGeneration == generation }
                    if (current) addBeacon(beacon)
                },
                {
                    val failed = synchronized(lock) {
                        if (discoveryGeneration != generation) null else {
                            val current = discovery
                            discovery = null
                            discoveryActive = false
                            discoveryUnavailable = true
                            manualExpanded = true
                            discoveryGeneration++
                            current
                        }
                    }
                    if (failed != null) {
                        runCatching { failed.close() }
                        post { notifyListeners(coalesce = false) }
                    }
                }
            )
            discovery = created
            discoveryActive = true
        }
        val submitted = try {
            discoveryExecutor.execute { runCatching { created.start() } }
            true
        } catch (_: Throwable) {
            false
        }
        if (!submitted) {
            val rolledBack = synchronized(lock) {
                if (discovery === created) {
                    discovery = null
                    discoveryActive = false
                    discoveryUnavailable = true
                    discoveryGeneration++
                    true
                } else false
            }
            runCatching { created.close() }
            if (rolledBack) notifyListeners(coalesce = false)
        } else {
            notifyListeners(coalesce = false)
        }
    }

    fun stopDiscovery() {
        val old = synchronized(lock) {
            discoveryGeneration++
            discoveryActive = false
            val current = discovery
            discovery = null
            current
        }
        if (old != null) {
            val submitted = try {
                discoveryExecutor.execute { runCatching { old.closeAndJoin(500) } }
                true
            } catch (_: Throwable) {
                false
            }
            if (!submitted) runCatching { old.close() }
        }
    }

    private fun addBeacon(beacon: DesktopBeacon) {
        val now = clockMs()
        val changed: Boolean
        synchronized(lock) {
            val existing = discovered[beacon.endpoint.key]
            discovered[beacon.endpoint.key] = DiscoveredDesktop(beacon, now)
            if (selectedBeacon?.endpoint == beacon.endpoint && manualText.trim().isEmpty()) {
                selectedBeacon = beacon
            }
            changed = existing == null || existing.beacon.name != beacon.name ||
                !existing.beacon.nonce.contentEquals(beacon.nonce) ||
                existing.beacon.endpoint != beacon.endpoint
        }
        if (changed) notifyListeners(coalesce = true)
    }

    fun pruneDiscovered() {
        val now = clockMs()
        val changed = synchronized(lock) {
            val before = discovered.size
            discovered.entries.removeAll { now - it.value.lastSeenMs > DISCOVERY_EXPIRY_MS }
            discovered.size != before
        }
        if (changed) notifyListeners(coalesce = true)
    }

    fun onActivityStopping() {
        stopDiscovery()
    }

    fun onActivityFinishing() {
        cancelActivePairing()
        stopDiscovery()
    }

    fun shutdown() {
        val connection: DesktopSessionConnection?
        val oldDiscovery: DesktopDiscovery?
        val operation: ActiveOperation?
        synchronized(lock) {
            operation = activeOperation
            activeOperation = null
            pairingBusy = false
            stage = null
            testBusy = false
            activeTestAttempt = null
            forgetBusy = false
            connection = activeConnection
            activeConnection = null
            oldDiscovery = discovery
            discovery = null
            discoveryActive = false
            discoveryGeneration++
            listeners.clear()
        }
        operation?.cancellation?.cancel()
        runCatching { connection?.close() }
        runCatching { oldDiscovery?.close() }
        executor.shutdownNow()
        discoveryExecutor.shutdownNow()
        notifyScheduler.shutdownNow()
    }

    private fun notifyListeners(coalesce: Boolean) {
        if (!coalesce) {
            post {
                val snapshot = listeners.toList()
                for (listener in snapshot) listener.onCoordinatorChanged()
            }
            return
        }
        val scheduled = synchronized(notifyLock) {
            if (pendingCoalesced) false else {
                pendingCoalesced = true
                true
            }
        }
        if (!scheduled) return
        notifyScheduler.schedule({
            synchronized(notifyLock) { pendingCoalesced = false }
            post {
                val snapshot = listeners.toList()
                for (listener in snapshot) listener.onCoordinatorChanged()
            }
        }, coalesceMs, TimeUnit.MILLISECONDS)
    }

    companion object {
        const val DISCOVERY_EXPIRY_MS = 6_000L

        private fun daemonFactory(name: String) = ThreadFactory { runnable ->
            Thread(runnable, name).apply { isDaemon = true }
        }
    }
}
