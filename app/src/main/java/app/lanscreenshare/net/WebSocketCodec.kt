package app.lanscreenshare.net

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64

/** A protocol violation; [code] is the WebSocket close code to answer with. */
class WebSocketError(val code: Int, message: String) : IOException(message)

/**
 * The small part of RFC 6455 a server needs. Every length is checked against a limit *before*
 * memory is allocated, because the peer has not authenticated yet when this code runs.
 */
object WebSocketCodec {
    const val CONTINUATION = 0x0
    const val TEXT = 0x1
    const val BINARY = 0x2
    const val CLOSE = 0x8
    const val PING = 0x9
    const val PONG = 0xA

    private const val ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    fun acceptKey(key: String): String = Base64.getEncoder().encodeToString(
        MessageDigest.getInstance("SHA-1").digest((key + ACCEPT_GUID).toByteArray(Charsets.US_ASCII))
    )

    /** Returns null on a clean end of stream between frames. */
    fun readFrame(input: InputStream, maxPayload: Int): Frame? {
        val first = input.read()
        if (first < 0) return null
        val second = input.readOrThrow()

        val opcode = first and 0x0F
        val fin = first and 0x80 != 0
        if (first and 0x70 != 0) throw WebSocketError(1002, "reserved bits set")
        if (second and 0x80 == 0) throw WebSocketError(1002, "client frames must be masked")

        val length: Long = when (val short = second and 0x7F) {
            126 -> input.readNumber(2)
            127 -> input.readNumber(8)
            else -> short.toLong()
        }
        if (opcode >= CLOSE && (!fin || length > 125)) throw WebSocketError(1002, "bad control frame")
        if (length < 0 || length > maxPayload) throw WebSocketError(1009, "message too big")

        val mask = input.readExactly(4)
        val payload = input.readExactly(length.toInt())
        for (i in payload.indices) {
            payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        return Frame(fin, opcode, payload)
    }

    fun encode(opcode: Int, payload: ByteArray): ByteArray {
        val size = payload.size
        val header = when {
            size < 126 -> byteArrayOf((0x80 or opcode).toByte(), size.toByte())
            size < 65536 -> byteArrayOf(
                (0x80 or opcode).toByte(), 126, (size shr 8).toByte(), size.toByte()
            )
            else -> ByteBuffer.allocate(10)
                .put((0x80 or opcode).toByte()).put(127).putLong(size.toLong()).array()
        }
        return header + payload
    }

    fun encodeClose(code: Int): ByteArray =
        encode(CLOSE, byteArrayOf((code shr 8).toByte(), code.toByte()))

    fun decodeText(payload: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(payload)).toString()
    } catch (_: CharacterCodingException) {
        throw WebSocketError(1007, "invalid UTF-8")
    }

    private fun InputStream.readOrThrow(): Int = read().also { if (it < 0) throw EOFException() }

    private fun InputStream.readNumber(bytes: Int): Long {
        var value = 0L
        repeat(bytes) { value = (value shl 8) or readOrThrow().toLong() }
        return value
    }

    private fun InputStream.readExactly(count: Int): ByteArray {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = read(buffer, offset, count - offset)
            if (read < 0) throw EOFException()
            offset += read
        }
        return buffer
    }
}
