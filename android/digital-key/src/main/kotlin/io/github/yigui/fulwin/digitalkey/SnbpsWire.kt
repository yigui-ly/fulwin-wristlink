package io.github.yigui.fulwin.digitalkey

import java.math.BigInteger
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/**
 * SNBPS 云端开卡协议里可以完全离线验证的部分：请求签名串、forward 信封、
 * 最小 DER/PKCS#10、会话密钥派生和 AES-CMAC。
 *
 * 每条拼接规则均由单元测试固定顺序和引号格式；Android 运行时只负责取数，
 * 不再参与这里的字符串拼装。
 */
internal object SnbpsWire {
    /** 参与 `x-snbps-sign` 的头，顺序固定，缺值按空串（官方 r24.java:5）。 */
    val SIGN_HEADERS = listOf(
        "x-snbps-account-id", "x-snbps-app-id", "x-snbps-app-ver", "x-snbps-auth-token",
        "x-snbps-brand", "x-snbps-device-id", "x-snbps-lang", "x-snbps-module",
        "x-snbps-rom-ver", "x-snbps-sdk-ver", "x-snbps-sign-policy", "x-snbps-vendor",
        "x-snbps-wallet-ver",
    )

    private const val ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private const val HEX = "0123456789abcdef"
    private val random = SecureRandom()

    /** 每次请求都换的 32 位序列号（官方 r24.a()）。 */
    fun serialNumber(): String = buildString(32) { repeat(32) { append(ALNUM[random.nextInt(ALNUM.length)]) } }

    /** `x-snbps-timestamp`：与官方一致的 `yyyy-MM-dd'T'HH:mm:ss.SSSZ`，时区取本机。 */
    fun timestamp(now: Date = Date()): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(now)

    /**
     * `x-snbps-sign` 的原文：`ts &` 13 个固定头 `k=v&` 业务 body `& sdkSecret`。
     * forward 请求传的是**未包装**的业务 body（外层信封不参与签名）。
     */
    fun signCanonical(timestamp: String, headers: Map<String, String>, businessBody: String,
                      sdkSecret: String): String = buildString {
        append(timestamp).append('&')
        for (name in SIGN_HEADERS) append(name).append('=').append(headers[name].orEmpty()).append('&')
        append(businessBody).append('&').append(sdkSecret)
    }

    /** `x-snbps-sign = lowerhex(sha256(canonical))`。 */
    fun headerSign(timestamp: String, headers: Map<String, String>, businessBody: String,
                   sdkSecret: String): String =
        hex(sha256(signCanonical(timestamp, headers, businessBody, sdkSecret).toByteArray(Charsets.UTF_8)))

    /**
     * 业务体 `sign` 的规范串：字段名升序，字符串带双引号、数字/布尔裸值、对象/数组紧凑 JSON，
     * 用 `&` 连接（与 Python `canonical_kv`、官方 kotlinx `toString` 一致）。
     */
    fun canonicalFields(fields: Map<String, Any?>): String =
        fields.keys.sorted().joinToString("&") { name -> "$name=${fieldValue(fields[name])}" }

    /**
     * `/key/biz/key/apply` 的 `sign`：规范串尾部追加 `&secretKey=<sdkSecret>` 后再
     * base64(sha256(...))。参与签名的字段不含 `seriesNo`/`sign` 自身。
     */
    fun bodySign(fields: Map<String, Any?>, sdkSecret: String): Pair<String, String> {
        val canonical = canonicalFields(fields) + "&secretKey=" + sdkSecret
        return Base64.getEncoder().encodeToString(sha256(canonical.toByteArray(Charsets.UTF_8))) to canonical
    }

    /** 紧凑 JSON（保持传入 Map 的迭代顺序），用于业务体与信封构造。 */
    fun jsonObject(fields: Map<String, Any?>): String = jsonValue(fields)

    /** forward 的 payload 原文：`{"path":…,"method":"POST","body":"<业务 body 字符串>"}`。 */
    fun forwardPayload(innerPath: String, businessBody: String): String =
        "{\"path\":${jsonString(innerPath)},\"method\":\"POST\",\"body\":${jsonString(businessBody)}}"

