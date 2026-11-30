package caileinet.audiolink

import java.nio.ByteBuffer
import java.nio.ByteOrder

object Protocol {

    const val PORT = 47820
    const val SAMPLE_RATE = 48000
    const val CHANNELS = 2
    const val BITS = 16
    const val HEADER_SIZE = 23
    const val FRAME_SAMPLES = 240
    const val FRAME_BYTES = FRAME_SAMPLES * CHANNELS * (BITS / 8)

    const val TYPE_AUDIO: Byte = 0
    const val TYPE_HELLO: Byte = 1
    const val TYPE_HELLO_ACK: Byte = 2
    const val TYPE_KEEPALIVE: Byte = 3
    const val TYPE_BYE: Byte = 4
    const val TYPE_DISCOVER: Byte = 5
    const val TYPE_ANNOUNCE: Byte = 6

    data class Packet(
        val type: Byte,
        val seq: Int,
        val timestampUs: Long,
        val sessionId: Int,
        val payload: ByteArray,
    ) {
        val payloadText: String
            get() = String(payload, Charsets.UTF_8)
    }

    fun build(type: Byte, seq: Int, timestampUs: Long, sessionId: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('D'.code.toByte())
        buf.put('A'.code.toByte())
        buf.put('L'.code.toByte())
        buf.put('1'.code.toByte())
        buf.put(type)
        buf.putInt(seq)
        buf.putLong(timestampUs)
        buf.putShort(payload.size.toShort())
        buf.putInt(sessionId)
        buf.put(payload)
        return buf.array()
    }

    fun parse(data: ByteArray): Packet? {
        if (data.size < HEADER_SIZE) return null
        if (data[0] != 'D'.code.toByte() || data[1] != 'A'.code.toByte() ||
            data[2] != 'L'.code.toByte() || data[3] != '1'.code.toByte()) return null
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(4)
        val type = buf.get()
        val seq = buf.int
        val ts = buf.long
        val len = buf.short.toInt() and 0xFFFF
        val session = buf.int
        if (len < 0 || HEADER_SIZE + len > data.size) return null
        val payload = if (len == 0) ByteArray(0) else data.copyOfRange(HEADER_SIZE, HEADER_SIZE + len)
        return Packet(type, seq, ts, session, payload)
    }
}
