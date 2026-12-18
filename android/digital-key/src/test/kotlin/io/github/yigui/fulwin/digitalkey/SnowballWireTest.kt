package io.github.yigui.fulwin.digitalkey

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Golden vectors for the vehicle-facing Snowball protocol.
 *
 * Every expected byte string here comes either from a real vehicle frame captured on the A9L or
 * from the working third-party implementation (com.inkedus.hajirui 1.0.25, classes `a44.c`,
 * `ou2.java`, `qy2.java`, `y34.c`). They pin the wire layout down so a refactor cannot silently
 * change what the car sees.
 */
class SnowballWireTest {

    /**
     * 55-byte command frame in the exact layout the A9L emitted for GET DATA, with the card/vehicle
     * identifiers replaced by synthetic values so no real key material lives in the repository.
     */
    private val vehicleGetData =
        "5a003210000101012c80ca0000279f35060000000000009f1e100badc0deaabbccdd1122334455667788" +
            "9f370801020304050607089310"

    /** 17-byte follow-up the car sends when it did not accept the answer. */
    private val vehicleConfirm = "5a000c140003020201010303040306ed3b"

    @Test
    fun `parses the captured command frame into flags, seq and body`() {
        val frame = BleFrameCodec.bytes(vehicleGetData)
        val peer = BleFrameCodec.parsePeer(frame)
        assertNotNull(peer)
        assertEquals(0x10, peer!!.flags)
        assertEquals(0x00, peer.seq)
        assertEquals(48, peer.body.size)
        assertEquals("01 01 01 2c", peer.body.copyOfRange(0, 4).joinToString(" ") { "%02x".format(it) })

        val apdu = SnowballWire.apduOf(peer.body)
        assertNotNull(apdu)
        assertEquals(44, apdu!!.size)
        assertEquals(
            "80ca0000279f35060000000000009f1e100badc0deaabbccdd11223344556677889f37080102030405060708",
            BleFrameCodec.hex(apdu),
        )
    }

    @Test
    fun `rebuilds the captured frame byte for byte`() {
        val peer = BleFrameCodec.parsePeer(BleFrameCodec.bytes(vehicleGetData))!!
        val rebuilt = BleFrameCodec.buildPeer(peer.flags, peer.body)
        assertEquals(vehicleGetData, BleFrameCodec.hex(rebuilt))
    }

    /**
     * smali `y34.smali:1146-1182` (`o81.K`): the length header only chooses the APDU offset —
     * 4 for the short form, 5 for `0x81`, 6 for `0x82` — and the APDU then runs to the body end.
     * The declared length is *not* a copy bound.
     */
    @Test
    fun `apdu length header only selects the offset and the apdu runs to the body end`() {
        // Short form: `01 01 01 <len> <apdu>`, offset 4.
        assertEquals(
            "80ca0000",
            BleFrameCodec.hex(SnowballWire.apduOf(BleFrameCodec.bytes("0101010480ca0000"))!!),
        )
        // 0x81 long form: offset 5. The declared length (0x03) must not truncate the 4-byte APDU.
        assertEquals(
            "80ca00001234",
            BleFrameCodec.hex(SnowballWire.apduOf(BleFrameCodec.bytes("010101810380ca00001234"))!!),
        )
        // 0x82 long form: offset 6, declared length 0x0003 again ignored as a copy bound.
        assertEquals(
            "80ca000012345678",
            BleFrameCodec.hex(SnowballWire.apduOf(BleFrameCodec.bytes("01010182000380ca000012345678"))!!),
        )
        // Body too short for the selected header: no APDU bytes, but not an unparsed command.
        assertArrayEquals(ByteArray(0), SnowballWire.apduOf(BleFrameCodec.bytes("01010181")))
        // Containers that are not command bodies still yield null.
        assertNull(SnowballWire.apduOf(BleFrameCodec.bytes("03020201010303040306")))
    }

    @Test
    fun `parses the 17-byte confirm frame`() {
        val peer = BleFrameCodec.parsePeer(BleFrameCodec.bytes(vehicleConfirm))
        assertNotNull(peer)
        assertEquals(0x14, peer!!.flags)
        assertEquals("03020201010303040306", BleFrameCodec.hex(peer.body))
        assertNull(SnowballWire.apduOf(peer.body))
    }

    @Test
    fun `rejects a frame whose crc or length field is wrong`() {
        val frame = BleFrameCodec.bytes(vehicleGetData)
        val flipped = frame.copyOf()
        flipped[flipped.size - 1] = (flipped[flipped.size - 1].toInt() xor 0xFF).toByte()
        assertNull(BleFrameCodec.parsePeer(flipped))
        assertNull(BleFrameCodec.parsePeer(frame.copyOf(frame.size - 1)))
    }

    @Test
    fun `answer for the captured get-data command is the 165-byte frame the car expects`() {
        // Synthetic 150-byte applet answer with the A9L's GET DATA response layout. Card/vehicle
        // identifiers are synthetic (same length), so no real key material is in the repository.
        val response = BleFrameCodec.bytes(
            "7781915A0812100000AABBCCDD9F3B100BADC0DE11302026AABBCCDD112233449F3E080A0B0C0D0E0F101104323032363132" +
                "30393136313532325A32303939313233313135353930305A5F00A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5" +
                "A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A5A59000",
        )
        assertEquals(150, response.size)
        val frame = BleFrameCodec.buildPeer(SnowballWire.FLAGS_REPLY, SnowballWire.replyBody(response))
        assertEquals(165, frame.size)
        assertEquals("5a00a0", BleFrameCodec.hex(frame.copyOfRange(0, 3)))
        assertEquals("00000101000100018196", BleFrameCodec.hex(frame.copyOfRange(3, 13)))
        // CRC-16/CCITT-FALSE over the 163 preceding bytes, cross-checked with Python's
        // binascii.crc_hqx(0xFFFF); the pre-desensitisation vector had 0xd465.
        assertEquals("3e78", BleFrameCodec.hex(frame.copyOfRange(163, 165)))
        // Round trip: the car's own parser accepts it.
        assertEquals(158, BleFrameCodec.parsePeer(frame)!!.body.size)
    }

