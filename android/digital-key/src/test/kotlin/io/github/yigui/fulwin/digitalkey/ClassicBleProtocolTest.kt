package io.github.yigui.fulwin.digitalkey

import org.junit.Assert.*
import org.junit.Test

internal fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

class ClassicBleProtocolTest {
    @Test fun observedHeaderPreservesDeclaredLengthAndUnsignedFields() {
        val wire = hex("92e0c001fedc0102")
        val f = ClassicBleProtocol.decode(wire)
        assertEquals(0x92u.toUByte(), f.messageId)
        assertEquals(0xfedcu.toUShort(), f.sequence)
        assertEquals(0xc001u.toUShort(), f.declaredLength)
        assertArrayEquals(wire, ClassicBleProtocol.encode(f))
        assertThrows(IllegalArgumentException::class.java) { ClassicBleProtocol.decodeWholeMessage(wire) }
        assertThrows(IllegalArgumentException::class.java) { ClassicBleProtocol.decode(ByteArray(5)) }
    }

    @Test fun requestBoundaries() {
        fun parts(n: Int) = ClassicBleProtocol.fragment(0x40u, 0xabcdu, ByteArray(n), 23)
        assertArrayEquals(hex("40a10000abcd"), ClassicBleProtocol.encode(parts(0).single()))
        assertEquals(listOf(0xf3, 2, 1), parts(29).map { it.controlByte.toInt() })
        assertEquals(listOf(29, 14, 1), parts(29).map { it.declaredLength.toInt() })
        assertEquals(15, parts(210).size)
        assertThrows(IllegalArgumentException::class.java) { parts(211) }
    }

    @Test fun responseKeepsFirstPrefixAndConcatenatesOnlyContent() {
        val receiver = ClassicBleFrameReassembler()
        val start = hex("90f300201234abcd56000000aa")
        val middle = hex("900200071234abcd56010000bb")
        val end = hex("900100071234abcd56020001cc")
        assertNull(receiver.observe(start))
        for (invalid in listOf(start, end, middle.copyOf().apply { this[8]++ })) {
            assertThrows(IllegalArgumentException::class.java) { receiver.observe(invalid) }
        }
        assertNull(receiver.observe(middle))
        val response = receiver.observe(end)!!
        assertArrayEquals(hex("abcd56000000aabbcc"), response.normalizedBody())
        assertEquals(3, response.prefixes.size)
        assertThrows(IllegalArgumentException::class.java) { receiver.observe(end) }
        assertNull(receiver.observe(start))
        receiver.reset()
        assertThrows(IllegalArgumentException::class.java) { receiver.observe(middle) }
    }

    @Test fun checksWholeResponsesAndLimits() {
        val receiver = ClassicBleFrameReassembler(maxStreams = 1, maxBufferedBytes = 24)
        val whole = hex("90a100061234000001000000")
        assertArrayEquals(hex("000001000000"), receiver.observe(whole)!!.normalizedBody())
        assertThrows(IllegalArgumentException::class.java) { receiver.observe(whole.copyOf(11)) }
        assertThrows(IllegalArgumentException::class.java) { receiver.observe(whole.copyOf().apply { this[3]++ }) }
        val start = whole.copyOf().apply { this[1] = 0xf2.toByte() }
        assertNull(receiver.observe(start))
        assertThrows(IllegalArgumentException::class.java) { receiver.observe(start.copyOf().apply { this[4]++ }) }
        assertThrows(IllegalArgumentException::class.java) { receiver.observe(whole.copyOf(13)) }
    }

    @Test fun cmacRfc4493() {
        val key = hex("2b7e151628aed2a6abf7158809cf4f3c")
        val msg = hex("6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e5130c81c46a35ce411")
        for ((size, tag) in listOf(0 to "bb1d6929e95937287fa37d129b756746", 16 to "070a16b46b4d4144f79bdd9dd04a287c",
            40 to "dfa66747de9ae63030ca32611497c827")) {
            assertArrayEquals(hex(tag), ClassicBleCrypto.cmac(key, msg.copyOf(size)))
        }
    }
}