    /**
     * forward 外层 body：`{"payload":…,"sign":…,"seriesNo":…}`。
     * 内层 sign 用 `payload=<payload 原文>&secretKey=`（secret 留空），
     * 外层 HTTP 签名仍用未包装的业务 body。
     */
    fun forwardEnvelope(innerPath: String, businessBody: String, seriesNo: String): String {
        val payload = forwardPayload(innerPath, businessBody)
        val signature = Base64.getEncoder().encodeToString(sha256(("payload=$payload&secretKey=").toByteArray(Charsets.UTF_8)))
        return "{\"payload\":${jsonString(payload)},\"sign\":${jsonString(signature)},\"seriesNo\":${jsonString(seriesNo)}}"
    }

    /**
     * 会话密钥原文：`lowerhex(sha256(ts ‖ ascii(deviceId) ‖ challengePlain ‖ ascii(randHex)))`。
     * ts 是随 `sendEncryptedMediaData` 一起加密给服务端的那个时间戳（不是 HTTP 头的），
     * 服务端用它复算同一把会话密钥。
     */
    fun sessionHex(timestamp: String, deviceId: String, challengePlain: ByteArray, randHex: String): String =
        hex(sha256(
            timestamp.toByteArray(Charsets.UTF_8) +
                deviceId.toByteArray(Charsets.UTF_8) +
                challengePlain +
                randHex.toByteArray(Charsets.UTF_8)
        ))

    /** 会话密钥切分：AES-key=hex[0:32] 解 hex、AES-IV=hex[0:16] 的 **ASCII**、CMAC-key=hex[32:64] 解 hex。 */
    fun sessionKeys(sessionHex: String): SessionKeys {
        require(sessionHex.length >= 64) { "会话密钥长度不足 64 个 hex 字符" }
        return SessionKeys(
            aesKey = unhex(sessionHex.substring(0, 32)),
            aesIv = sessionHex.substring(0, 16).toByteArray(Charsets.US_ASCII),
            cmacKey = unhex(sessionHex.substring(32, 64)),
        )
    }

    data class SessionKeys(val aesKey: ByteArray, val aesIv: ByteArray, val cmacKey: ByteArray)

    /** AES-CMAC（RFC 4493），用于校验 `sendCmacEncryptedData`。 */
    fun aesCmac(key: ByteArray, message: ByteArray): ByteArray {
        require(key.size == 16) { "AES-128 CMAC 需要 16 字节密钥" }
        fun encrypt(block: ByteArray): ByteArray = Cipher.getInstance("AES/ECB/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            doFinal(block)
        }
        val l = encrypt(ByteArray(16))
        fun shiftLeft(input: ByteArray): ByteArray {
            val out = ByteArray(16)
            var carry = 0
            for (index in 15 downTo 0) {
                val value = (input[index].toInt() and 0xFF) shl 1
                out[index] = (value or carry).toByte()
                carry = value ushr 8
            }
            return out
        }
        val k1 = shiftLeft(l).also { if (l[0].toInt() and 0x80 != 0) it[15] = (it[15].toInt() xor 0x87).toByte() }
        val k2 = shiftLeft(k1).also { if (k1[0].toInt() and 0x80 != 0) it[15] = (it[15].toInt() xor 0x87).toByte() }
        val blocks = (message.size + 15) / 16
        val last = when {
            blocks == 0 -> xor(k2, byteArrayOf(0x80.toByte()) + ByteArray(15))
            message.size % 16 == 0 -> xor(k1, message.copyOfRange(message.size - 16, message.size))
            else -> {
                val tail = message.copyOfRange((blocks - 1) * 16, message.size)
                xor(k2, tail + byteArrayOf(0x80.toByte()) + ByteArray(16 - tail.size - 1))
            }
        }
        var chain = ByteArray(16)
        for (index in 0 until blocks - 1) chain = encrypt(xor(chain, message.copyOfRange(index * 16, (index + 1) * 16)))
        return encrypt(xor(chain, last))
    }

    fun mergeDKey(cardJson: String, dKeyBase64: String): String =
        JSONObject(cardJson).put("dKey", dKeyBase64).toString()

    /** cardId = `files[sfi="01"].body[26:58]`（大写），官方 v14/m24 的卡内布局。 */
    fun cardId(cardJson: String): String? {
        val body = ef01Body(cardJson) ?: return null
        return if (body.length >= 58) body.substring(26, 58).uppercase(Locale.ROOT) else null
    }

