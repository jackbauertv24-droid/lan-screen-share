package app.lanscreenshare

import app.lanscreenshare.net.Asset
import app.lanscreenshare.net.ClientHandler
import app.lanscreenshare.net.ClientSocket
import app.lanscreenshare.net.LanServer
import app.lanscreenshare.net.ServerLimits
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Talks to the real server over real sockets, including as a hostile client. */
class LanServerTest {
    private class Recorder : ClientHandler {
        val opened = LinkedBlockingQueue<ClientSocket>()
        val texts = LinkedBlockingQueue<String>()
        val closed = CountDownLatch(1)
        override fun onOpen(socket: ClientSocket) { opened += socket }
        override fun onText(socket: ClientSocket, text: String) { texts += text }
        override fun onClosed(socket: ClientSocket) = closed.countDown()
    }

    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val recorder = Recorder()
    private var server: LanServer? = null

    @After fun tearDown() { server?.stop() }

    private fun serve(limits: ServerLimits = ServerLimits()): LanServer {
        val page = Asset("text/html; charset=utf-8", "<p>page</p>".toByteArray())
        return LanServer(listOf(loopback), 0, mapOf("/" to page), recorder, limits)
            .also { it.start(); server = it }
    }

    private fun LanServer.connect() = Socket(loopback, port).apply { soTimeout = 5_000 }

    private fun LanServer.http(request: String): String = connect().use {
        it.getOutputStream().write(request.replace("HOST", "127.0.0.1:$port").toByteArray())
        String(it.getInputStream().readBytes())
    }