    @Test
    fun `answer body is the direction-marked container with a ber length`() {
        // hajirui y34.c:380-391: `01 01 00 01 00 01 | q(len) | response`.
        val response = ByteArray(150) { 0x5A }
        val body = SnowballWire.replyBody(response)
        assertEquals(158, body.size)
        assertEquals("010100010001", BleFrameCodec.hex(body.copyOfRange(0, 6)))
        // q(150) = 81 96
        assertEquals("8196", BleFrameCodec.hex(body.copyOfRange(6, 8)))
        assertArrayEquals(response, body.copyOfRange(8, 158))

        // A short answer keeps the one-byte length form.
        val short = SnowballWire.replyBody(byteArrayOf(0x6F, 0x1A, 0x90.toByte(), 0x00))
        assertEquals("010100010001046f1a9000", BleFrameCodec.hex(short))
    }

    @Test
    fun `ber length matches the reference encoder`() {
        assertEquals("00", BleFrameCodec.hex(BleFrameCodec.berLen(0)))
        assertEquals("7f", BleFrameCodec.hex(BleFrameCodec.berLen(0x7F)))
        assertEquals("8180", BleFrameCodec.hex(BleFrameCodec.berLen(0x80)))
        assertEquals("81ff", BleFrameCodec.hex(BleFrameCodec.berLen(0xFF)))
        assertEquals("820100", BleFrameCodec.hex(BleFrameCodec.berLen(0x100)))
        assertEquals("82ffff", BleFrameCodec.hex(BleFrameCodec.berLen(0xFFFF)))
    }

    @Test
    fun `unlock command plaintext matches the reference layout`() {
        // qy2.f = func 2 state 1 (`解锁`), ou2.java:183.
        assertEquals(
            "02047f70078002000281010180000000",
            BleFrameCodec.hex(SnowballWire.rkePlain(SnowballWire.RKE_UNLOCK_FUNC, SnowballWire.RKE_UNLOCK_STATE)),
        )
        // qy2.e = func 2 state 0 (`上锁`).
        assertEquals(
            "02047f70078002000281010080000000",
            BleFrameCodec.hex(SnowballWire.rkePlain(SnowballWire.RKE_LOCK_FUNC, SnowballWire.RKE_LOCK_STATE)),
        )
        // 寻车: func 1544 (0x0608) state 3 — proves the big-endian func split.
        assertEquals(
            "02047f70078002060881010380000000",
            BleFrameCodec.hex(SnowballWire.rkePlain(1544, 3)),
        )
    }

    @Test
    fun `execute plaintext appends the challenge`() {
        val challenge = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val plain = SnowballWire.executePlain(SnowballWire.RKE_UNLOCK_FUNC, SnowballWire.RKE_UNLOCK_STATE, challenge)
        assertEquals(16, plain.size)
        assertEquals("02037f70078002000281010111223344", BleFrameCodec.hex(plain))
    }

    @Test
    fun `challenge and result decode follow the reference offsets`() {
        // The opened challenge block starts 02 04 and carries four bytes at offset 7.
        val opened = BleFrameCodec.bytes("0204000000000011223344aabbccdd")
        assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33, 0x44), SnowballWire.challengeOf(opened))
        assertNull(SnowballWire.challengeOf(BleFrameCodec.bytes("02030000000001")))
        assertTrue(SnowballWire.executedOk(BleFrameCodec.bytes("02030000000000")))
        assertTrue(!SnowballWire.executedOk(BleFrameCodec.bytes("02030000000001")))
    }

    @Test
    fun `device block bodies match the reference builders`() {
        // qy2.T: `02 06 00 01 00 04 | len | utf8`.
        assertEquals(
            "02060001000403616263",
            BleFrameCodec.hex(SnowballWire.deviceInfoBody("abc")!!),
        )
        // qy2.S: `02 06 00 01 00 01 | 20 | 32-byte calibration`.
        val calibration = "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
        val body = SnowballWire.calibrationBody(calibration)!!
        assertEquals(39, body.size)
        assertEquals("02060001000120", BleFrameCodec.hex(body.copyOfRange(0, 7)))
        assertEquals(calibration, BleFrameCodec.hex(body.copyOfRange(7, 39)))
        val frame = BleFrameCodec.buildPeer(SnowballWire.FLAGS_REPLY, body)
        assertEquals(46, frame.size)
        val parsed = requireNotNull(BleFrameCodec.parsePeer(frame))
        assertEquals(0, parsed.flags)
        assertArrayEquals(body, parsed.body)
        for (invalid in listOf("", calibration.drop(1), calibration + "0", "zz".repeat(32))) {
            assertNull(SnowballWire.calibrationBody(invalid))
        }
    }

    @Test
    fun `device block request detection`() {
        assertTrue(SnowballWire.isDeviceBlockRequest(BleFrameCodec.bytes("0206010104")))
        assertTrue(SnowballWire.isDeviceBlockRequest(BleFrameCodec.bytes("0206010101")))
        assertTrue(!SnowballWire.isDeviceBlockRequest(BleFrameCodec.bytes("0101012c")))
    }
}
