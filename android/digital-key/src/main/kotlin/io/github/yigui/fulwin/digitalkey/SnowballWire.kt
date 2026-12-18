package io.github.yigui.fulwin.digitalkey

/**
 * The vehicle-facing Snowball digital-key protocol.
 *
 * Reconstructed from the working third-party implementation com.inkedus.hajirui 1.0.25
 * (decompiled classes `y34` = state machine, `ou2` = command trigger, `qy2` = frame bodies,
 * `a44` = frame builder, `o81.q` = BER length). Everything here is pure framing and byte layout,
 * so it can be unit tested without the car.
 *
 * Frame on the FFEF write/notify pair:
 *
 *     5A | LEN_HI | LEN_LO | FLAGS | SEQ | BODY | CRC16-BE        (total = LEN + 5)
 *
 * Direction is carried by FLAGS, not by the body:
 *  - vehicle → watch: 0x10 command APDU, 0x08 encrypted block, 0x14 confirm, 0x04 ack, 0x00 status
 *  - watch → vehicle: 0x00 command answer, 0x18 encrypted answer
 *
 * Answer body (`y34.c:380-391`): `01 01 00 01 00 01 | BER-LEN | APDU-RESPONSE`.
 * The request body (`y34.c` via `o81.K`) is `01 01 01 | LEN | APDU` — note the differing
 * direction byte, which is why mirroring the request shape never worked.
 */
internal object SnowballWire {
    const val FLAGS_COMMAND = 0x10
    const val FLAGS_ENCRYPTED = 0x08
    const val FLAGS_REPLY = 0x00
    const val FLAGS_ENCRYPTED_REPLY = 0x18
    const val FLAGS_CONFIRM = 0x14
    const val FLAGS_ACK = 0x04

    /** `80FA` P2: 0x09 seals a block, 0x89 opens one (hajirui `l14.e` dispatch). */
    const val SEAL = "80FA00091400000000"
    const val OPEN = "80FA00891400000000"

    /** RKE action codes (`qy2.e`..`qy2.q`): unlock is func 2 state 1, lock func 2 state 0. */
    const val RKE_UNLOCK_FUNC = 2
    const val RKE_UNLOCK_STATE = 1
    const val RKE_LOCK_FUNC = 2
    const val RKE_LOCK_STATE = 0
    const val RKE_FIND_VEHICLE_FUNC = 1544
    const val RKE_FIND_VEHICLE_STATE = 3

    data class Rke(val func: Int, val state: Int)

    fun rke(action: KeyAction): Rke = when (action) {
        KeyAction.UNLOCK -> Rke(RKE_UNLOCK_FUNC, RKE_UNLOCK_STATE)
        KeyAction.LOCK -> Rke(RKE_LOCK_FUNC, RKE_LOCK_STATE)
        KeyAction.FIND_VEHICLE -> Rke(RKE_FIND_VEHICLE_FUNC, RKE_FIND_VEHICLE_STATE)
    }

    /** `a44.k` — the fixed "ready" frame sent right after the 8080 answer (hajirui `y34.c:407`). */
    val CONFIRM_BODY = byteArrayOf(0x03, 0x02, 0x00, 0x01, 0x00, 0x02, 0x01, 0x00)

    /** `qy2.T` device label convention (hajirui `a44.f`): `<Build.MODEL>蓝牙钥匙`. */
    fun deviceLabel(model: String): String = model + "蓝牙钥匙"


    /** The vehicle asks for the device block when its body is `02 06 01 01 | kind`. */
    fun isDeviceBlockRequest(body: ByteArray): Boolean =
        body.size >= 5 && body[0].u8() == 2 && body[1].u8() == 6 && body[2].u8() == 1 && body[3].u8() == 1

    /**
     * `qy2.T` — device info body: `02 06 00 01 00 04 | len | utf8(deviceInfo)`.
     * `qy2.S` — calibration body: `02 06 00 01 00 01 | 0x20 | 32-byte calibration`.
     */
    fun deviceInfoBody(deviceInfo: String): ByteArray? {
        val text = deviceInfo.toByteArray(Charsets.UTF_8)
        if (text.isEmpty() || text.size > 0xFF) return null
        return byteArrayOf(2, 6, 0, 1, 0, 4, text.size.toByte()) + text
    }

    private val calibrationPattern = Regex("[0-9a-fA-F]{64}")

    fun validCalibration(hex: String?): String? = hex?.takeIf { calibrationPattern.matches(it) }?.uppercase()

    fun calibrationBody(calibrationHex: String): ByteArray? {
        val raw = BleFrameCodec.bytes(validCalibration(calibrationHex) ?: return null)
        return byteArrayOf(2, 6, 0, 1, 0, 1, 32) + raw
    }

