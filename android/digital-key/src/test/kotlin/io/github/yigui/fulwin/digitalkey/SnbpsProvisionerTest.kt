package io.github.yigui.fulwin.digitalkey

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SNBPS 开卡协议离线部分的单元测试。
 *
 * 期望值基于协议规范及 RFC 4493 标准向量；仅使用合成测试数据，
 * 真实 cardJson/dKey/token/sdkSecret 不进入测试。
 */
class SnbpsProvisionerTest {

    private val vin = "A".repeat(17)
    private val cardPath = "/vehicle/calibration/get/card/Calibration"
    private val levelPath = "/vehicle/calibration/get/vehicle/calibration/level"
    private val userHex = "ab".repeat(32)
    private val deviceHex = "CD".repeat(32)
    private val queries = mutableListOf<String>()

    private fun calibrationClient(response: (String) -> String): SnbpsProvisioner {
        val identity = SnbpsIdentity("auth", "sdk", "watch", vendor = "maker", brand = "brand",
            module = "test-watch", romVersion = "test")
        return SnbpsProvisioner(identity, openConnection = { path ->
            object : HttpURLConnection(URL("https://example.invalid$path")) {
                val request = ByteArrayOutputStream()
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = request
                override fun getResponseCode() = 200
                override fun getInputStream(): java.io.InputStream {
                    assertEquals("POST", requestMethod)
                    if (path == "/dispatcher/app/v1/apply/secret") {
                        return """{"code":200,"body":{"sdkSecret":"seed"}}""".byteInputStream()
                    }
                    queries += path
                    val business = when (path) {
                        cardPath -> linkedMapOf("mobileVendor" to "maker", "mobileModel" to "test-watch",
                            "cardIds" to listOf("fixture"))
                        levelPath -> linkedMapOf("vin" to vin, "deviceType" to 1)
                        else -> throw AssertionError("unexpected path $path")
                    }
                    val headers = requestProperties.mapValues { it.value.single() }
                    assertEquals("auth", headers["x-snbps-auth-token"])
                    assertEquals(SnbpsWire.headerSign(headers.getValue("x-snbps-timestamp"), headers,
                        SnbpsWire.jsonObject(business), "seed"), headers["x-snbps-sign"])
                    val json = JSONObject(request.toString("UTF-8"))
                    assertEquals(32, (json.remove("seriesNo") as String).length)
                    assertEquals(SnbpsWire.bodySign(business, "").first, json.remove("sign"))
                    assertEquals(business.size, json.length())
                    for ((name, value) in business) {
                        if (name == "cardIds") assertEquals("""["fixture"]""", json.getJSONArray(name).toString())
                        else assertEquals(value, json.get(name))
                    }
                    val body = response(path)
                    return """{"code":"200","success":true,"body":$body}""".byteInputStream()
                }
            }
        })
    }

    @Test fun directSignedCalibrationPrefersNestedUserOverFlatDeviceAndSkipsOtherCards() {
        val client = calibrationClient {
            """{"userCalibrationInfoList":[
                {"cardId":"other","type":1,"calibrationData":"$deviceHex"},
                {"type":2,"calibrationData":"$deviceHex"},
                {"type":1,"calibrationData":"bad"},
                {"cardId":"fixture","calibrationData":{"type":1,"level":3,"calibrationData":"$userHex"}}
            ]}"""
        }
        assertEquals(userHex.uppercase(), client.fetchCalibration(vin, "fixture", null, null))
        assertEquals(listOf(cardPath), queries)
    }

    @Test fun flatDeviceCalibrationWorksWhenNoUserValueIsAvailable() {
        val client = calibrationClient {
            """{"userCalibrationInfoList":[{"type":"2","calibrationData":"$deviceHex"}]}"""
        }
        assertEquals(deviceHex, client.fetchCalibration(vin, "fixture", null, null))
        assertEquals(listOf(cardPath), queries)
    }