    /** vSeId = `files[sfi="01"].body[78:110]`（大写）。 */
    fun vSeId(cardJson: String): String? {
        val body = ef01Body(cardJson) ?: return null
        return if (body.length >= 110) body.substring(78, 110).uppercase(Locale.ROOT) else null
    }

    private fun ef01Body(cardJson: String): String? {
        val files = try {
            JSONObject(cardJson).optJSONArray("files")
        } catch (_: Exception) {
            null
        } ?: return null
        for (index in 0 until files.length()) {
            val file = files.optJSONObject(index) ?: continue
            if (file.optString("sfi") == "01") return file.optString("body").takeIf { it.isNotEmpty() }
        }
        return null
    }

    // ---------------------------------------------------------------- DER / PKCS#10

    /** 699 字节是实测 CSR 的 DER 长度（RSA-2048 + keyUsage 扩展 + 空 OU/O）。 */
    fun csrDer(deviceId: String, publicKey: PublicKey, privateKey: PrivateKey): ByteArray {
        val subject = SnbpsDer.sequence(
            rdn("2.5.4.3", SnbpsDer.utf8("CM-$deviceId")),
            rdn("2.5.4.11", SnbpsDer.utf8("")),
            rdn("2.5.4.10", SnbpsDer.utf8("")),
            rdn("2.5.4.6", SnbpsDer.printableString("ZH")),
        )
        // 与实测一致：critical keyUsage = digitalSignature + keyEncipherment（BIT STRING 05 A0）。
        val keyUsage = SnbpsDer.sequence(
            SnbpsDer.oid("2.5.29.15"),
            SnbpsDer.boolean(true),
            SnbpsDer.octetString(SnbpsDer.bitString(byteArrayOf(0xA0.toByte()), unusedBits = 5)),
        )
        val attributes = SnbpsDer.context(
            0,
            SnbpsDer.sequence(
                SnbpsDer.oid("1.2.840.113549.1.9.14"),
                SnbpsDer.set(SnbpsDer.sequence(keyUsage)),
            ),
        )
        val requestInfo = SnbpsDer.sequence(
            SnbpsDer.integer(0),
            subject,
            publicKey.encoded,
            attributes,
        )
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(privateKey)
            update(requestInfo)
            sign()
        }
        val algorithm = SnbpsDer.sequence(SnbpsDer.oid("1.2.840.113549.1.1.11"), SnbpsDer.tlv(0x05, ByteArray(0)))
        return SnbpsDer.sequence(requestInfo, algorithm, SnbpsDer.bitString(signature))
    }

    /** CSR PEM（每行 64 字符，无尾随换行），字段名固定 `csr`。 */
    fun csrPem(deviceId: String, publicKey: PublicKey, privateKey: PrivateKey): String {
        val encoded = Base64.getEncoder().encodeToString(csrDer(deviceId, publicKey, privateKey))
        return buildString {
            append("-----BEGIN CERTIFICATE REQUEST-----\n")
            var index = 0
            while (index < encoded.length) {
                val end = minOf(index + 64, encoded.length)
                append(encoded, index, end).append('\n')
                index = end
            }
            append("-----END CERTIFICATE REQUEST-----")
        }
    }

    private fun rdn(oidDotted: String, value: ByteArray): ByteArray =
        SnbpsDer.set(SnbpsDer.sequence(SnbpsDer.oid(oidDotted), value))

    // ---------------------------------------------------------------- 小工具

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun hex(data: ByteArray): String = buildString(data.size * 2) {
        for (byte in data) {
            val value = byte.toInt() and 0xFF
            append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
    }

    fun unhex(text: String): ByteArray {
        require(text.length % 2 == 0) { "hex 长度必须为偶数" }
        return ByteArray(text.length / 2) { index ->
            val high = Character.digit(text[index * 2], 16)
            val low = Character.digit(text[index * 2 + 1], 16)
            require(high >= 0 && low >= 0) { "非法 hex 字符" }
            ((high shl 4) or low).toByte()
        }
    }

    private fun xor(left: ByteArray, right: ByteArray): ByteArray =
        ByteArray(minOf(left.size, right.size)) { index -> (left[index].toInt() xor right[index].toInt()).toByte() }

    private fun fieldValue(value: Any?): String = when (value) {
        is String -> jsonString(value)
        is Boolean -> if (value) "true" else "false"
        is Int, is Long, is Short, is Byte, is BigInteger -> value.toString()
        is Number -> value.toString()
        is Map<*, *>, is List<*>, is Array<*> -> jsonValue(value)
        null -> ""
        else -> jsonString(value.toString())
    }

    /** 紧凑 JSON 序列化：Map 保持迭代顺序，字符串转义与 Python `json.dumps` 保持一致。 */
    private fun jsonValue(value: Any?): String = when (value) {
        null -> "null"
        is String -> jsonString(value)
        is Boolean -> if (value) "true" else "false"
        is Number -> value.toString()
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (key, item) ->
            jsonString(key.toString()) + ":" + jsonValue(item)
        }
        is List<*> -> value.joinToString(",", "[", "]") { jsonValue(it) }
        is Array<*> -> value.joinToString(",", "[", "]") { jsonValue(it) }
        else -> jsonString(value.toString())
    }

    private fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (char in value) {
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (char < ' ') append(String.format(Locale.US, "\\u%04x", char.code)) else append(char)
            }
        }
        append('"')
    }
}

