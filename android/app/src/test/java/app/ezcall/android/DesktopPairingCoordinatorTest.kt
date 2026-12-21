package app.ezcall.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DesktopPairingCoordinatorTest {
    private class FakeStore : DesktopPairingRecordStore {
        @Volatile var loadResult: DesktopPairedRecord? = null
        @Volatile var saved: DesktopPairedRecord? = null
        @Volatile var savedPsk: ByteArray? = null
        @Volatile var saveFailure = false
        @Volatile var clearResult = DesktopPairingClearResult.CLEARED
        @Volatile var loadCalls = 0
        @Volatile var saveCalls = 0
        @Volatile var clearCalls = 0

        override fun load(): DesktopPairedRecord? {
            loadCalls++
            return loadResult
        }

        override fun save(record: DesktopPairedRecord, psk: ByteArray) {
            saveCalls++
            if (saveFailure) throw IllegalStateException("save failed")
            saved = record
            savedPsk = psk.copyOf()
        }

        override fun clear(): DesktopPairingClearResult {
            clearCalls++
            return clearResult
        }
    }

    private fun waitUntil(timeoutMs: Long = 3_000, predicate: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (predicate()) return true
            Thread.sleep(10)
        }
        return predicate()
    }

    private fun newCoordinator(
        store: FakeStore,
        executor: java.util.concurrent.ExecutorService? = null,
        discoveryExecutor: java.util.concurrent.ExecutorService? = null,
        discoveryFactory: ((onBeacon: (DesktopBeacon) -> Unit, onUnavailable: (Throwable?) -> Unit) -> DesktopDiscovery)? = null
    ): DesktopPairingCoordinator =
        DesktopPairingCoordinator(
            store = store,
            executor = executor ?: java.util.concurrent.Executors.newSingleThreadExecutor(),
            discoveryExecutor = discoveryExecutor ?: java.util.concurrent.Executors.newSingleThreadExecutor(),
            post = { it.run() },
            discoveryFactory = discoveryFactory,
            allowLoopback = true,
            coalesceMs = 10
        )

    @Test
    fun retainedSelectionLimiterAndStoredRecordSurviveRecreation() {
        val store = FakeStore()
        val loadedRecord = DesktopPairedRecord(
            "Saved Desktop", DesktopLan.parseEndpoint("192.168.1.20:45678")!!, 123L, "Pixel"
        )
        store.loadResult = loadedRecord
        val coordinator = newCoordinator(store)
        try {
            assertTrue(waitUntil { coordinator.loadComplete })
            assertEquals(loadedRecord, coordinator.pairedRecord)
            assertEquals(1, store.loadCalls)

            val beacon = DesktopBeacon(
                "Desk", DesktopLan.parseEndpoint("192.168.1.21:45678")!!, ByteArray(16) { 0x22 }
            )
            coordinator.selectBeacon(beacon)
            coordinator.updateManualText("not an address")
            assertEquals(beacon, coordinator.selectedBeacon)
            assertNull(coordinator.currentTarget())
            coordinator.updateManualText("192.168.1.20:45678")
            assertEquals("192.168.1.20:45678", coordinator.currentTarget()?.first?.key)
            assertEquals(beacon, coordinator.selectedBeacon)
            coordinator.updateManualText("")
            assertEquals(beacon.endpoint, coordinator.currentTarget()?.first)

            coordinator.limiter.begin(beacon.endpoint.key)
            repeat(2) { coordinator.limiter.recordFailure(beacon.endpoint.key) }
            // Simulated Activity recreation uses the same retained coordinator.
            assertEquals(3, coordinator.limiter.remaining(beacon.endpoint.key))
        } finally {
            coordinator.shutdown()
        }
    }

    @Test(timeout = 15_000)
    fun completedPairingIsSavedAndDeliveredAfterListenerRecreation() {
        val secret = ByteArray(32) { 0x11 }
        val releaseReady = CountDownLatch(1)
        val serverReady = CountDownLatch(1)
        val server = startQrServer(secret, releaseReady, serverReady)
        val store = FakeStore()
        val coordinator = newCoordinator(store)
        val listener = object : DesktopPairingCoordinator.Listener {
            override fun onCoordinatorChanged() {}
        }
        try {
            coordinator.attach(listener)
            val endpoint = server.endpoint
            coordinator.limiter.begin(endpoint.key)
            coordinator.limiter.recordFailure(endpoint.key)
            assertTrue(coordinator.startQrPairing(endpoint, secret.copyOf(), "Test Desktop", "Pixel Test"))
            assertTrue(serverReady.await(3, TimeUnit.SECONDS))
            // Activity is destroyed/rotated while the worker is still finishing.
            coordinator.detach(listener)
            releaseReady.countDown()
            assertTrue(waitUntil { store.saved != null && !coordinator.pairingBusy })
            val record = coordinator.pairedRecord
            assertNotNull(record)
            assertEquals("Test Desktop", record!!.name)
            assertEquals(endpoint, record.endpoint)
            assertEquals("Pixel Test", record.peer)
            assertNotNull(store.savedPsk)
            assertEquals(5, coordinator.limiter.remaining(endpoint.key))
            // A new Activity attaches after completion and sees the retained result.
            val recreated = object : DesktopPairingCoordinator.Listener {
                @Volatile var notified = false
                override fun onCoordinatorChanged() { notified = true }
            }
            coordinator.attach(recreated)
            assertTrue(waitUntil { recreated.notified })
            assertTrue(waitUntil { coordinator.testResult == DesktopPairingTestResult.OK })
            assertNotNull(coordinator.activeConnection())
            coordinator.shutdown()
            server.thread.join(2_000)
            assertNull(server.error.get())
        } finally {
            coordinator.shutdown()
            releaseReady.countDown()
            runCatching { server.socket.close() }
            server.thread.join(1_000)
        }
    }

    @Test(timeout = 10_000)
    fun parallelOperationsAreRejectedAndCancelClosesSocket() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val serverError = AtomicReference<Throwable?>()
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    accepted.countDown()
                    socket.soTimeout = 2_000
                    val input = socket.getInputStream()
                    // Consume the 0x10 request, then block until cancellation closes the socket.
                    if (input.read() >= 0) input.read()
                    closed.countDown()
                }
            } catch (e: Throwable) {
                serverError.set(e)
            } finally {
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }
        val store = FakeStore()
        val coordinator = newCoordinator(store)
        try {
            val endpoint = DesktopLan.parseEndpoint("127.0.0.1:${server.localPort}", allowLoopback = true)!!
            val nonce = ByteArray(16) { 0x22 }
            assertTrue(coordinator.startCodePairing(endpoint, "123456", nonce, "Test Desktop", "Pixel Test"))
            assertTrue(accepted.await(2, TimeUnit.SECONDS))
            assertFalse(coordinator.startQrPairing(endpoint, ByteArray(32), "Test Desktop", "Pixel Test"))
            assertTrue(coordinator.pairingBusy)
            assertTrue(coordinator.cancelActivePairing())
            assertFalse(coordinator.pairingBusy)
            assertEquals(DesktopPairingNotice.CANCELLED, coordinator.notice)
            assertTrue(closed.await(2, TimeUnit.SECONDS))
            thread.join(2_000)
            assertNull(serverError.get())
        } finally {
            coordinator.shutdown()
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    @Test(timeout = 10_000)
    fun forgetSurfacesClearFailureAndLeavesRecordUntilConfirmed() {
        val store = FakeStore()
        val record = DesktopPairedRecord(
            "Saved", DesktopLan.parseEndpoint("192.168.1.20:45678")!!, 123L, "Pixel"
        )
        store.loadResult = record
        store.clearResult = DesktopPairingClearResult.RECORD_REMOVAL_FAILED
        val coordinator = newCoordinator(store)
        try {
            assertTrue(waitUntil { coordinator.loadComplete })
            assertTrue(coordinator.forgetDesktop())
            assertTrue(waitUntil { !coordinator.forgetBusy && coordinator.notice == DesktopPairingNotice.FORGET_FAILED })
            assertEquals(record, coordinator.pairedRecord)
            store.clearResult = DesktopPairingClearResult.CLEARED
            assertTrue(coordinator.forgetDesktop())
            assertTrue(waitUntil { !coordinator.forgetBusy && coordinator.notice == DesktopPairingNotice.FORGOTTEN })
            assertNull(coordinator.pairedRecord)
            assertEquals(2, store.clearCalls)
        } finally {
            coordinator.shutdown()
        }
    }

    @Test(timeout = 10_000)
    fun forgetWithConfirmedRemovalButKeyCleanupFailureClearsRecordAndLimiter() {
        val store = FakeStore()
        val record = DesktopPairedRecord(
            "Saved", DesktopLan.parseEndpoint("192.168.1.20:45678")!!, 123L, "Pixel"
        )
        store.loadResult = record
        store.clearResult = DesktopPairingClearResult.KEY_CLEANUP_FAILED
        val coordinator = newCoordinator(store)
        try {
            assertTrue(waitUntil { coordinator.loadComplete })
            coordinator.limiter.begin(record.endpoint.key)
            coordinator.limiter.recordFailure(record.endpoint.key)
            assertTrue(coordinator.forgetDesktop())
            assertTrue(waitUntil {
                !coordinator.forgetBusy && coordinator.notice == DesktopPairingNotice.FORGET_KEY_CLEANUP_FAILED
            })
            assertNull(coordinator.pairedRecord)
            assertEquals(5, coordinator.limiter.remaining(record.endpoint.key))
        } finally {
            coordinator.shutdown()
        }
    }

    @Test(timeout = 20_000)
    fun linkTestBlocksPairingAndForgetUntilPingFinishes() {
        val secretA = ByteArray(32) { 0x11 }
        val releaseReadyA = CountDownLatch(1)
        val serverReadyA = CountDownLatch(1)
        val pingReleaseA = CountDownLatch(1)
        val serverA = startQrServer(secretA, releaseReadyA, serverReadyA, pingReleaseA)
        val secretB = ByteArray(32) { 0x22 }
        val releaseReadyB = CountDownLatch(1)
        val serverReadyB = CountDownLatch(1)
        val serverB = startQrServer(secretB, releaseReadyB, serverReadyB)
        val store = FakeStore()
        val coordinator = newCoordinator(store)
        try {
            assertTrue(waitUntil { coordinator.loadComplete })
            assertTrue(coordinator.startQrPairing(serverA.endpoint, secretA.copyOf(), "Desk A", "Pixel Test"))
            assertTrue(serverReadyA.await(3, TimeUnit.SECONDS))
            releaseReadyA.countDown()
            assertTrue(waitUntil { store.saved?.name == "Desk A" && !coordinator.pairingBusy })
            assertTrue(waitUntil { coordinator.testBusy })
            val connectionA = coordinator.activeConnection()
            assertNotNull(connectionA)

            // Pairing and forget must not start while the link test owns the connection.
            assertFalse(coordinator.startQrPairing(serverB.endpoint, secretB.copyOf(), "Desk B", "Pixel Test"))
            assertFalse(coordinator.forgetDesktop())
            assertTrue(coordinator.testBusy)
            assertFalse(coordinator.pairingBusy)
            assertFalse(coordinator.forgetBusy)
            assertEquals("Desk A", coordinator.pairedRecord?.name)

            pingReleaseA.countDown()
            assertTrue(waitUntil { !coordinator.testBusy && coordinator.testResult == DesktopPairingTestResult.OK })
            assertEquals(connectionA, coordinator.activeConnection())

            // After the test completes, a new pairing replaces the connection cleanly.
            releaseReadyB.countDown()
            assertTrue(coordinator.startQrPairing(serverB.endpoint, secretB.copyOf(), "Desk B", "Pixel Test"))
            assertTrue(serverReadyB.await(3, TimeUnit.SECONDS))
            assertTrue(waitUntil {
                store.saved?.name == "Desk B" && !coordinator.pairingBusy &&
                    coordinator.testResult == DesktopPairingTestResult.OK && !coordinator.testBusy
            })
            assertEquals(serverB.endpoint, coordinator.activeConnection()?.endpoint)
            coordinator.shutdown()
            assertEquals(2, store.saveCalls)
            serverA.thread.join(2_000)
            serverB.thread.join(2_000)
            assertNull(serverA.error.get())
            assertNull(serverB.error.get())
        } finally {
            coordinator.shutdown()
            releaseReadyA.countDown()
            releaseReadyB.countDown()
            pingReleaseA.countDown()
            runCatching { serverA.socket.close() }
            runCatching { serverB.socket.close() }
            serverA.thread.join(1_000)
            serverB.thread.join(1_000)
        }
    }

    @Test(timeout = 15_000)
    fun rejectedExecutorRollsBackPairingBusyAndWipesSecret() {
        val store = FakeStore()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val coordinator = newCoordinator(store, executor = executor)
        try {
            assertTrue(waitUntil { coordinator.loadComplete })
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
            val endpoint = DesktopLan.parseEndpoint("192.168.1.20:45678")!!
            val secret = ByteArray(32) { 0x33 }
            assertFalse(coordinator.startQrPairing(endpoint, secret, "Desk", "Pixel Test"))
            assertFalse(coordinator.pairingBusy)
            assertNull(coordinator.activeConnection())
            assertTrue("secret must be wiped", secret.all { it == 0.toByte() })
            assertEquals(DesktopPairingError.IO_ERROR, coordinator.lastError?.error)
            assertFalse(
                coordinator.startCodePairing(
                    endpoint, "123456", ByteArray(16) { 0x22 }, "Desk", "Pixel Test"
                )
            )
            assertFalse(coordinator.pairingBusy)
        } finally {
            coordinator.shutdown()
        }
    }

    @Test(timeout = 20_000)
    fun rejectedExecutorCleansLinkTestAndForgetBusyState() {
        val secret = ByteArray(32) { 0x11 }
        val releaseReady = CountDownLatch(1)
        val serverReady = CountDownLatch(1)
        val server = startQrServer(secret, releaseReady, serverReady)
        val store = FakeStore()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val coordinator = newCoordinator(store, executor = executor)
        try {
            assertTrue(waitUntil { coordinator.loadComplete })
            assertTrue(coordinator.startQrPairing(server.endpoint, secret.copyOf(), "Desk", "Pixel Test"))
            assertTrue(serverReady.await(3, TimeUnit.SECONDS))
            releaseReady.countDown()
            assertTrue(waitUntil {
                store.saved != null && !coordinator.pairingBusy &&
                    coordinator.testResult == DesktopPairingTestResult.OK && !coordinator.testBusy
            })
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS))
            val connection = coordinator.activeConnection()
            assertNotNull(connection)

            coordinator.testDesktopLink()
            assertFalse(coordinator.testBusy)
            assertEquals(DesktopPairingTestResult.FAILED, coordinator.testResult)
            assertEquals(connection, coordinator.activeConnection())

            assertFalse(coordinator.forgetDesktop())
            assertFalse(coordinator.forgetBusy)
            assertEquals(DesktopPairingNotice.FORGET_FAILED, coordinator.notice)
            assertEquals(connection, coordinator.activeConnection())
            assertEquals("Desk", coordinator.pairedRecord?.name)
            coordinator.shutdown()
            server.thread.join(2_000)
            assertNull(server.error.get())
        } finally {
            coordinator.shutdown()
            releaseReady.countDown()
            runCatching { server.socket.close() }
            server.thread.join(1_000)
        }
    }

    @Test(timeout = 10_000)
    fun failedDiscoveryIsClearedAndRestartWorks() {
        val store = FakeStore()
        val created = java.util.concurrent.atomic.AtomicInteger()
        val coordinator = newCoordinator(
            store,
            discoveryFactory = { onBeacon, onUnavailable ->
                val port = if (created.getAndIncrement() == 0) -1 else 0
                DesktopDiscovery(
                    port = port,
                    allowLoopback = true,
                    onBeacon = onBeacon,
                    onUnavailable = onUnavailable
                )
            }
        )
        try {
            assertTrue(waitUntil { coordinator.loadComplete })
            coordinator.startDiscovery()
            assertTrue(waitUntil { coordinator.discoveryUnavailable && !coordinator.discoveryActive })
            assertEquals(1, created.get())
            coordinator.startDiscovery()
            assertTrue(waitUntil { coordinator.discoveryActive && !coordinator.discoveryUnavailable })
            assertEquals(2, created.get())
            Thread.sleep(150)
            assertTrue(coordinator.discoveryActive)
            assertFalse(coordinator.discoveryUnavailable)
            coordinator.stopDiscovery()
            assertTrue(waitUntil { !coordinator.discoveryActive })
        } finally {
            coordinator.shutdown()
        }
    }

    private class QrServer(
        val endpoint: DesktopEndpoint,
        val socket: ServerSocket,
        val thread: Thread,
        val error: AtomicReference<Throwable?>
    )

    private fun startQrServer(
        secret: ByteArray,
        releaseReady: CountDownLatch,
        serverReady: CountDownLatch,
        pingRelease: CountDownLatch? = null
    ): QrServer {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val error = AtomicReference<Throwable?>()
        val thread = Thread {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 3_000
                    val peer = TestPeer(socket)
                    val hello = peer.read()
                    val (reply, session) = Wire.makeHello(secret, hello)
                    peer.write(reply)
                    serverReady.countDown()
                    releaseReady.await(3, TimeUnit.SECONDS)
                    peer.write(session.seal("{\"type\":\"ready\"}".toByteArray()))
                    val ready = JSONObject(String(session.open(peer.read())))
                    assertEquals("ready", ready.getString("type"))
                    val ping = JSONObject(String(session.open(peer.read())))
                    assertEquals("ping", ping.getString("type"))
                    pingRelease?.await(3, TimeUnit.SECONDS)
                    val pong = JSONObject().put("type", "pong").put("id", ping.getString("id"))
                    peer.write(session.seal(pong.toString().toByteArray()))
                    runCatching { peer.read() }
                }
            } catch (e: Throwable) {
                error.set(e)
            } finally {
                runCatching { server.close() }
            }
        }.apply { isDaemon = true; start() }
        val endpoint = DesktopLan.parseEndpoint("127.0.0.1:${server.localPort}", allowLoopback = true)!!
        return QrServer(endpoint, server, thread, error)
    }

    private class TestPeer(socket: Socket) {
        private val input = DataInputStream(socket.getInputStream())
        private val output = DataOutputStream(socket.getOutputStream())
        fun read(): ByteArray {
            val size = input.readInt()
            if (size !in 1..Wire.MAX_FRAME) throw IllegalStateException("bad frame $size")
            return ByteArray(size).also { input.readFully(it) }
        }
        fun write(body: ByteArray) {
            output.write(Wire.frame(body))
            output.flush()
        }
    }
}