    @Test fun missingOrInvalidCardCalibrationFallsBackToValidDefaultLevel() {
        val client = calibrationClient { path ->
            if (path == cardPath) """{"userCalibrationInfoList":[
                {"type":1,"calibrationData":"${userHex}0"},
                {"type":2,"calibrationData":"${"zz".repeat(32)}"},
                {"type":3,"calibrationData":"$deviceHex"}]}"""
            else """{"vehicleModelCalibrationData":[
                {"defaultFlag":1,"level":0,"calibrationData":"$deviceHex"},
                {"defaultFlag":0,"level":1,"calibrationData":"$deviceHex"},
                {"defaultFlag":1,"level":2,"calibrationData":"00"},
                {"defaultFlag":"1","level":3,"calibrationData":"$userHex"}]}"""
        }
        assertEquals(userHex.uppercase(), client.fetchCalibration(vin, "fixture", null, null))
        assertEquals(listOf(cardPath, levelPath), queries)
        queries.clear()
        assertEquals(userHex.uppercase(), client.fetchCalibration(vin, null, null, null))
        assertEquals(listOf(levelPath), queries)
    }

    @Test fun failedCardRequestAndMalformedDefaultYieldNoCalibration() {
        val client = calibrationClient { path ->
            if (path == cardPath) throw java.io.IOException("offline")
            """{"vehicleModelCalibrationData":[{"defaultFlag":1,"level":1,"calibrationData":"xyz"}]}"""
        }
        assertNull(client.fetchCalibration(vin, "fixture", null, null))
        assertEquals(listOf(cardPath, levelPath), queries)
    }

    @Test fun signedKeyListAuthenticatesAndCombinesThreeTypesWithoutApplying() {
        val vin = "A".repeat(17)
        val types = mutableListOf<String>()
        val identity = SnbpsIdentity("", "sdk", "watch", vendor = "test", brand = "test", module = "watch",
            romVersion = "test")
        val client = SnbpsProvisioner(identity, openConnection = { path ->
            object : HttpURLConnection(URL("https://example.invalid$path")) {
                val request = ByteArrayOutputStream()
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = request
                override fun getResponseCode() = 200
                override fun getInputStream(): java.io.InputStream {
                    val body = when (path) {
                        "/dispatcher/app/v1/apply/secret" -> """{"sdkSecret":"seed"}"""
                        "/dispatcher/app/v1/common/forward" -> {
                            assertTrue(request.toString("UTF-8").contains("/app/auth"))
                            """{"authToken":"fixture-auth"}"""
                        }
                        "/key/biz/key/list/byVinAndType" -> {
                            val text = request.toString("UTF-8")
                            val headers = requestProperties.mapValues { it.value.single() }
                            assertEquals("fixture-auth", headers["x-snbps-auth-token"])
                            assertEquals(SnbpsWire.headerSign(headers.getValue("x-snbps-timestamp"), headers, text, "seed"),
                                headers["x-snbps-sign"])
                            val query = JSONObject(text)
                            assertEquals(vin, query.getString("vin"))
                            val type = query.get("type") as String
                            types += type
                            when (type) {
                                "1" -> """{"data":[{"cardId":"card","keyId":12,"deviceName":"watch","deviceNo":"watch",
                                    "status":"active","validStartTime":"2025-01-01","validEndTime":"2099-12-31"}]}"""
                                "2" -> """{"list":[{"keyId":12},{"keyId":"other","deviceName":null,
                                    "receiverName":"phone","dkState":"enabled","expireTime":"2030-05-01"}]}"""
                                "3" -> """[{"cardId":"card"},{"cardId":"third","title":"tablet","keyStatus":1}]"""
                                else -> error("unexpected type")
                            }
                        }
                        else -> error("unexpected path")
                    }
                    return """{"code":200,"body":$body}""".byteInputStream()
                }
            }
        })
        val keys = client.listKeys(vin, "phone", "android-id")
        assertEquals(listOf("1", "2", "3"), types)
        assertEquals(listOf(
            RemoteKeyItem("card", "watch", "active", "2025-01-01 至 2099-12-31", true),
            RemoteKeyItem("other", "phone", "enabled", "至 2030-05-01"),
            RemoteKeyItem("third", "tablet", "1", "—")
        ), keys)
    }

