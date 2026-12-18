package io.github.yigui.fulwin.digitalkey

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID

private fun uuid16(hex: String): UUID = UUID.fromString("0000$hex-0000-1000-8000-00805f9b34fb")
val SERVICE_CLASSIC_FFF0 = uuid16("fff0")
val CHAR_WRITE_FFF1 = uuid16("fff1")
val CHAR_NOTIFY_FFF2 = uuid16("fff2")
val CHAR_OBSERVE_FFE1 = uuid16("ffe1")

/** Observed wire fields. The declared length can differ from this fragment's payload size. */
data class ClassicBleFrame(val messageId: UByte, val controlByte: UByte, val declaredLength: UShort,
                           val sequence: UShort, val payload: ByteArray) {
    override fun toString() = "ClassicBleFrame(id=$messageId, control=$controlByte, length=$declaredLength, serial=$sequence)"
}

object ClassicBleProtocol {
    const val HEADER_SIZE = 6
    fun encode(frame: ClassicBleFrame): ByteArray = ByteBuffer.allocate(HEADER_SIZE + frame.payload.size)
        .put(frame.messageId.toByte()).put(frame.controlByte.toByte()).putShort(frame.declaredLength.toShort())
        .putShort(frame.sequence.toShort()).put(frame.payload).array()

    fun decode(packet: ByteArray): ClassicBleFrame {
        require(packet.size >= HEADER_SIZE)
        val bytes = ByteBuffer.wrap(packet)
        return ClassicBleFrame(bytes.get().toUByte(), bytes.get().toUByte(), bytes.short.toUShort(),
            bytes.short.toUShort(), packet.copyOfRange(HEADER_SIZE, packet.size))
    }

    fun decodeWholeMessage(packet: ByteArray) = decode(packet).also {
        require(it.declaredLength.toInt() == it.payload.size)
    }

    fun fragment(messageId: UByte, sequence: UShort, payload: ByteArray, mtu: Int): List<ClassicBleFrame> {
        require(mtu > 9 && payload.size <= Short.MAX_VALUE)
        val capacity = mtu - 9
        val count = if (payload.isEmpty()) 1 else (payload.size - 1) / capacity + 1
        require(count <= 15)
        return List(count) { index ->
            val offset = index * capacity
            val body = payload.copyOfRange(offset, minOf(payload.size, offset + capacity))
            val marker = when {
                count == 1 -> 0xa1
                index == 0 -> 0xf0 + count
                else -> count - index
            }
            ClassicBleFrame(messageId, marker.toUByte(), (if (index == 0) payload.size else body.size).toUShort(), sequence, body)
        }
    }
}

class ClassicBleResponse internal constructor(
    val messageId: UByte, val sequence: UShort, val firstControl: UByte, val declaredLength: UShort,
    val prefixes: List<ByteArray>, val content: ByteArray
) {
    fun normalizedBody() = prefixes.first() + content
}

/** One receiver per connection. Each incoming fragment repeats the response prefix. */
class ClassicBleFrameReassembler(
    private val maxStreams: Int = 4, private val maxFragments: Int = 15,
    private val maxBufferedBytes: Int = 32768, private val maxPacketBytes: Int = 3000
) {
    init { require(maxStreams > 0 && maxFragments in 1..15 && maxBufferedBytes > 0 && maxPacketBytes >= 12) }
    private class Stream(val first: ClassicBleFrame, var next: Int) {
        val prefixes = mutableListOf<ByteArray>()
        val content = ByteArrayOutputStream()
        var wireBytes = 0
    }
    private val streams = mutableMapOf<UShort, Stream>()

    fun reset() = streams.clear()
    fun discard(sequence: UShort) { streams.remove(sequence) }

    fun observe(packet: ByteArray): ClassicBleResponse? {
        require(packet.size in 12..maxPacketBytes && packet.size <= maxBufferedBytes - streams.values.sumOf { it.wireBytes })
        val frame = ClassicBleProtocol.decode(packet)
        val marker = frame.controlByte.toInt()
        val prefix = frame.payload.copyOf(6)
        val existing = streams[frame.sequence]
        val stream = when (marker) {
            0xa1 -> {
                require(existing == null && frame.payload.size == frame.declaredLength.toInt())
                Stream(frame, 0)
            }
            in 0xf2..0xff -> {
                require(existing == null && streams.size < maxStreams && marker - 0xf0 <= maxFragments)
                Stream(frame, marker - 0xf0 - 1).also { streams[frame.sequence] = it }
            }
            in 1..14 -> {
                require(existing != null && marker == existing.next && frame.messageId == existing.first.messageId)
                require((0..2).all { prefix[it] == existing.prefixes.first()[it] })
                existing.next--
                existing
            }
            else -> throw IllegalArgumentException("Invalid response marker")
        }
        stream.prefixes.add(prefix)
        stream.wireBytes += packet.size
        stream.content.write(frame.payload, 6, frame.payload.size - 6)
        if (marker != 1 && marker != 0xa1) return null
        streams.remove(frame.sequence)
        return ClassicBleResponse(frame.messageId, frame.sequence, stream.first.controlByte,
            stream.first.declaredLength, stream.prefixes.toList(), stream.content.toByteArray())
    }
}
