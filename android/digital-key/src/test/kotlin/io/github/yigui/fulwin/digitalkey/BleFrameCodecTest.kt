package io.github.yigui.fulwin.digitalkey

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the **legacy** frame codec ([BleFrameCodec.build], [BleFrameCodec.parse],
 * [BleFrameCodec.payload]).
 *
 * The production relay path no longer uses those helpers: it speaks the exact wire layout through
 * [BleFrameCodec.buildPeer] / [BleFrameCodec.parsePeer] (see [SnowballWireTest]). The golden vectors
 * below are kept because they pin the legacy `LEN(1B) | TYPE SEQ COUNT { KIND ID LEN DATA }` view of
 * the same bytes and document why it never replaced the production codec.
 *
 * The captured frames have the same wire layout as the frames the 2025 Chery Fengyun A9L emitted
 * over GATT FFEF (see docs/digital-key.md, "车端帧样本"), plus the reply template the bundled applet
 * produces. Card identifiers (5A / 9F3B / 9F1E) and the validity window are replaced with synthetic
 * values so no real key material lives in the repository; only the framing, the CRC and the
 * container layout are under test.
 */
class BleFrameCodecTest {

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun bytesToHex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private val frame1 =
        "5a003210000101012c80ca0000279f35060000000000009f1e100badc0deaabbccdd1122334455667788" +
            "9f370801020304050607089310"
    private val frame2 = "5a000c140003020201010303040306ed3b"

    /** 150-byte applet answer template; the 9F3E element is freshly randomised per exchange. */
    private val appletReplySample =
        "7781915A0812100000AABBCCDD9F3B100BADC0DE11302026AABBCCDD112233449F3E080A0B0C0D0E0F101104323032363132" +
        "30393136313532325A32303939313233313135353930305A5F00A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5" +
        "A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A59000"

    @Test
    fun bothCapturedFramesVerifyAgainstCrc() {
        for (f in listOf(frame1, frame2)) {
            val raw = hex(f)
            val parsed = BleFrameCodec.parse(raw) { }
            assertNotNull("frame rejected: $f", parsed)
            // CRC over everything but the trailer must equal the trailer, big-endian.
            val crc = BleFrameCodec.crc16(raw, 0, raw.size - 2)
            val trailer = ((raw[raw.size - 2].toInt() and 0xFF) shl 8) or (raw[raw.size - 1].toInt() and 0xFF)
            assertEquals(crc, trailer)
            // Rebuilding the same payload must reproduce the frame byte for byte.
            val rebuilt = BleFrameCodec.build(raw.copyOfRange(3, raw.size - 2))
            assertEquals(f, bytesToHex(rebuilt))
        }
    }

    @Test
    fun firstFrameIsOneApduEntry() {
        val parsed = BleFrameCodec.parse(hex(frame1))!!
        assertEquals(0x10, parsed.type)
        assertEquals(0x00, parsed.seq)
        assertEquals(1, parsed.entries.size)
        val apdu = parsed.apdus.single()
        assertEquals(1, apdu.kind)
        assertEquals(1, apdu.id)
        assertEquals(44, apdu.data.size)
        // 80CA0000 27 = "GET DATA, 39 bytes of terminal data follow".
        assertEquals("80ca000027", apdu.hex.substring(0, 10))
        // 9F35 = terminal type, 9F1E = IFD serial (= the vehicle's virtual SE id), 9F37 = unpredictable number.
        assertEquals("9f3506000000000000", apdu.hex.substring(10, 28))
        assertEquals("9f1e100badc0deaabbccdd1122334455667788", apdu.hex.substring(28, 66))
        assertEquals("9f37080102030405060708", apdu.hex.substring(66, 88))
    }

    @Test
    fun secondFrameDoesNotFitTheApduContainer() {
        // The 17-byte frame has a valid CRC but its last element runs short, so it carries no APDU
        // for us to answer. Documented as an open question in docs/digital-key.md.
        val parsed = BleFrameCodec.parse(hex(frame2)) { }
        assertNotNull(parsed)
        assertEquals(0x14, parsed!!.type)
        assertTrue(!parsed.containerOk)
        assertTrue(parsed.apdus.isEmpty())
    }

    @Test
    fun appletReplyIsAWellFormedDataTemplate() {
        val reply = hex(appletReplySample)
        assertEquals(150, reply.size)
        assertEquals(0x77, reply[0].toInt() and 0xFF)
        // ends with the ISO 7816 success status word
        assertEquals("9000", appletReplySample.takeLast(4))
    }

    @Test
    fun mirrorResponseReparsesWithAppletAnswer() {
        val reply = hex(appletReplySample)
        // The real reply the vehicle accepts: `01 01 00 01 00 01 | BER-LEN | answer` (y34.c:380-391).
        // This is the production path; the legacy build/parse helpers cannot express it.
        val frame = BleFrameCodec.buildPeer(SnowballWire.FLAGS_REPLY, SnowballWire.replyBody(reply))
        val back = BleFrameCodec.parsePeer(frame) { throw AssertionError("rejected: $it") }!!
        assertEquals(0x00, back.flags)
        assertEquals(reply.size, back.body.size - 8)
        assertEquals(appletReplySample.lowercase(), bytesToHex(back.body.copyOfRange(8, back.body.size)))
        // A 150-byte answer becomes a 165-byte frame (same as the golden vector in SnowballWireTest),
        // which still fits a single ATT write at MTU 247 (max 244 bytes).
        assertEquals(6 + 2 + reply.size + 7, frame.size)
        assertEquals(165, frame.size)
        assertTrue(frame.size <= 244)
    }
}