    @Test
    fun `sign canonical keeps the fixed 13 header order and appends body then secret`() {
        val headers = SnbpsWire.SIGN_HEADERS.withIndex().associate { (index, name) -> name to "v${index + 1}" }
        val canonical = SnbpsWire.signCanonical(
            timestamp = "2026-12-14T18:50:05.123+0800",
            headers = headers,
            businessBody = """{"vin":"LNNTEST0000000001"}""",
            sdkSecret = "seed-0123456789abcdef0123456789ab",
        )
        val expected = "2026-12-14T18:50:05.123+0800&" +
            "x-snbps-account-id=v1&x-snbps-app-id=v2&x-snbps-app-ver=v3&x-snbps-auth-token=v4&" +
            "x-snbps-brand=v5&x-snbps-device-id=v6&x-snbps-lang=v7&x-snbps-module=v8&" +
            "x-snbps-rom-ver=v9&x-snbps-sdk-ver=v10&x-snbps-sign-policy=v11&x-snbps-vendor=v12&" +
            "x-snbps-wallet-ver=v13&" + """{"vin":"LNNTEST0000000001"}""" + "&seed-0123456789abcdef0123456789ab"
        assertEquals(expected, canonical)

        // 缺值的头按空串参与，位置不能省。
        val sparse = SnbpsWire.signCanonical("ts", emptyMap(), "{}", "")
        assertTrue(sparse.startsWith("ts&x-snbps-account-id=&x-snbps-app-id=&"))
        assertTrue(sparse.endsWith("x-snbps-wallet-ver=&{}&"))
    }

