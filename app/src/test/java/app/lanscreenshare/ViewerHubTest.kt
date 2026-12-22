package app.lanscreenshare

import app.lanscreenshare.net.ClientSocket
import app.lanscreenshare.signal.HubLimits
import app.lanscreenshare.signal.Viewer
import app.lanscreenshare.signal.ViewerHub
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

class ViewerHubTest {
    private class FakeSocket(override val remoteAddress: String) : ClientSocket {
        val sent = CopyOnWriteArrayList<JSONObject>()
        @Volatile var closed = false
        override fun send(text: String) { sent += JSONObject(text) }
        override fun close(code: Int) { closed = true }
        val reason: String? get() = sent.lastOrNull { it.getString("type") == "bye" }?.getString("reason")
        val pin: String get() = sent.first { it.getString("type") == "pending" }.getString("pin")
    }

    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val events = CopyOnWriteArrayList<String>()
    private var viewers = emptyList<Viewer>()
    private var now = 0L

    private val listener = object : ViewerHub.Listener {
        override fun onViewersChanged(viewers: List<Viewer>) { this@ViewerHubTest.viewers = viewers }
        override fun onApproved(id: String) { events += "approved" }
        override fun onLeft(id: String) { events += "left" }
        override fun onAnswer(id: String, sdp: String) { events += "answer:$sdp" }
        override fun onCandidate(id: String, candidate: ViewerHub.Candidate) { events += "ice" }
    }

    @After fun tearDown() { timer.shutdownNow() }

    private fun hub(limits: HubLimits = HubLimits()) = ViewerHub(CODE, listener, timer, limits) { now }

    private fun ViewerHub.join(address: String = "10.0.0.2", code: String = CODE) =
        FakeSocket(address).also {
            onOpen(it)
            onText(it, """{"type":"join","code":"$code"}""")
        }

    @Test fun `the right code alone does not start video`() {
        val hub = hub()
        val pc = hub.join()
        assertEquals(pc.pin, viewers.single().pin)
        assertFalse(viewers.single().approved)
        assertTrue(events.isEmpty())
        hub.approve(viewers.single().id)
        assertEquals(listOf("approved"), events)
        assertTrue(viewers.single().approved)
    }

    @Test fun `an unapproved viewer cannot signal`() {
        val hub = hub()
        val pc = hub.join()
        hub.onText(pc, """{"type":"answer","sdp":"x"}""")
        assertTrue(pc.closed)
        assertTrue(events.isEmpty() && viewers.isEmpty())
    }

    @Test fun `wrong codes lock the address out, even for the right code`() {
        val hub = hub()
        repeat(5) { assertEquals("bad_code", hub.join(code = "WRONG").reason) }
        assertEquals("blocked", hub.join().reason)
        assertFalse("other devices are unaffected", hub.join("10.0.0.3").closed)
        now += 60_001
        assertFalse(hub.join().closed)
    }

    @Test fun `denying closes the request and starts a cooldown`() {
        val hub = hub()
        val pc = hub.join()
        hub.deny(viewers.single().id)
        assertEquals("denied", pc.reason)
        assertEquals("blocked", hub.join().reason)
        assertTrue(viewers.isEmpty() && events.isEmpty())
    }

    @Test fun `requests cannot flood the phone`() {
        val hub = hub()
        hub.join("10.0.0.2")
        assertEquals("already_waiting", hub.join("10.0.0.2").reason)
        hub.join("10.0.0.3")
        hub.join("10.0.0.4")
        assertEquals("full", hub.join("10.0.0.5").reason)
        assertEquals(3, viewers.map { it.pin }.toSet().size)
    }

    @Test fun `the viewer limit holds`() {
        val hub = hub(HubLimits(maxViewers = 1))
        hub.join("10.0.0.2")
        hub.join("10.0.0.3")
        val (first, second) = viewers.map { it.id }
        hub.approve(first)
        hub.approve(second)
        assertEquals(listOf(first), viewers.map { it.id })
        assertEquals("full", hub.join("10.0.0.4").reason)
    }

    @Test fun `answer is accepted once and leaving is reported once`() {
        val hub = hub()
        val pc = hub.join()
        hub.approve(viewers.single().id)
        hub.onText(pc, """{"type":"answer","sdp":"x"}""")
        hub.onText(pc, """{"type":"ice","candidate":"c","sdpMid":"0","sdpMLineIndex":0}""")
        hub.onText(pc, """{"type":"answer","sdp":"y"}""")
        hub.onClosed(pc)
        assertEquals(listOf("approved", "answer:x", "ice", "left"), events)
    }

    @Test fun `malformed messages close the connection`() {
        for (text in listOf("", "[]", "{}", """{"type":"nope"}""", """{"type":"join"}""", "[".repeat(60_000))) {
            val hub = hub()
            val pc = FakeSocket("10.0.0.9")
            hub.onOpen(pc)
            hub.onText(pc, text)
            assertTrue("accepted: ${text.take(20)}", pc.closed)
        }
    }

    @Test fun `silent and unanswered clients time out`() {
        val hub = hub(HubLimits(joinTimeoutMs = 100, approvalTimeoutMs = 100))
        val silent = FakeSocket("10.0.0.2").also(hub::onOpen)
        val waiting = hub.join("10.0.0.3")
        Thread.sleep(600)
        assertEquals("join_timeout", silent.reason)
        assertEquals("approval_timeout", waiting.reason)
        assertTrue(viewers.isEmpty())
    }

    @Test fun `codes are long and random`() {
        val codes = List(100) { ViewerHub.newCode() }
        assertTrue(codes.all { it.matches(Regex("[A-HJ-NP-Z2-9]{8}")) })
        assertEquals(100, codes.toSet().size)
        assertNotEquals(CODE, codes[0])
    }

    private companion object { const val CODE = "ABCD2345" }
}
