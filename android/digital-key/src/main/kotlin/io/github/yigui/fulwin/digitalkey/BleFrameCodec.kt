package io.github.yigui.fulwin.digitalkey

/**
 * Frame codec for the vehicle key channel (GATT FFEF).
 *
 * Wire format, verified against two real vehicle frames and against the working third-party
 * implementation (com.inkedus.hajirui, class `a44.c`):
 *
 *     5A | LEN_HI | LEN_LO | FLAGS | SEQ | BODY(LEN-2 B) | CRC16-BE(2B)
 *
 * Total frame length is `LEN + 5` and `LEN = BODY.size + 2`. CRC is CRC-16/CCITT-FALSE
 * (poly 0x1021, init 0xFFFF, no reflection) over every byte before the CRC itself.
 *
 * The 55-byte vehicle frame decodes as flags 0x10, seq 0x00, body
 * `01 01 01 2C | 80CA000027<39 TLV bytes>` — magic `01 01`, tag `01`, one-byte length 0x2C,
 * then a 44-byte APDU.
 *
 * The reply the vehicle accepts (hajirui `y34.c` line 380-391) uses flags 0x00 and body
 *
 *     `01 01 00 01 00 01 | BER-LEN | APDU-RESPONSE`
 *
 * where BER-LEN is `q(n)`: one byte below 0x80, `81 n` up to 0xFF, `82 hi lo` beyond.
 *
 * Legacy helpers ([build], [payload], [parse]) treat the same bytes as
 * `LEN(1B) | TYPE SEQ COUNT | { KIND ID LEN DATA }*`. They agree for every frame seen so far
 * (LEN_HI is always 0, and body[0] doubles as the entry count), and stay for the golden tests.
 */
internal object BleFrameCodec {
    const val MAGIC0 = 0x5A
    const val MAGIC1 = 0x00

    class Entry(val kind: Int, val id: Int, val data: ByteArray) {
        val hex: String get() = data.joinToString("") { "%02x".format(it) }
    }

    class Parsed(val type: Int, val seq: Int, val entries: List<Entry>, val containerOk: Boolean) {
        val apdus: List<Entry> get() = entries.filter { it.kind == 1 && it.data.isNotEmpty() }
    }

    /** A vehicle frame under the exact wire layout: [flags] is byte 3, [body] starts at byte 5. */
    class Peer(val flags: Int, val seq: Int, val body: ByteArray) {
        val hex: String get() = body.joinToString("") { "%02x".format(it) }
    }

    fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it) }

    fun bytes(hex: String): ByteArray = ByteArray(hex.length / 2) { ((hex[it * 2].digitToInt(16) shl 4) or hex[it * 2 + 1].digitToInt(16)).toByte() }

    /** BER length prefix identical to hajirui `o81.q`: <0x80 one byte, else 0x81/0x82 + big-endian. */
    fun berLen(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n <= 0xFF -> byteArrayOf(0x81.toByte(), n.toByte())
        n <= 0xFFFF -> byteArrayOf(0x82.toByte(), ((n shr 8) and 0xFF).toByte(), (n and 0xFF).toByte())
        else -> throw IllegalArgumentException("length too large: $n")
    }

    /** Body of the reply the vehicle accepts for a command APDU (hajirui `y34.c:380-391`). */
    fun apduReplyBody(apduResponse: ByteArray): ByteArray {
        val prefix = byteArrayOf(1, 1, 0, 1, 0, 1)
        val len = berLen(apduResponse.size)
        val out = ByteArray(prefix.size + len.size + apduResponse.size)
        System.arraycopy(prefix, 0, out, 0, prefix.size)
        System.arraycopy(len, 0, out, prefix.size, len.size)
        System.arraycopy(apduResponse, 0, out, prefix.size + len.size, apduResponse.size)
        return out
    }

    /** Builds a frame in the exact wire layout (hajirui `a44.c`). */
    fun buildPeer(flags: Int, body: ByteArray): ByteArray {
        require(body.size <= 0xFFFD) { "body too long: ${body.size}" }
        val len = body.size + 2
        val out = ByteArray(body.size + 7)
        out[0] = MAGIC0.toByte()
        out[1] = ((len shr 8) and 0xFF).toByte()
        out[2] = (len and 0xFF).toByte()
        out[3] = flags.toByte()
        out[4] = 0
        System.arraycopy(body, 0, out, 5, body.size)
        val crc = crc16(out, 0, out.size - 2)
        out[out.size - 2] = ((crc shr 8) and 0xFF).toByte()
        out[out.size - 1] = (crc and 0xFF).toByte()
        return out
    }

    /** Strict parse in the exact wire layout; rejects magic, length and CRC mismatches. */
    fun parsePeer(frame: ByteArray, error: ((String) -> Unit)? = null): Peer? {
        if (frame.size < 7) { error?.invoke("short ${frame.size}"); return null }
        if ((frame[0].toInt() and 0xFF) != MAGIC0) { error?.invoke("bad magic ${hex(frame.copyOfRange(0, 3))}"); return null }
        val len = ((frame[1].toInt() and 0xFF) shl 8) or (frame[2].toInt() and 0xFF)
        if (len < 2) { error?.invoke("len field=$len"); return null }
        if (frame.size != len + 5) { error?.invoke("len field=$len total=${frame.size}"); return null }
        val want = ((frame[frame.size - 2].toInt() and 0xFF) shl 8) or (frame[frame.size - 1].toInt() and 0xFF)
        val got = crc16(frame, 0, frame.size - 2)
        if (want != got) { error?.invoke("crc want=%04x got=%04x".format(want, got)); return null }
        return Peer(frame[3].toInt() and 0xFF, frame[4].toInt() and 0xFF, frame.copyOfRange(5, frame.size - 2))
    }

    fun crc16(data: ByteArray, offset: Int = 0, length: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in offset until offset + length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x1021) and 0xFFFF else (crc shl 1) and 0xFFFF
            }
        }
        return crc and 0xFFFF
    }

    fun build(payload: ByteArray): ByteArray {
        require(payload.size <= 0xFF) { "payload too long: ${payload.size}" }
        val out = ByteArray(payload.size + 5)
        out[0] = MAGIC0.toByte()
        out[1] = MAGIC1.toByte()
        out[2] = payload.size.toByte()
        System.arraycopy(payload, 0, out, 3, payload.size)
        val crc = crc16(out, 0, out.size - 2)
        out[out.size - 2] = ((crc shr 8) and 0xFF).toByte()
        out[out.size - 1] = (crc and 0xFF).toByte()
        return out
    }

    fun payload(type: Int, seq: Int, entries: List<Entry>): ByteArray {
        var size = 3
        for (e in entries) size += 3 + e.data.size
        val out = ByteArray(size)
        out[0] = type.toByte()
        out[1] = seq.toByte()
        out[2] = entries.size.toByte()
        var p = 3
        for (e in entries) {
            out[p++] = e.kind.toByte()
            out[p++] = e.id.toByte()
            require(e.data.size <= 0xFF) { "entry too long" }
            out[p++] = e.data.size.toByte()
            System.arraycopy(e.data, 0, out, p, e.data.size)
            p += e.data.size
        }
        return out
    }

    /**
     * Validates magic, length byte and CRC of the whole frame, then decodes the container.
     *
     * The `TYPE SEQ COUNT { KIND ID LEN DATA }*` shape is proven by the 55-byte vehicle frame, which
     * is the one carrying an APDU. The 17-byte frame does not fit it (its last element runs short),
     * so an unrecognised container yields [Parsed.containerOk] false and no entries instead of
     * failing the whole frame — the caller only ever acts on type-1 entries.
     */
    fun parse(frame: ByteArray, error: ((String) -> Unit)? = null): Parsed? {
        if (frame.size < 5) { error?.invoke("short ${frame.size}"); return null }
        if ((frame[0].toInt() and 0xFF) != MAGIC0 || (frame[1].toInt() and 0xFF) != MAGIC1) {
            error?.invoke("bad magic ${frame[0]} ${frame[1]}"); return null
        }
        val len = frame[2].toInt() and 0xFF
        if (frame.size != len + 5) { error?.invoke("len field=$len total=${frame.size}"); return null }
        val want = ((frame[frame.size - 2].toInt() and 0xFF) shl 8) or (frame[frame.size - 1].toInt() and 0xFF)
        val got = crc16(frame, 0, frame.size - 2)
        if (want != got) { error?.invoke("crc want=%04x got=%04x".format(want, got)); return null }
        val payload = frame.copyOfRange(3, 3 + len)
        if (payload.size < 3) { error?.invoke("payload short ${payload.size}"); return null }
        val type = payload[0].toInt() and 0xFF
        val seq = payload[1].toInt() and 0xFF
        val count = payload[2].toInt() and 0xFF
        val entries = ArrayList<Entry>(count)
        var p = 3
        var ok = true
        repeat(count) {
            if (!ok) return@repeat
            if (p + 3 > payload.size) { error?.invoke("entry header overrun at $p"); ok = false; return@repeat }
            val kind = payload[p].toInt() and 0xFF
            val id = payload[p + 1].toInt() and 0xFF
            val elen = payload[p + 2].toInt() and 0xFF
            p += 3
            if (p + elen > payload.size) { error?.invoke("entry data overrun kind=$kind len=$elen"); ok = false; return@repeat }
            entries.add(Entry(kind, id, payload.copyOfRange(p, p + elen)))
            p += elen
        }
        if (ok && p != payload.size) { error?.invoke("trailing ${payload.size - p} bytes"); ok = false }
        return Parsed(type, seq, if (ok) entries else emptyList(), ok)
    }
}
