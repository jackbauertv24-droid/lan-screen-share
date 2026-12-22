package app.lanscreenshare.net

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One connected browser tab, as seen by the signaling layer. None of these calls block. */
interface ClientSocket {
    val remoteAddress: String
    fun send(text: String)
    fun close(code: Int)
}

interface ClientHandler {
    fun onOpen(socket: ClientSocket)
    fun onText(socket: ClientSocket, text: String)
    /** Called exactly once for every socket that was opened. */
    fun onClosed(socket: ClientSocket)
}

class Asset(val contentType: String, val body: ByteArray)

data class ServerLimits(
    val maxConnections: Int = 32,
    val maxConnectionsPerAddress: Int = 12,
    val maxHeaderBytes: Int = 8 * 1024,
    val maxMessageBytes: Int = 64 * 1024,
    val maxQueuedMessages: Int = 256,
    val httpTimeoutMs: Long = 8_000,
    val pingIntervalMs: Long = 10_000,
    /** Must be well above [pingIntervalMs]: the pong is what keeps an idle viewer alive. */
    val idleTimeoutMs: Int = 30_000,
)

/**
 * A deliberately tiny HTTP + WebSocket server: it serves a fixed set of static assets and
 * upgrades `/ws`. It binds only to the given addresses and bounds everything a stranger on
 * the same network can make it do (connections, header size, message size, time).
 */