    /** True when [body] is a command frame carrying exactly one APDU (`o81.K`). */
    fun isApduCommand(body: ByteArray): Boolean =
        body.size >= 4 && body[0].u8() == 1 && body[1].u8() == 1 && body[2].u8() == 1

    /**
     * Extracts the APDU carried by a command body (`01 01 01 | LEN | APDU...`).
     *
     * The length header only selects the offset; the APDU always runs to the end of the body:
     * short form (`body[3]` < 0x80) starts at 4, `0x81` at 5 and `0x82` at 6 (smali
     * `y34.smali:1146-1182`, `o81.K`). Truncating to the declared length is wrong — the real
     * GET DATA frame's header is one byte longer than the APDU it carries in some builds.
     */
    fun apduOf(body: ByteArray): ByteArray? {
        if (!isApduCommand(body)) return null
        val offset = when (body[3].u8()) {
            0x81 -> 5
            0x82 -> 6
            else -> 4
        }
        if (offset >= body.size) return ByteArray(0)
        return body.copyOfRange(offset, body.size)
    }

    /**
     * vSeId recorded in the card's EF01 file (offset 78..110, uppercase hex).
     *
     * The terminal data of GET DATA carries this value in 9F1E, and the applet only accepts the
     * command when it matches the card it holds (the reference applet `l14.c` looks the card up by
     * exactly this field). Deriving it from the card keeps the source free of real identifiers and
     * still works for any card that gets installed later.
     */
    fun vSeIdOf(cardJson: String): String? = try {
        val text = cardJson.trim().let {
            if (it.startsWith("[")) it.removePrefix("[").substringBeforeLast("]") else it
        }
        val files = org.json.JSONObject(text).optJSONArray("files") ?: org.json.JSONArray()
        (0 until files.length())
            .mapNotNull { files.optJSONObject(it) }
            .firstOrNull { it.optString("sfi") == "01" || it.optString("fid").equals("EF01", true) }
            ?.optString("body")
            ?.takeIf { it.length >= 110 }
            ?.substring(78, 110)
            ?.uppercase()
    } catch (_: Throwable) {
        null
    }

    /** GET DATA with terminal data: 9F35 type, 9F1E IFD serial (= [vSeId]), 9F37 8-byte random. */
    fun getDataApdu(vSeId: String, random: ByteArray): String =
        "80CA0000279F3506000000000000" + "9F1E10" + vSeId.uppercase() + "9F3708" +
            BleFrameCodec.hex(random).uppercase()

    /** Body the vehicle accepts for an APDU answer: `01 01 00 01 00 01 | BER-LEN | RESPONSE`. */
    fun replyBody(apduResponse: ByteArray): ByteArray = BleFrameCodec.apduReplyBody(apduResponse)

    /**
     * Plaintext of the RKE command sealed before sending (`ou2.java:183`):
     * `02 04 7F 70 07 | 80 02 func | 81 01 state | 80 00 00 00`.
     */
    fun rkePlain(func: Int, state: Int): ByteArray = byteArrayOf(
        2, 4, 0x7F, 0x70, 7,
        0x80.toByte(), 2, ((func shr 8) and 0xFF).toByte(), (func and 0xFF).toByte(),
        0x81.toByte(), 1, (state and 0xFF).toByte(),
        0x80.toByte(), 0, 0, 0,
    )

    /**
     * Plaintext of the execute block (`y34.c:295`): the same header as [rkePlain] but tagged 03 and
     * followed by the four challenge bytes the vehicle just produced.
     */
    fun executePlain(func: Int, state: Int, challenge: ByteArray): ByteArray {
        require(challenge.size == 4) { "challenge must be 4 bytes, was ${challenge.size}" }
        return byteArrayOf(
            2, 3, 0x7F, 0x70, 7,
            0x80.toByte(), 2, ((func shr 8) and 0xFF).toByte(), (func and 0xFF).toByte(),
            0x81.toByte(), 1, (state and 0xFF).toByte(),
        ) + challenge
    }

    /**
     * Reads the challenge out of an opened block (`y34.c:277`): the block must start `02 04` and
     * carry the four challenge bytes at offset 7.
     */
    fun challengeOf(opened: ByteArray): ByteArray? {
        if (opened.size < 11) return null
        if (opened[0].u8() != 2 || opened[1].u8() != 4) return null
        return opened.copyOfRange(7, 11)
    }

    /** True when an opened block reports a successful execute (`y34.c:265`): `02 03 … 00`. */
    fun executedOk(opened: ByteArray): Boolean =
        opened.size >= 7 && opened[0].u8() == 2 && opened[1].u8() == 3 && opened[6].u8() == 0

    /** Strips the trailing `9000` status word, leaving the response body as hex. */
    fun stripSw(hex: String): String {
        val upper = hex.uppercase()
        return if (upper.endsWith("9000")) upper.dropLast(4) else upper
    }

    private fun Byte.u8(): Int = this.toInt() and 0xFF
}