    private fun LanServer.upgrade(origin: String = "http://127.0.0.1:$port"): Pair<Socket, String> {
        val socket = connect()
        socket.getOutputStream().write(
            ("GET /ws HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n" +
                "Origin: $origin\r\n\r\n").toByteArray()
        )
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) head.append(socket.getInputStream().read().also { check(it >= 0) }.toChar())
        return socket to head.toString()
    }

    private fun frame(first: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(first)
        if (payload.size < 126) out.write(0x80 or payload.size)
        else { out.write(0x80 or 126); out.write(payload.size shr 8); out.write(payload.size and 255) }
        val mask = byteArrayOf(1, 2, 3, 4)
        out.write(mask)
        payload.forEachIndexed { i, b -> out.write(b.toInt() xor mask[i % 4].toInt()) }
        return out.toByteArray()
    }

    /** Reads one short server frame as opcode to payload, or null at end of stream. */
    private fun InputStream.frame(): Pair<Int, ByteArray>? {
        val first = read()
        if (first < 0) return null
        return (first and 15) to readNBytes(read())
    }

    private fun assertClosedWith(code: Int, socket: Socket) {
        val (opcode, payload) = socket.getInputStream().frame()!!
        assertEquals(8, opcode)
        assertEquals(code, ByteBuffer.wrap(payload).short.toInt())
        assertTrue(recorder.closed.await(5, TimeUnit.SECONDS))
    }

    @Test fun `serves only known pages, with security headers`() {
        val server = serve()
        val page = server.http("GET / HTTP/1.1\r\nHost: HOST\r\n\r\n")
        assertTrue(page.startsWith("HTTP/1.1 200") && page.endsWith("<p>page</p>"))
        assertTrue("frame-ancestors 'none'" in page && "connect-src ws://127.0.0.1:${server.port};" in page)
        assertTrue(server.http("GET /../secret HTTP/1.1\r\nHost: HOST\r\n\r\n").startsWith("HTTP/1.1 404"))
        assertTrue(server.http("POST / HTTP/1.1\r\nHost: HOST\r\n\r\n").startsWith("HTTP/1.1 405"))
        assertTrue(server.http("nonsense\r\n\r\n").startsWith("HTTP/1.1 400"))
    }

    @Test fun `rejects foreign Host and Origin`() {
        val server = serve()
        assertTrue(server.http("GET / HTTP/1.1\r\nHost: evil.example\r\n\r\n").startsWith("HTTP/1.1 403"))
        val (socket, head) = server.upgrade(origin = "http://evil.example")
        socket.close()
        assertTrue(head.startsWith("HTTP/1.1 403"))
        assertTrue(recorder.opened.isEmpty())
    }

    @Test fun `upgrades and exchanges text, including fragments`() {
        val (socket, head) = serve().upgrade()
        // Key and answer are the example from RFC 6455.
        assertTrue("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=" in head)
        val out = socket.getOutputStream()
        out.write(frame(0x81, "héllo".toByteArray()))
        assertEquals("héllo", recorder.texts.poll(5, TimeUnit.SECONDS))
        out.write(frame(0x01, "one ".toByteArray()))
        out.write(frame(0x80, "two".toByteArray()))
        assertEquals("one two", recorder.texts.poll(5, TimeUnit.SECONDS))
        recorder.opened.poll(5, TimeUnit.SECONDS)!!.send("reply")
        assertEquals("reply", String(socket.getInputStream().frame()!!.second))
        socket.close()
        assertTrue(recorder.closed.await(5, TimeUnit.SECONDS))
    }

    /** The original app dropped every viewer after five quiet seconds. */
    @Test fun `a quiet client that answers pings stays connected, a dead one does not`() {
        val limits = ServerLimits(pingIntervalMs = 200, idleTimeoutMs = 800)
        val (socket, _) = serve(limits).upgrade()
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500)
        while (System.nanoTime() < end) {
            assertEquals(9, socket.getInputStream().frame()!!.first)
            socket.getOutputStream().write(frame(0x8A, ByteArray(0)))
        }
        assertEquals(1, recorder.closed.count)
        assertTrue("stopped answering, so must be dropped", recorder.closed.await(3, TimeUnit.SECONDS))
    }

    /** The original app tried to allocate whatever size a stranger announced. */
    @Test fun `a huge announced frame is refused before allocation`() {
        val (socket, _) = serve().upgrade()
        socket.getOutputStream().write(
            ByteBuffer.allocate(10).put(0x81.toByte()).put(0xFF.toByte()).putLong(0x7FFFFFF0L).array()
        )
        assertClosedWith(1009, socket)
    }

    @Test fun `fragments cannot add up past the limit`() {
        val (socket, _) = serve(ServerLimits(maxMessageBytes = 1000)).upgrade()
        socket.getOutputStream().write(frame(0x01, ByteArray(900)) + frame(0x80, ByteArray(900)))
        assertClosedWith(1009, socket)
    }

    @Test fun `unmasked frames and invalid UTF-8 are refused`() {
        val server = serve()
        val (unmasked, _) = server.upgrade()
        unmasked.getOutputStream().write(byteArrayOf(0x81.toByte(), 1, 65))
        assertClosedWith(1002, unmasked)
        val (badText, _) = server.upgrade()
        badText.getOutputStream().write(frame(0x81, byteArrayOf(0xC3.toByte(), 0x28)))
        assertClosedWith(1007, badText)
    }

    @Test fun `slow and oversized requests are cut off`() {
        val server = serve(ServerLimits(httpTimeoutMs = 500, maxHeaderBytes = 200))
        server.connect().use { slow ->
            slow.getOutputStream().write("GET / HT".toByteArray())
            val ended = try { slow.getInputStream().read() } catch (_: SocketException) { -1 }
            assertEquals(-1, ended)
        }
        val big = server.connect()
        big.getOutputStream().write(("GET / HTTP/1.1\r\nX: " + "a".repeat(250)).toByteArray())
        val reply = String(big.getInputStream().readBytes())
        assertTrue(reply, reply.startsWith("HTTP/1.1 400"))
    }

    @Test fun `connections per address are limited`() {
        val server = serve(ServerLimits(maxConnectionsPerAddress = 2))
        val (first, _) = server.upgrade()
        val (second, _) = server.upgrade()
        server.connect().use { third ->
            val ended = try { third.getInputStream().read() } catch (_: SocketException) { -1 }
            assertEquals(-1, ended)
        }
        assertFalse(first.isClosed || second.isClosed)
    }

    @Test fun `stop says goodbye and frees the port`() {
        val server = serve()
        val (socket, _) = server.upgrade()
        recorder.opened.poll(5, TimeUnit.SECONDS)
        server.stop()
        assertClosedWith(1001, socket)
        assertNull(runCatching { Socket(loopback, server.port).close() }.getOrNull())
        LanServer(listOf(loopback), server.port, emptyMap(), recorder).apply { start(); stop() }
    }
}
