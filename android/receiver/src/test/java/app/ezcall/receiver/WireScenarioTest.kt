package app.ezcall.receiver

import app.ezcall.android.PairKey
import app.ezcall.android.SmsCursor
import app.ezcall.android.Wire
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WireScenarioTest {
    @Test fun senderAndReceiverExchangeSyntheticEventsUsingTheSharedContract() {
        val keys = JSONObject(fixture("protocol-v1.json"))
        val secret = requireNotNull(PairKey.parseQr(keys.getString("qr")))
        val client = keys.getString("clientHello").hexToByteArray().copyOfRange(1, 66)
        val server = keys.getString("androidHello").hexToByteArray().copyOfRange(1, 66)
        // The fixture uses private scalars one and two, so the shared secret is the x-coordinate of 2G.
        val shared = server.copyOfRange(1, 33)
        val sender = Wire.derive(secret, shared, client, server)
        val receiver = Wire.derive(secret, shared, client, server, central = true)
        assertArrayEquals(keys.getString("nextKey").hexToByteArray(), sender.next)
        assertArrayEquals(sender.next, receiver.next)

        val toSender = Wire.Reader()
        val toReceiver = Wire.Reader()
        val scenario = JSONArray(fixture("protocol-scenario.json"))
        val delivered = mutableListOf<String>()
        val contacts = mutableListOf<ReceivedContact>()
        val messages = mutableListOf<ReceivedSms>()
        val states = mutableListOf<String>()
        var stored = ReceiverData()
        var syncID: String? = null
        for (index in 0 until scenario.length()) {
            val event = scenario.getJSONObject(index)
            val fromSender = event.getString("from") == "sender"
            val source = if (fromSender) sender else receiver
            val destination = if (fromSender) receiver else sender
            val reader = if (fromSender) toReceiver else toSender
            val message = event.getString("json")
            val expected = event.getString("sealed").hexToByteArray()
            val ciphertext = source.seal(message.toByteArray())
            assertArrayEquals(expected, ciphertext)
            val frames = mutableListOf<ByteArray>()
            Wire.frame(ciphertext).asList().chunked(20).forEach { reader.feed(it.toByteArray(), frames::add) }
            val envelope = destination.open(frames.single()).decodeToString()
            assertEquals(message, envelope)
            assertThrows(IllegalArgumentException::class.java) { destination.open(ciphertext) }
            val packet = JSONObject(envelope)
            val type = packet.getString("type")
            delivered += type
            when (type) {
                "sync" -> syncID = packet.getString("id")
                "sync_begin", "contacts_batch", "sms_batch", "sync_end" -> {
                    assertEquals(syncID, packet.getString("id"))
                    when (type) {
                        "contacts_batch" -> contacts += packet.getJSONArray("items").read(5000, JSONObject::contact)
                        "sms_batch" -> messages += packet.getJSONArray("items").read(100, JSONObject::sms)
                        "sync_end" -> stored = stored.copy(contacts = contacts.toList())
                            .mergeSmsPage(messages, SmsCursor.decode(packet.getString("smsCursor")))
                    }
                }
                "call" -> {
                    val call = requireNotNull(packet.call())
                    states += call.state
                    stored = stored.copy(calls = listOf(call) + stored.calls.filterNot { it.id == call.id })
                }
                "sms" -> stored = stored.mergeSmsPage(listOf(requireNotNull(packet.sms())), stored.smsCursor)
            }
        }
        assertEquals(listOf("ready", "ready", "sync", "sync_begin", "contacts_batch", "sms_batch", "sync_end",
            "call", "call_answer", "call", "call_end", "call", "sms"), delivered)
        assertEquals("QA contact", stored.contacts.single().name)
        assertEquals("Synthetic SMS from QA", stored.messages.single().body)
        assertEquals("1700000001000:1", stored.smsCursor?.encode())
        assertEquals(listOf("ringing", "active", "ended"), states)
        assertEquals("ended", stored.calls.single().state)
    }

    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/$name")).bufferedReader().use { it.readText() }
}