class LanServer(
    private val addresses: List<InetAddress>,
    private val requestedPort: Int,
    private val assets: Map<String, Asset>,
    private val handler: ClientHandler,
    private val limits: ServerLimits = ServerLimits(),
) {
    private val listeners = mutableListOf<ServerSocket>()
    private val connections = ConcurrentHashMap<Socket, String>()
    private val webSockets = ConcurrentHashMap.newKeySet<WebSocketConnection>()
    private val timer: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor {
        Thread(it, "lan-server-timer").apply { isDaemon = true }
    }

    @Volatile
    private var stopped = false

    @Volatile
    private var allowedHosts: Set<String> = emptySet()

    var port: Int = requestedPort
        private set

    /** Throws [IOException] if any address cannot be bound; nothing is left open in that case. */
    fun start() {
        try {
            for (address in addresses) {
                val listener = ServerSocket()
                listeners += listener
                listener.reuseAddress = true
                listener.bind(InetSocketAddress(address, port), 16)
                port = listener.localPort
            }
        } catch (e: IOException) {
            stop()
            throw e
        }
        allowedHosts = addresses.map { "${it.hostAddress}:$port" }.toSet()
        for (listener in listeners) {
            thread(name = "lan-server-accept", isDaemon = true) { acceptLoop(listener) }
        }
    }

    /** Says goodbye to every viewer, then force-closes whatever is left. Does not block. */
    fun stop() {
        if (stopped) return
        stopped = true
        listeners.forEach { it.closeQuietly() }
        webSockets.forEach { it.close(1001) }
        timer.schedule({
            connections.keys.forEach { it.closeQuietly() }
            timer.shutdown()
        }, 1, TimeUnit.SECONDS)
    }

    private fun acceptLoop(listener: ServerSocket) {
        while (!stopped) {
            val socket = try {
                listener.accept()
            } catch (_: IOException) {
                if (listener.isClosed) return
                Thread.sleep(50) // e.g. out of file descriptors: do not spin
                continue
            }
            val remote = socket.inetAddress.hostAddress.orEmpty()
            // Only this server's accept threads add entries, so the limits can be exceeded by
            // at most the number of listeners.
            if (connections.size >= limits.maxConnections ||
                connections.values.count { it == remote } >= limits.maxConnectionsPerAddress
            ) {
                socket.closeQuietly()
                continue
            }
            connections[socket] = remote
            try {
                thread(name = "lan-server-client", isDaemon = true) {
                    try {
                        serve(socket, remote)
                    } catch (_: IOException) {
                        // Disconnects and timeouts are routine.
                    } catch (_: RejectedExecutionException) {
                        // The server was stopped while this request was starting.
                    } finally {
                        socket.closeQuietly()
                        connections.remove(socket)
                    }
                }
            } catch (_: OutOfMemoryError) { // thread could not be created
                socket.closeQuietly()
                connections.remove(socket)
            }
        }
    }

    private fun serve(socket: Socket, remote: String) {
        socket.tcpNoDelay = true
        // An absolute deadline, so a client trickling one byte at a time gains nothing.
        val deadline = closeLater(socket, limits.httpTimeoutMs)
        val input = BufferedInputStream(socket.getInputStream())
        val request = readRequest(input) ?: return respond(socket, "400 Bad Request")

        // Rejecting unknown Host values defeats DNS rebinding from a hostile web page.
        val host = request.headers["host"]
        if (host == null || host !in allowedHosts) return respond(socket, "403 Forbidden")
        if (request.method != "GET") return respond(socket, "405 Method Not Allowed")

        if (request.path != "/ws") {
            val asset = assets[request.path] ?: return respond(socket, "404 Not Found")
            return respond(socket, "200 OK", asset, host)
        }

        val key = request.headers["sec-websocket-key"].orEmpty()
        if (!request.headers["upgrade"].equals("websocket", ignoreCase = true) ||
            request.headers["sec-websocket-version"] != "13" || key.length != 24
        ) {
            return respond(socket, "400 Bad Request")
        }
        // Browsers always send Origin; only our own page may open the signaling socket.
        if (request.headers["origin"] != "http://$host") return respond(socket, "403 Forbidden")

        socket.getOutputStream().write(
            ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: ${WebSocketCodec.acceptKey(key)}\r\n\r\n").toByteArray()
        )
        // If the deadline already fired the socket is closed and the next read simply fails.
        deadline.cancel(false)
        WebSocketConnection(socket, input, remote).run()
    }

    private class Request(val method: String, val path: String, val headers: Map<String, String>)

    private fun readRequest(input: InputStream): Request? {
        val buffer = ByteArrayOutputStream()
        var matched = 0
        while (matched < 4) {
            val byte = input.read()
            if (byte < 0 || buffer.size() >= limits.maxHeaderBytes) return null
            buffer.write(byte)
            matched = when {
                byte == HEADER_END[matched].code -> matched + 1
                byte == '\r'.code -> 1
                else -> 0
            }
        }
        val lines = String(buffer.toByteArray(), Charsets.ISO_8859_1).trimEnd().split("\r\n")
        val parts = lines[0].split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return null
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            val name = line.substring(0, colon).lowercase()
            if (headers.put(name, line.substring(colon + 1).trim()) != null && name == "host") return null
        }
        return Request(parts[0], parts[1].substringBefore('?'), headers)
    }

    private fun respond(socket: Socket, status: String, asset: Asset? = null, host: String = "") {
        val body = asset?.body ?: status.toByteArray()
        val header = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: ${asset?.contentType ?: "text/plain; charset=utf-8"}\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Cross-Origin-Resource-Policy: same-origin\r\n")
            append(
                "Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; " +
                    "img-src 'self' data:; " + (if (host.isEmpty()) "" else "connect-src ws://$host; ") +
                    "base-uri 'none'; form-action 'none'; frame-ancestors 'none'\r\n"
            )
            append("\r\n")
        }
        socket.getOutputStream().write(header.toByteArray() + body)
        socket.shutdownOutput()
    }

    private fun closeLater(socket: Socket, delayMs: Long): ScheduledFuture<*> =
        timer.schedule({ socket.closeQuietly() }, delayMs, TimeUnit.MILLISECONDS)

    private inner class WebSocketConnection(
        private val socket: Socket,
        private val input: InputStream,
        override val remoteAddress: String,
    ) : ClientSocket {
        private val queue = ArrayBlockingQueue<ByteArray>(limits.maxQueuedMessages)

        @Volatile
        private var closing = false

        fun run() {
            socket.soTimeout = limits.idleTimeoutMs
            val pings = timer.scheduleWithFixedDelay(
                { enqueue(PING_FRAME) }, limits.pingIntervalMs, limits.pingIntervalMs, TimeUnit.MILLISECONDS
            )
            val writer = thread(name = "lan-server-writer", isDaemon = true) { writeLoop() }
            webSockets += this
            if (stopped) close(1001)
            try {
                handler.onOpen(this)
                readLoop()
            } catch (e: WebSocketError) {
                close(e.code)
                writer.join(CLOSE_GRACE_MS)
            } finally {
                closing = true
                webSockets -= this
                pings.cancel(false)
                socket.closeQuietly()
                writer.interrupt()
                handler.onClosed(this)
            }
        }

        private fun readLoop() {
            var message: ByteArrayOutputStream? = null
            while (true) {
                val frame = WebSocketCodec.readFrame(input, limits.maxMessageBytes) ?: return
                when (frame.opcode) {
                    WebSocketCodec.PING -> enqueue(WebSocketCodec.encode(WebSocketCodec.PONG, frame.payload))
                    WebSocketCodec.PONG -> Unit
                    WebSocketCodec.CLOSE -> {
                        if (closing) return
                        throw WebSocketError(1000, "closed by peer")
                    }
                    WebSocketCodec.TEXT, WebSocketCodec.CONTINUATION -> {
                        val isStart = frame.opcode == WebSocketCodec.TEXT
                        if (isStart == (message != null)) throw WebSocketError(1002, "bad fragmentation")
                        val buffer = message ?: ByteArrayOutputStream()
                        if (buffer.size() + frame.payload.size > limits.maxMessageBytes) {
                            throw WebSocketError(1009, "message too big")
                        }
                        buffer.write(frame.payload)
                        message = if (frame.fin) null else buffer
                        if (frame.fin && !closing) {
                            handler.onText(this, WebSocketCodec.decodeText(buffer.toByteArray()))
                        }
                    }
                    WebSocketCodec.BINARY -> throw WebSocketError(1003, "text only")
                    else -> throw WebSocketError(1002, "unknown opcode")
                }
            }
        }

        private fun writeLoop() {
            try {
                val output = socket.getOutputStream()
                while (true) {
                    val frame = queue.take()
                    output.write(frame)
                    if (frame[0].toInt() and 0x0F == WebSocketCodec.CLOSE) {
                        socket.shutdownOutput()
                        return
                    }
                }
            } catch (_: IOException) {
                socket.closeQuietly()
            } catch (_: InterruptedException) {
                // The reader finished; nothing left to write to.
            }
        }

        override fun send(text: String) {
            if (!closing) enqueue(WebSocketCodec.encode(WebSocketCodec.TEXT, text.toByteArray()))
        }

        override fun close(code: Int) {
            if (closing) return
            closing = true
            enqueue(WebSocketCodec.encodeClose(code))
            try {
                closeLater(socket, CLOSE_GRACE_MS)
            } catch (_: RejectedExecutionException) {
                socket.closeQuietly()
            }
        }

        private fun enqueue(frame: ByteArray) {
            // A peer that stopped reading does not get to grow our memory.
            if (!queue.offer(frame)) socket.closeQuietly()
        }
    }

    private companion object {
        const val HEADER_END = "\r\n\r\n"
        const val CLOSE_GRACE_MS = 1_000L
        val PING_FRAME = WebSocketCodec.encode(WebSocketCodec.PING, ByteArray(0))

        fun ServerSocket.closeQuietly() = try { close() } catch (_: IOException) {}
        fun Socket.closeQuietly() = try { close() } catch (_: IOException) {}
    }
}
