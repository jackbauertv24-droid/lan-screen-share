package app.lanscreenshare.signal

import app.lanscreenshare.net.ClientHandler
import app.lanscreenshare.net.ClientSocket
import org.json.JSONException
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

data class Viewer(
    val id: String,
    val address: String,
    /** Shown on both screens so the user can tell which PC is asking. */
    val pin: String,
    val approved: Boolean,
)

data class HubLimits(
    val maxViewers: Int = 4,
    val maxPending: Int = 3,
    val maxFailures: Int = 5,
    val lockoutMs: Long = 60_000,
    val denyCooldownMs: Long = 30_000,
    val joinTimeoutMs: Long = 10_000,
    val approvalTimeoutMs: Long = 60_000,
    val maxCandidates: Int = 64,
)

/**
 * Decides who may watch. A browser must present the share code *and* be approved on the phone;
 * until then the media layer never hears about it.
 *
 * [Listener] methods are called with the hub's lock held, so they arrive in order. They must
 * only hand work to another thread and never call back into the hub synchronously.
 */
class ViewerHub(
    private val code: String,
    private val listener: Listener,
    private val timer: ScheduledExecutorService,
    private val limits: HubLimits = HubLimits(),
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : ClientHandler {

    interface Listener {
        fun onViewersChanged(viewers: List<Viewer>)
        fun onApproved(id: String)
        /** Only called for viewers that had been approved. */
        fun onLeft(id: String)
        fun onAnswer(id: String, sdp: String)
        fun onCandidate(id: String, candidate: Candidate)
    }

    data class Candidate(val mid: String?, val index: Int, val sdp: String)

    private class Client(val socket: ClientSocket) {
        var viewer: Viewer? = null
        var answered = false
        var candidates = 0
    }

    private class Failures(var count: Int, var blockedUntil: Long, var lastSeen: Long)

    private val lock = Any()
    private val clients = LinkedHashMap<ClientSocket, Client>()
    private val failures = HashMap<String, Failures>()

    override fun onOpen(socket: ClientSocket): Unit = synchronized(lock) {
        clients[socket] = Client(socket)
        later(limits.joinTimeoutMs) {
            if (clients[socket]?.viewer == null) reject(socket, "join_timeout")
        }
    }

    override fun onText(socket: ClientSocket, text: String): Unit = synchronized(lock) {
        val client = clients[socket] ?: return
        try {
            val message = JSONObject(text)
            when (message.getString("type")) {
                "join" -> join(client, message.getString("code"))
                "answer" -> answer(client, message.getString("sdp"))
                "ice" -> candidate(client, message)
                else -> protocolError(socket)
            }
        } catch (_: JSONException) {
            protocolError(socket)
        } catch (_: StackOverflowError) { // absurdly nested JSON
            protocolError(socket)
        }
    }

    override fun onClosed(socket: ClientSocket): Unit = synchronized(lock) { remove(socket) }

    fun approve(id: String): Unit = synchronized(lock) {
        val client = find(id) ?: return
        val viewer = client.viewer ?: return
        if (viewer.approved) return
        if (approvedCount() >= limits.maxViewers) return reject(client.socket, "full")
        client.viewer = viewer.copy(approved = true)
        client.socket.send(JSONObject().put("type", "approved").toString())
        listener.onApproved(id)
        notifyChanged()
    }

    fun deny(id: String): Unit = synchronized(lock) {
        val client = find(id) ?: return
        if (client.viewer?.approved != false) return
        failuresFor(client.socket.remoteAddress).blockedUntil = clock() + limits.denyCooldownMs
        reject(client.socket, "denied")
    }

    fun disconnect(id: String, reason: String): Unit = synchronized(lock) {
        find(id)?.let { reject(it.socket, reason) }
        Unit
    }

    fun closeAll(reason: String): Unit = synchronized(lock) {
        clients.keys.toList().forEach { reject(it, reason) }
    }

    fun sendOffer(id: String, sdp: String): Unit = synchronized(lock) {
        find(id)?.socket?.send(JSONObject().put("type", "offer").put("sdp", sdp).toString())
        Unit
    }

    fun sendCandidate(id: String, candidate: Candidate): Unit = synchronized(lock) {
        find(id)?.socket?.send(
            JSONObject().put("type", "ice")
                .put("candidate", candidate.sdp)
                .put("sdpMid", candidate.mid ?: JSONObject.NULL)
                .put("sdpMLineIndex", candidate.index)
                .toString()
        )
        Unit
    }

    private fun join(client: Client, offeredCode: String) {
        val socket = client.socket
        if (client.viewer != null) return protocolError(socket)

        val record = failures[socket.remoteAddress]
        if (record != null && record.blockedUntil > clock()) return reject(socket, "blocked")

        if (!sameCode(offeredCode)) {
            val failed = failuresFor(socket.remoteAddress)
            failed.count++
            if (failed.count >= limits.maxFailures) {
                failed.count = 0
                failed.blockedUntil = clock() + limits.lockoutMs
            }
            return reject(socket, "bad_code")
        }

        failures.remove(socket.remoteAddress)
        val pending = clients.values.mapNotNull { it.viewer }.filter { !it.approved }
        if (approvedCount() >= limits.maxViewers || pending.size >= limits.maxPending) {
            return reject(socket, "full")
        }
        if (pending.any { it.address == socket.remoteAddress }) return reject(socket, "already_waiting")

        var pin: String
        do pin = "%04d".format(java.util.Locale.ROOT, random.nextInt(10_000)) while (pending.any { it.pin == pin })
        val viewer = Viewer(UUID.randomUUID().toString(), socket.remoteAddress, pin, approved = false)
        client.viewer = viewer
        socket.send(JSONObject().put("type", "pending").put("pin", pin).toString())
        later(limits.approvalTimeoutMs) {
            if (clients[socket]?.viewer?.approved == false) reject(socket, "approval_timeout")
        }
        notifyChanged()
    }

    private fun answer(client: Client, sdp: String) {
        val viewer = client.viewer
        if (viewer?.approved != true || client.answered) return protocolError(client.socket)
        client.answered = true
        listener.onAnswer(viewer.id, sdp)
    }

    private fun candidate(client: Client, message: JSONObject) {
        val viewer = client.viewer
        if (viewer?.approved != true) return protocolError(client.socket)
        if (++client.candidates > limits.maxCandidates) return
        val sdp = message.getString("candidate")
        if (sdp.isEmpty() || sdp.length > 1024) return
        val mid = if (message.isNull("sdpMid")) null else message.getString("sdpMid")
        listener.onCandidate(viewer.id, Candidate(mid, message.optInt("sdpMLineIndex", 0), sdp))
    }

    private fun protocolError(socket: ClientSocket) = reject(socket, "protocol")

    /** Tells the browser why, closes it, and forgets it immediately. */
    private fun reject(socket: ClientSocket, reason: String) {
        socket.send(JSONObject().put("type", "bye").put("reason", reason).toString())
        socket.close(1000)
        remove(socket)
    }

    private fun remove(socket: ClientSocket) {
        val viewer = clients.remove(socket)?.viewer ?: return
        if (viewer.approved) listener.onLeft(viewer.id)
        notifyChanged()
    }

    private fun failuresFor(address: String): Failures {
        val now = clock()
        if (failures.size >= MAX_TRACKED_ADDRESSES) {
            failures.entries.removeAll { it.value.blockedUntil <= now }
            failures.entries.minByOrNull { it.value.lastSeen }
                ?.takeIf { failures.size >= MAX_TRACKED_ADDRESSES }
                ?.let { failures.remove(it.key) }
        }
        return failures.getOrPut(address) { Failures(0, 0, now) }.also { it.lastSeen = now }
    }

    private fun sameCode(offered: String): Boolean =
        MessageDigest.isEqual(offered.trim().uppercase().toByteArray(), code.toByteArray())

    private fun find(id: String): Client? = clients.values.firstOrNull { it.viewer?.id == id }

    private fun approvedCount(): Int = clients.values.count { it.viewer?.approved == true }

    private fun notifyChanged() = listener.onViewersChanged(clients.values.mapNotNull { it.viewer })

    private fun later(delayMs: Long, action: () -> Unit) {
        if (timer.isShutdown) return
        timer.schedule({ synchronized(lock) { action() } }, delayMs, TimeUnit.MILLISECONDS)
    }

    companion object {
        private const val MAX_TRACKED_ADDRESSES = 256
        private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // no 0/O or 1/I
        private val random = SecureRandom()

        /** 40 random bits: unguessable at the rate the lockout allows. */
        fun newCode(): String = String(CharArray(8) { ALPHABET[random.nextInt(ALPHABET.length)] })
    }
}
