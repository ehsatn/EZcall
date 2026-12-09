package app.ezcall.receiver

import android.os.Handler
import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import app.ezcall.android.ConnectionCheck
import app.ezcall.android.DiagnosticReportWire
import app.ezcall.android.LinkIssue
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ConnectionCheckTest {
    @Test
    fun responderRetainsGattProgressInTheSharedReport() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.runOnMainSync {
            try {
                ConnectionCheck.reset(context)
                val id = UUID.randomUUID().toString()
                ConnectionCheck.respond(context, "android_receiver", true, true, id, diagnostic = true) {
                    ConnectionCheck.pongSubmitted(id, 0)
                    true
                }
                ConnectionCheck.pongCallback(id, 0, final = false)
                ConnectionCheck.pongCallback(id, 0, final = true)
                val report = ConnectionCheck.receiverReport(context, true, true, JSONArray())
                val safe = checkNotNull(DiagnosticReportWire.receiverReport(report, "android_receiver"))
                val attempt = safe.getJSONArray("peer_attempts").getJSONObject(0)
                assertEquals(id, attempt.getString("attempt_id"))
                val delivery = attempt.getJSONObject("pong_delivery")
                assertEquals(0, delivery.getInt("submit_status"))
                assertTrue(delivery.getBoolean("complete"))
            } finally {
                ConnectionCheck.reset(context)
            }
        }
    }

    @Test
    fun blockedTestReportsOnlyPrerequisites() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            try {
                ConnectionCheck.reset()
                ConnectionCheck.start(instrumentation.targetContext, "android_receiver", true, LinkIssue.NOT_PAIRED,
                    ping = { error("A blocked test cannot send a ping") }, reconnect = {},
                    serviceRunning = { false }, changed = {})
                val report = checkNotNull(ConnectionCheck.report())
                val attempt = report.getJSONArray("attempts").getJSONObject(0)
                assertEquals("not_paired", attempt.getString("error"))
                assertEquals("[\"prerequisites\"]", attempt.getJSONArray("milestones").toString())
                assertEquals("prerequisites", attempt.getJSONArray("timeline").getJSONObject(0).getString("step"))
            } finally {
                ConnectionCheck.reset()
            }
        }
    }

    @Test
    fun optionalPingRetryKeepsTheOriginalAttemptAndAcceptsItsReply() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val finished = CountDownLatch(1)
        val sent = mutableListOf<String>()
        try {
            instrumentation.runOnMainSync {
                ConnectionCheck.reset(context)
                ConnectionCheck.start(context, "android_receiver", true, null, ping = { id ->
                    sent += id
                    if (sent.size == 2) Handler(Looper.getMainLooper()).post { ConnectionCheck.reply(id) }
                    true
                }, reconnect = {}, retryPing = true, serviceRunning = { true },
                    changed = { if (!ConnectionCheck.running) finished.countDown() })
            }
            assertTrue(finished.await(8, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                assertEquals(2, sent.size)
                assertEquals(sent[0], sent[1])
                val attempts = checkNotNull(ConnectionCheck.report()).getJSONArray("attempts")
                assertEquals(1, attempts.length())
                val attempt = attempts.getJSONObject(0)
                assertTrue(attempt.isNull("error"))
                assertEquals(sent[0], attempt.getString("attempt_id"))
            }
        } finally {
            instrumentation.runOnMainSync { ConnectionCheck.reset(context) }
        }
    }

    @Test
    fun resetClearsBothObservationsAndIgnoresLateCallbacks() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        instrumentation.runOnMainSync {
            try {
                var pingId = ""
                fun start() = ConnectionCheck.start(context, "android_receiver", true, null,
                    ping = { pingId = it; true }, reconnect = {}, serviceRunning = { true }, changed = {})

                ConnectionCheck.respond(context, "android_receiver", true, true, UUID.randomUUID().toString(),
                    diagnostic = true) { true }
                assertNotNull(ConnectionCheck.report())
                start()
                ConnectionCheck.reply(UUID.randomUUID().toString())
                assertEquals(pingId, ConnectionCheck.pendingRequestId)
                assertNull(ConnectionCheck.report())
                ConnectionCheck.reply(pingId)
                assertNull(ConnectionCheck.pendingRequestId)
                assertNotNull(ConnectionCheck.report())
                ConnectionCheck.reset()
                assertNull(ConnectionCheck.report())

                start()
                ConnectionCheck.reset()
                ConnectionCheck.reply(pingId)
                assertFalse(ConnectionCheck.running)
                assertNull(ConnectionCheck.report())

                ConnectionCheck.respond(context, "android_receiver", true, true, UUID.randomUUID().toString(),
                    diagnostic = true) {
                    ConnectionCheck.reset()
                    true
                }
                assertNull(ConnectionCheck.report())
            } finally {
                ConnectionCheck.reset()
            }
        }
    }
}