    @Test
    fun `header sign is the lowercase sha256 of the canonical string`() {
        val headers = SnbpsWire.SIGN_HEADERS.associateWith { "value" }
        val canonical = SnbpsWire.signCanonical("ts", headers, "{}", "secret")
        val sign = SnbpsWire.headerSign("ts", headers, "{}", "secret")
        assertEquals(SnbpsWire.hex(MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))), sign)
        assertEquals(64, sign.length)
        assertEquals(sign.lowercase(), sign)
    }

    @Test
    fun `business sign canonical sorts names and quotes only strings`() {
        val fields = linkedMapOf<String, Any?>(
            "vin" to "LNNTEST0000000001",
            "keyMainFlag" to 2,
            "target" to "mobile",
            "protocolCode" to "snb",
            "applyIcceFormDto" to linkedMapOf<String, Any?>(
                "iccePackageName" to "com.digitalmall.chery",
                "icceActivity" to "",
                "icceService" to "",
            ),
            "nested" to listOf(1, "two"),
        )
        val canonical = SnbpsWire.canonicalFields(fields)
        assertEquals(
            "applyIcceFormDto={\"iccePackageName\":\"com.digitalmall.chery\",\"icceActivity\":\"\",\"icceService\":\"\"}" +
                "&keyMainFlag=2&nested=[1,\"two\"]&protocolCode=\"snb\"&target=\"mobile\"" +
                "&vin=\"LNNTEST0000000001\"",
            canonical,
        )
    }

    @Test
    fun `business body sign appends the secret key and base64 encodes sha256`() {
        val (sign, canonical) = SnbpsWire.bodySign(linkedMapOf("b" to 1, "a" to "x"), "secret")
        assertEquals("a=\"x\"&b=1&secretKey=secret", canonical)
        assertEquals(
            Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)),
            ),
            sign,
        )
        assertEquals(32, Base64.getDecoder().decode(sign).size)
    }

    @Test
    fun `forward envelope wraps the payload and signs it with an empty secret`() {
        val businessBody = "{\"csr\":\"-----BEGIN CERTIFICATE REQUEST-----\nAB\n-----END CERTIFICATE REQUEST-----\"}"
        val seriesNo = "series00000000000000000000000000"
        val envelope = SnbpsWire.forwardEnvelope("/crt/apply", businessBody, seriesNo)
        val json = JSONObject(envelope)
        val payload = json.getString("payload")
        assertEquals(SnbpsWire.forwardPayload("/crt/apply", businessBody), payload)
        assertTrue(payload.startsWith("{\"path\":\"/crt/apply\",\"method\":\"POST\",\"body\":\"{\\\"csr\\\":\\\""))
        assertEquals(
            Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(("payload=$payload&secretKey=").toByteArray(Charsets.UTF_8)),
            ),
            json.getString("sign"),
        )
        assertEquals(seriesNo, json.getString("seriesNo"))
    }

    @Test
    fun `csr subject keeps CN=CM-deviceId with empty OU O and C=ZH`() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val der = SnbpsWire.csrDer("0123456789abcdef0123456789abcdef", keys.public, keys.private)
        // 与实测 CSR 相同的结构长度（RSA-2048 + keyUsage 扩展）。
        assertEquals(699, der.size)
        val root = readDer(der, 0, der.size)
        assertEquals(0x30, root.tag)
        val info = root.children()[0]
        val subject = info.children()[1]
        assertEquals(0x30, subject.tag)
        val rdns = subject.children().map { rdn ->
            val attribute = rdn.children().single().children()
            attribute[0].hexContent() to String(attribute[1].content, Charsets.UTF_8)
        }
        assertEquals(
            listOf(
                "550403" to "CM-0123456789abcdef0123456789abcdef",
                "55040b" to "",
                "55040a" to "",
                "550406" to "ZH",
            ),
            rdns,
        )
        // C 必须是 PrintableString(0x13)，与实测一致。
        assertEquals(0x13, subject.children()[3].children().single().children()[1].tag)
        // 扩展请求 + critical keyUsage(digitalSignature|keyEncipherment)。
        assertEquals(0xA0, info.children()[3].tag)
        assertTrue(indexOf(der, SnbpsWire.unhex("06092a864886f70d01090e")) >= 0)
        assertTrue(indexOf(der, SnbpsWire.unhex("0603551d0f0101ff0404030205a0")) >= 0)
    }

    @Test
    fun `csr signature algorithm is sha256WithRSA and verifies with the subject public key`() {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val der = SnbpsWire.csrDer("0123456789abcdef0123456789abcdef", keys.public, keys.private)
        val children = readDer(der, 0, der.size).children()
        val info = children[0]
        val algorithm = children[1].children()
        assertEquals("2a864886f70d01010b", algorithm[0].hexContent())
        assertEquals(0x05, algorithm[1].tag)
        val signatureBits = children[2]
        assertEquals(0x03, signatureBits.tag)
        assertEquals(0, signatureBits.content[0].toInt())
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initVerify(keys.public)
        signature.update(der.copyOfRange(info.start, info.end))
        assertTrue(signature.verify(signatureBits.content.copyOfRange(1, signatureBits.content.size)))

        // PEM 只做 base64 折行，字段名固定 csr，无尾随换行。
        val pem = SnbpsWire.csrPem("0123456789abcdef0123456789abcdef", keys.public, keys.private)
        assertTrue(pem.startsWith("-----BEGIN CERTIFICATE REQUEST-----\n"))
        assertTrue(pem.endsWith("\n-----END CERTIFICATE REQUEST-----"))
        assertFalse(pem.endsWith("\n"))
        val bodyLines = pem.lines().drop(1).dropLast(1)
        assertTrue(bodyLines.dropLast(1).all { it.length == 64 })
        assertArrayEquals(der, Base64.getDecoder().decode(bodyLines.joinToString("")))
    }

    @Test
    fun `session hash concatenates timestamp deviceId challenge and random hex`() {
        val timestamp = "2026-12-14T18:50:06.107+0800"
        val deviceId = "aabbccddeeff00112233445566778899"
        val challenge = SnbpsWire.unhex("0102030405060708")
        val randHex = "0a0b0c0d0e0f1011"
        val expected = SnbpsWire.hex(MessageDigest.getInstance("SHA-256").digest(
            timestamp.toByteArray(Charsets.UTF_8) + deviceId.toByteArray(Charsets.UTF_8) + challenge +
                randHex.toByteArray(Charsets.UTF_8),
        ))
        val actual = SnbpsWire.sessionHex(timestamp, deviceId, challenge, randHex)
        assertEquals(expected, actual)
        assertEquals(64, actual.length)
    }

    @Test
    fun `session keys split the hash into aes key ascii iv and cmac key`() {
        val firstHalf = "00112233445566778899aabbccddeeff"
        val secondHalf = "ffeeddccbbaa99887766554433221100"
        val keys = SnbpsWire.sessionKeys(firstHalf + secondHalf)
        assertEquals(firstHalf, SnbpsWire.hex(keys.aesKey))
        // IV 是前 16 个 hex 字符的 ASCII，不是 hex 解码后的字节。
        assertEquals("0011223344556677", String(keys.aesIv, Charsets.US_ASCII))
        assertFalse(keys.aesIv.contentEquals(SnbpsWire.unhex(firstHalf.substring(0, 16))))
        assertEquals(secondHalf, SnbpsWire.hex(keys.cmacKey))
    }

    @Test
    fun `aes cmac matches the rfc 4493 vectors`() {
        val key = SnbpsWire.unhex("2b7e151628aed2a6abf7158809cf4f3c")
        assertEquals("bb1d6929e95937287fa37d129b756746", SnbpsWire.hex(SnbpsWire.aesCmac(key, ByteArray(0))))
        assertEquals(
            "070a16b46b4d4144f79bdd9dd04a287c",
            SnbpsWire.hex(SnbpsWire.aesCmac(key, SnbpsWire.unhex("6bc1bee22e409f96e93d7e117393172a"))),
        )
        assertEquals(
            "dfa66747de9ae63030ca32611497c827",
            SnbpsWire.hex(SnbpsWire.aesCmac(key, SnbpsWire.unhex(
                "6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e5130c81c46a35ce411",
            ))),
        )
        val longest = "6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51" +
            "30c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710"
        assertEquals("51f0bebf7e3b9d92fc49741779363cfe", SnbpsWire.hex(SnbpsWire.aesCmac(key, SnbpsWire.unhex(longest))))
    }

    @Test
    fun `merge dkey appends the base64 key to the card json`() {
        val cardJson = """{"fid":"DF01","ka":"","files":[],"aid":"A00000086849434345444B7631"}"""
        val merged = SnbpsWire.mergeDKey(cardJson, "AAECAwQ=")
        // JSON 对象键顺序对 applet 无意义，断言语义而不是字节序：原字段全部保留 + dKey 正确。
        val parsed = JSONObject(merged)
        assertEquals("AAECAwQ=", parsed.getString("dKey"))
        assertEquals("DF01", parsed.getString("fid"))
        assertEquals("", parsed.getString("ka"))
        assertEquals("A00000086849434345444B7631", parsed.getString("aid"))
        assertEquals(0, parsed.getJSONArray("files").length())
        assertEquals("x", JSONObject(SnbpsWire.mergeDKey("{}", "x")).getString("dKey"))
    }

    @Test
    fun `card id and v se id follow the EF01 body offsets`() {
        // 26 字符 TLV 前缀 + cardId[26:58] + 20 字符 TLV + vSeId[78:110] + 尾部。
        val cardId = "deadbeef00112233445566778899aabb"
        val vSeId = "cafebabe00112233445566778899ccdd"
        val body = "5A0812140000059565599F3B10" + cardId + "9F3604000000009F1E10" + vSeId + "9F35"
        assertEquals(114, body.length)
        val cardJson = """{"fid":"DF01","ka":"","files":[{"fid":"EF01","read":"00","body":"$body","size":"0100","sfi":"01","write":"00"}],"aid":"A00000086849434345444B7631"}"""
        assertEquals("DEADBEEF00112233445566778899AABB", SnbpsWire.cardId(cardJson))
        assertEquals("CAFEBABE00112233445566778899CCDD", SnbpsWire.vSeId(cardJson))
        assertNull(SnbpsWire.cardId("""{"fid":"DF01","files":[]}"""))
        assertNull(SnbpsWire.vSeId("""{"fid":"DF01","files":[{"sfi":"02","body":"00"}]}"""))
        assertNotNull(SnbpsWire.cardId(cardJson))
    }

    // ---------------------------------------------------------------- 最小 DER 读取（只给测试用）

    private inner class DerNode(val tag: Int, val start: Int, val contentStart: Int, val end: Int, val bytes: ByteArray) {
        val content: ByteArray get() = bytes.copyOfRange(contentStart, end)
        fun hexContent(): String = SnbpsWire.hex(content)
        fun children(): List<DerNode> {
            val nodes = ArrayList<DerNode>()
            var offset = contentStart
            while (offset < end) {
                val node = readDer(bytes, offset, end)
                nodes.add(node)
                offset = node.end
            }
            return nodes
        }
    }

    private fun readDer(bytes: ByteArray, offset: Int, limit: Int): DerNode {
        var cursor = offset + 1
        var length = bytes[cursor].toInt() and 0xFF
        cursor++
        if (length and 0x80 != 0) {
            val count = length and 0x7F
            length = 0
            repeat(count) {
                length = (length shl 8) or (bytes[cursor].toInt() and 0xFF)
                cursor++
            }
        }
        val node = DerNode(bytes[offset].toInt() and 0xFF, offset, cursor, cursor + length, bytes)
        require(node.end <= limit) { "DER 长度越界" }
        return node
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || needle.size > haystack.size) return -1
        for (start in 0..haystack.size - needle.size) {
            var matched = true
            for (index in needle.indices) {
                if (haystack[start + index] != needle[index]) { matched = false; break }
            }
            if (matched) return start
        }
        return -1
    }
}