/** 只实现 PKCS#10 需要的最小 DER 编码（长度上限 3 字节长格式）。 */
internal object SnbpsDer {
    fun tlv(tag: Int, content: ByteArray): ByteArray {
        require(tag in 0..0xFF) { "单字节 tag 之外不需要" }
        val length = lengthOf(content.size)
        val out = ByteArray(1 + length.size + content.size)
        out[0] = tag.toByte()
        length.copyInto(out, 1)
        content.copyInto(out, 1 + length.size)
        return out
    }

    fun sequence(vararg parts: ByteArray): ByteArray = tlv(0x30, concat(parts))
    fun set(vararg parts: ByteArray): ByteArray = tlv(0x31, concat(parts))
    fun integer(value: Int): ByteArray = tlv(0x02, BigInteger.valueOf(value.toLong()).toByteArray())
    fun boolean(value: Boolean): ByteArray = tlv(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))
    fun octetString(content: ByteArray): ByteArray = tlv(0x04, content)
    fun utf8(value: String): ByteArray = tlv(0x0C, value.toByteArray(Charsets.UTF_8))
    fun printableString(value: String): ByteArray = tlv(0x13, value.toByteArray(Charsets.US_ASCII))
    fun bitString(content: ByteArray, unusedBits: Int = 0): ByteArray =
        tlv(0x03, byteArrayOf(unusedBits.toByte()) + content)
    fun context(tagNumber: Int, content: ByteArray): ByteArray = tlv(0xA0 + tagNumber, content)

    fun oid(dotted: String): ByteArray {
        val arcs = dotted.split('.').map { it.toLong() }
        require(arcs.size >= 2) { "OID 至少两段" }
        val body = java.io.ByteArrayOutputStream()
        body.write((arcs[0] * 40 + arcs[1]).toInt())
        for (arc in arcs.drop(2)) body.write(base128(arc))
        return tlv(0x06, body.toByteArray())
    }

    private fun base128(value: Long): ByteArray {
        require(value >= 0)
        val groups = ArrayList<Int>()
        var rest = value
        do {
            groups.add((rest and 0x7F).toInt())
            rest = rest ushr 7
        } while (rest > 0)
        return ByteArray(groups.size) { index ->
            val group = groups[groups.size - 1 - index]
            (if (index == groups.size - 1) group else group or 0x80).toByte()
        }
    }

    private fun concat(parts: Array<out ByteArray>): ByteArray {
        val size = parts.sumOf { it.size }
        val out = ByteArray(size)
        var offset = 0
        for (part in parts) {
            part.copyInto(out, offset)
            offset += part.size
        }
        return out
    }

    private fun lengthOf(length: Int): ByteArray = when {
        length < 0x80 -> byteArrayOf(length.toByte())
        length < 0x100 -> byteArrayOf(0x81.toByte(), length.toByte())
        length < 0x10000 -> byteArrayOf(0x82.toByte(), (length ushr 8).toByte(), length.toByte())
        else -> byteArrayOf(0x83.toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte())
    }
}
