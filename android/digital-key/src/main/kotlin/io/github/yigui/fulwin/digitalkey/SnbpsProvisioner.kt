package io.github.yigui.fulwin.digitalkey

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一次云端开卡的产物。`cardJsonWithDKey` 是回填 dKey 后的卡 JSON（官方 f44 的 cardJson 字段），
 * `cardJsonRaw` 保留解密原文，便于与云端/服务端记录逐字节对账。
 */
internal data class IssuedCard(
    val cardJsonWithDKey: String,
    val cardId: String,
    val vSeId: String,
    val bleServiceUuid: String,
    val cardJsonRaw: String,
    val refreshedAuthToken: String? = null,
    val deviceId: String = "",
    val calibrationHex: String = "",
) {
    override fun toString() = "IssuedCard([redacted])"
}

/** 开卡失败时带上阶段名与云端业务码，便于在 logcat 里直接定位是哪一跳被拒。 */
internal class SnbpsProvisionException(
    val stage: String,
    val httpCode: Int = 0,
    val businessCode: String = "",
    message: String,
) : Exception("[$stage] http=$httpCode biz=${businessCode.ifBlank { "-" }} $message")

/**
 * SNBPS 云端开卡协议实现：
 * `apply/secret` → 本机 RSA-2048 + PKCS#10 → `/crt/apply` → `querySupportProto` → `key/apply`
 * → `biz/execute` 三步（BOF → sendChallengeMedia → QOF）→ 派生会话密钥解卡与 dKey
 * → `vehicle/getByVin`。
 *
 * 只调用查询和新增类接口，不删除/不重置任何既有钥匙。软件密钥只存在于本次调用的内存里，
 * 调用结束即丢弃；卡材料由调用方决定如何落盘。
 */
internal class SnbpsProvisioner(
    private val identity: SnbpsIdentity,
    private val openConnection: (String) -> HttpURLConnection = { URI(BASE + it).toURL().openConnection() as HttpURLConnection },
    private val log: ((String) -> Unit)? = null,
) {
    private companion object {
        const val BASE = "https://terminal-dk-lioncloud.mychery.com"
        const val APP_ID = "digital_key_xs_xsy"
        const val APP_NAME = "chery"
        const val DK_APP_PACKAGE = "com.digitalmall.chery"
        const val DK_ISSUE_PACKAGE = "com.snowballtech.digital"
        const val DK_SDK_VERSION = "2.1.5"
        const val LANG = "zh-CN"
        const val WALLET_VERSION_FALLBACK = "20577672"
        /** 官方 App 签名证书摘要的兜底常量，仅在手表上没有安装奇瑞 App 时用于 `/app/auth`。 */
        const val OFFICIAL_APP_CERT_SHA256 =
            "70B10E925619C61534CA4CA8E71E6008B7E8208885B72A1CB920C8C9635FDAC6"
    }

    private val random = SecureRandom()
    private var authToken = identity.authToken
    private var tspToken = normalizeTsp(identity.tspToken)
    private var deviceId = identity.deviceId.ifBlank {
        identity.serialNumber.ifBlank { UUID.randomUUID().toString().replace("-", "") }
    }
    private var accountId = identity.accountId
    private val walletVersion = identity.walletVersion.takeIf { it.isNotBlank() && it != "0" }
        ?: WALLET_VERSION_FALLBACK
    private var sdkSecret = ""

    fun fetchCalibration(vin: String, cardId: String?, phone: String?, androidId: String?): String? {
        if (vin.length != 17) return null
        if (sdkSecret.isBlank()) applySecret()
        ensureAuthToken(phone, androidId)
        if (!cardId.isNullOrBlank()) {
            val card = calibrationQuery("/vehicle/calibration/get/card/Calibration", fields(
                "mobileVendor" to (android.os.Build.MANUFACTURER ?: identity.vendor),
                "mobileModel" to identity.module,
                "cardIds" to listOf(cardId),
            ))
            card?.cardCalibration(cardId)?.let { return it }
        }
        return calibrationQuery("/vehicle/calibration/get/vehicle/calibration/level",
            fields("vin" to vin, "deviceType" to 1))?.defaultCalibration()
    }

    // w14 → n24.a(mask=0x1c) → zm1: direct POST. Only the header signature uses sdkSecret.
    private fun calibrationQuery(path: String, request: Map<String, Any?>): JSONObject? = try {
        val transmitted = LinkedHashMap(request).apply {
            put("seriesNo", SnbpsWire.serialNumber())
            put("sign", SnbpsWire.bodySign(request, "").first)
        }
        val response = post("calibration", path, SnbpsWire.jsonObject(transmitted), SnbpsWire.jsonObject(request))
        if (response.optBoolean("success", true)) bodyOf(response) else null
    } catch (_: Exception) {
        null
    }

    private fun JSONObject.cardCalibration(cardId: String): String? {
        val rows = optJSONArray("userCalibrationInfoList") ?: return null
        var device: String? = null
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (row.text("cardId")?.equals(cardId, ignoreCase = true) == false) continue
            val data = row.optJSONObject("calibrationData") ?: row
            val hex = SnowballWire.validCalibration(data.opt("calibrationData") as? String) ?: continue
            when (data.optInt("type", row.optInt("type"))) {
                1 -> return hex
                2 -> if (device == null) device = hex
            }
        }
        return device
    }

    private fun JSONObject.defaultCalibration(): String? {
        val rows = optJSONArray("vehicleModelCalibrationData") ?: return null
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (row.optInt("level") <= 0 || row.optInt("defaultFlag") != 1) continue
            SnowballWire.validCalibration(row.opt("calibrationData") as? String)?.let { return it }
        }
        return null
    }

    /** Read-only signed queries. No certificate request or key application is needed. */
    fun listKeys(vin: String, phone: String?, androidId: String?): List<RemoteKeyItem> {
        if (vin.length != 17) fail("vin", "VIN 长度应为 17")
        applySecret()
        ensureAuthToken(phone, androidId)
        val keys = mutableListOf<RemoteKeyItem>()
        val seen = mutableSetOf<String>()
        for (type in listOf("1", "2", "3")) {
            val request = SnbpsWire.jsonObject(fields("vin" to vin, "type" to type))
            val response = direct("list", "/key/biz/key/list/byVinAndType", request)
            val rows = when (val body = response.opt("body")) {
                is JSONArray -> body
                is JSONObject -> body.optJSONArray("data") ?: body.optJSONArray("list")
                    ?: body.optJSONArray("records") ?: body.optJSONArray("keyList")
                    ?: if (body.optInt("total", -1) == 0) JSONArray() else null
                else -> null
            } ?: fail("list", "云端未返回钥匙列表")
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val ids = listOfNotNull(row.text("cardId"), row.text("keyId"))
                if (ids.isEmpty()) continue
                val duplicate = ids.any { it in seen }
                seen.addAll(ids)
                if (duplicate) continue
                keys += RemoteKeyItem(
                    keyId = ids.first(),
                    deviceName = row.text("deviceName", "receiverName", "title") ?: "—",
                    statusLabel = row.text("statusLabel", "statusName", "status", "dkState", "keyStatus") ?: "—",
                    validPeriod = row.validPeriod(),
                    isCurrentDevice = row.text("deviceNo", "deviceId") == identity.serialNumber
                )
            }
        }
        return keys
    }

    private fun JSONObject.text(vararg names: String): String? = names.firstNotNullOfOrNull { name ->
        val value = opt(name)
        if (value is String || value is Number) value.toString().trim().takeIf { it.isNotBlank() } else null
    }

    private fun JSONObject.validPeriod(): String {
        fun date(value: String): String {
            val number = value.toLongOrNull() ?: return value
            val instant = when (value.length) {
                10 -> Instant.ofEpochSecond(number)
                13 -> Instant.ofEpochMilli(number)
                else -> return value
            }
            return instant.atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_LOCAL_DATE)
        }
        val start = text("validStartTime", "startTime", "validFrom", "effectiveTime", "validStartDate", "startDate")?.let(::date)
        val end = text("validEndTime", "endTime", "expireTime", "expiredTime", "validTo", "validEndDate", "endDate")?.let(::date)
        return when {
            start != null && end != null -> "$start 至 $end"
            start != null -> "$start 起"
            end != null -> "至 $end"
            else -> "—"
        }
    }

    /**
     * 走完整个开卡链路。[phone] 只在需要刷新 authToken 时用到，[androidId] 是 `/app/auth`
     * 的 `uniqueNo`；已有可用 token 时两者都可以为 null。
     */
    fun issue(vin: String, phone: String?, androidId: String?, beforeApply: () -> Unit = {}): IssuedCard {
        if (vin.length != 17) throw SnbpsProvisionException("vin", message = "VIN 长度应为 17，实际 ${vin.length}")
        emit("start vin=${maskVin(vin)} deviceId=${mask(deviceId)}")
        applySecret()
        ensureAuthToken(phone, androidId)
        val keyPair = generateKeyPair()
        val certificate = requestCertificate(keyPair)
        val issueToken = queryIssueToken(vin)
        beforeApply()
        val bizId = applyKey(vin, issueToken)
        val card = issueCard(bizId, keyPair.private, certificate)
        finishIssue(bizId, card.sessionToken)
        val vehicle = vehicleOf(vin)
        val vSeId = vehicle.vSeId.ifBlank {
            card.vSeId.takeIf { it.isNotBlank() }
                ?: fail("getByVin", "卡内与云端都没有 vSeId")
        }
        if (vehicle.bleServiceUuid.isBlank()) fail("getByVin", "云端未返回 bleServiceUuid")
        val calibration = try {
            fetchCalibration(vin, card.cardId, phone, androidId)
        } catch (_: Exception) {
            null
        }
        emit("done cardId=${card.cardId} vSeId=$vSeId ble=${vehicle.bleServiceUuid}")
        return IssuedCard(
            cardJsonWithDKey = card.cardJsonWithDKey,
            cardId = card.cardId,
            vSeId = vSeId,
            bleServiceUuid = vehicle.bleServiceUuid,
            cardJsonRaw = card.cardJsonRaw,
            refreshedAuthToken = authToken.takeIf { it != identity.authToken },
            deviceId = deviceId,
            calibrationHex = calibration.orEmpty(),
        )
    }

    // ---------------------------------------------------------------- 阶段实现

    /** s0：取签名尾部密钥。本地没有 seed 时签名串尾部为空（官方首次启动就是这条路径）。 */
    private fun applySecret() {
        val response = direct("secret", "/dispatcher/app/v1/apply/secret", "{}")
        val body = bodyOf(response) ?: fail("secret", "云端未返回 body")
        val secret = body.optString("sdkSecret")
        if (secret.isBlank()) fail("secret", "云端未返回 sdkSecret")
        sdkSecret = secret
        emit("secret: sdkSecret len=${secret.length} 过期=${body.optString("expiredTime")}")
    }

    /** s1：只有本地没有可用的 authToken 时才登录；deviceId 以云端令牌为准，变了就重新取 seed。 */
    private fun ensureAuthToken(phone: String?, androidId: String?) {
        if (authToken.isNotBlank() && !isTokenExpired(authToken)) return
        if (phone.isNullOrBlank() || androidId.isNullOrBlank()) {
            fail("auth", "缺可用 authToken 且没有手机号/ANDROID_ID 可用于登录")
        }
        val fields = fields(
            "packageName" to DK_APP_PACKAGE,
            "partnerAppUserName" to phone,
            "partnerAppUserMobile" to phone,
            "uniqueNo" to androidId,
            "sha256" to OFFICIAL_APP_CERT_SHA256,
        )
        val response = forward("auth", "/app/auth", SnbpsWire.jsonObject(fields))
        val token = bodyOf(response)?.optString("authToken").orEmpty()
        if (token.isBlank()) fail("auth", "云端未返回 authToken")
        authToken = token
        SnbpsIdentity.jwtClaim(token, "ntspUserId")?.takeIf { it.isNotBlank() }?.let { accountId = it }
        val claimedDevice = SnbpsIdentity.jwtClaim(token, "deviceId")
        emit("auth: token len=${token.length} exp=${SnbpsIdentity.jwtExpiry(token)}")
        if (!claimedDevice.isNullOrBlank() && claimedDevice != deviceId) {
            deviceId = claimedDevice
            emit("auth: deviceId 以云端令牌为准 ${mask(deviceId)}，重取 sdkSecret")
            // seed 与 deviceNo 绑定，换 deviceId 后旧 seed 作废。
            applySecret()
        }
    }

    private fun generateKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun requestCertificate(keyPair: KeyPair): String {
        val csr = SnbpsWire.csrPem(deviceId, keyPair.public, keyPair.private)
        emit("csr: RSA-2048 + PKCS#10 ${csr.length} 字符")
        val response = forward("crt", "/crt/apply", SnbpsWire.jsonObject(fields("csr" to csr)))
        val certificate = bodyOf(response)?.optString("crt").orEmpty()
        if (certificate.isBlank()) fail("crt", "云端未签发设备证书")
        emit("crt: 设备证书 ${certificate.length} 字符")
        return if (certificate.endsWith("\n")) certificate else certificate + "\n"
    }

    private fun queryIssueToken(vin: String): String {
        val body = SnbpsWire.jsonObject(fields(
            "vin" to vin,
            "cccWalletVersion" to 258,
            "digitalKeyFrameworkVersion" to 258,
        ))
        val response = direct("querySupportProto", "/key/biz/key/querySupportProto", body)
        val responseBody = bodyOf(response) ?: fail("querySupportProto", "云端未返回 body")
        val issueToken = responseBody.optString("issueToken")
        if (issueToken.isBlank()) fail("querySupportProto", "云端未返回 issueToken")
        val modelId = responseBody.optJSONArray("data")?.optJSONObject(0)?.optLong("digitalKeyModelId") ?: 0L
        emit("querySupportProto: issueToken len=${issueToken.length} modelId=$modelId")
        return issueToken
    }

    /** s5：只做新增申请。`sign` 域不含 `seriesNo`/`sign` 自身，`seriesNo` 只出现在请求体里。 */
    private fun applyKey(vin: String, issueToken: String): Long {
        val signedFields = fields(
            "keyMainFlag" to 2,
            "vin" to vin,
            "protocolCode" to "snb",
            "issueToken" to issueToken,
            "target" to "mobile",
            "title" to identity.module + "蓝牙钥匙",
            "issueAppPackageName" to DK_ISSUE_PACKAGE,
            "applyIcceFormDto" to fields(
                "iccePackageName" to DK_APP_PACKAGE,
                "icceActivity" to "",
                "icceService" to "",
            ),
        )
        val (sign, canonical) = SnbpsWire.bodySign(signedFields, sdkSecret)
        emit("apply: sign 规范串 ${canonical.length} 字符")
        val body = SnbpsWire.jsonObject(LinkedHashMap<String, Any?>(signedFields).apply {
            put("seriesNo", SnbpsWire.serialNumber())
            put("sign", sign)
        })
        val response = direct("apply", "/key/biz/key/apply", body)
        val bizId = bizIdOf(bodyOf(response) ?: fail("apply", "云端未返回 body"))
        emit("apply: bizId=$bizId")
        return bizId
    }

    private data class CardResult(
        val sessionToken: String,
        val cardJsonRaw: String,
        val cardJsonWithDKey: String,
        val cardId: String,
        val vSeId: String,
    )

    /** s6：BOF 取挑战 → sendChallengeMedia 拿四个密文 → 本地派生会话密钥解卡与 dKey。 */
    private fun issueCard(bizId: Long, privateKey: PrivateKey, certificatePem: String): CardResult {
        val certificateBase64 = Base64.getEncoder().encodeToString(certificatePem.toByteArray(Charsets.UTF_8))
        val step1 = execute(bizId, 1, "BOF", "", listOf(command(0, "sendCmCertificate", certificateBase64)))
        val step1Body = bodyOf(step1) ?: fail("execute1", "云端未返回 body")
        val sessionToken = step1Body.optString("sessionToken")
        if (sessionToken.isBlank()) fail("execute1", "云端未返回 sessionToken")
        val challenge = commandOf(step1Body, "sendChallengeServerEncrypted")
            ?: fail("execute1", "云端缺少 sendChallengeServerEncrypted")
        val obCertificate = commandOf(step1Body, "sendObCertificate")
            ?: fail("execute1", "云端缺少 sendObCertificate")
        val challengePlain = try {
            rsaDecrypt(privateKey, Base64.getDecoder().decode(challenge.optString("result")))
        } catch (failure: Exception) {
            fail("execute1", "挑战解密失败：${failure.message}")
        }
        val obKey = obPublicKey(obCertificate.optString("result"))
        val randHex = SnbpsWire.hex(ByteArray(8).also { random.nextBytes(it) })
        // 这个时间戳会随 randHex 一起加密给服务端；服务端用它复算会话密钥（不是 HTTP 头里的那个）。
        val challengeTimestamp = SnbpsWire.timestamp()
        val media = Base64.getEncoder().encodeToString(
            rsaEncrypt(obKey, (randHex + challengeTimestamp).toByteArray(Charsets.UTF_8))
        )
        emit("execute1: sessionToken len=${sessionToken.length} rand=$randHex ts=$challengeTimestamp")

        val step2 = execute(
            bizId, 2, "sendChallengeMedia", sessionToken,
            listOf(command(0, "sendEncryptedMediaData", media)),
        )
        val step2Body = bodyOf(step2) ?: fail("execute2", "云端未返回 body")
        val cardCommand = commandOf(step2Body, "sendEncryptedCardData")
            ?: fail("execute2", "云端缺少 sendEncryptedCardData")
        val cmacCommand = commandOf(step2Body, "sendCmacEncryptedData")
            ?: fail("execute2", "云端缺少 sendCmacEncryptedData")
        val randomKeyCommand = commandOf(step2Body, "sendRandomKey")
            ?: fail("execute2", "云端缺少 sendRandomKey")
        val dKeyTableCommand = commandOf(step2Body, "sendDKeyCipherTable")
            ?: fail("execute2", "云端缺少 sendDKeyCipherTable")

        val sessionKeys = SnbpsWire.sessionKeys(
            SnbpsWire.sessionHex(challengeTimestamp, deviceId, challengePlain, randHex)
        )
        val cardCipher = base64("execute2", cardCommand.optString("result"))
        val serverCmac = hexBytes("execute2", cmacCommand.optString("result"))
        verifyCardCmac(sessionKeys.cmacKey, cardCipher, serverCmac)
        val cardJsonRaw = try {
            String(aesCbcDecrypt(sessionKeys.aesKey, sessionKeys.aesIv, cardCipher), Charsets.UTF_8)
        } catch (failure: Exception) {
            fail("execute2", "卡数据 AES 解密失败：${failure.message}")
        }
        // sendRandomKey / sendDKeyCipherTable 是 hex；卡数据与 CMAC 里前者 base64、后者 hex。
        val randomKey = try {
            rsaDecrypt(privateKey, hexBytes("execute2", randomKeyCommand.optString("result")))
        } catch (failure: Exception) {
            fail("execute2", "随机密钥解密失败：${failure.message}")
        }
        val dKey = try {
            aesEcbDecrypt(randomKey, hexBytes("execute2", dKeyTableCommand.optString("result")))
        } catch (failure: Exception) {
            fail("execute2", "dKey 解密失败：${failure.message}")
        }
        val dKeyBase64 = Base64.getEncoder().encodeToString(dKey)
        val cardJsonWithDKey = try {
            SnbpsWire.mergeDKey(cardJsonRaw, dKeyBase64)
        } catch (failure: Exception) {
            fail("execute2", "卡数据不是 JSON 对象：${failure.message}")
        }
        val cardId = SnbpsWire.cardId(cardJsonRaw) ?: fail("execute2", "卡数据缺少 EF01 标识")
        val vSeId = SnbpsWire.vSeId(cardJsonRaw).orEmpty()
        emit("execute2: cardJson=${cardJsonRaw.length}B dKey=${dKeyBase64.length}B cardId=$cardId vSeId=${vSeId.ifBlank { "-" }}")
        return CardResult(sessionToken, cardJsonRaw, cardJsonWithDKey, cardId, vSeId)
    }

    /** s6 收尾：QOF 让服务端把钥匙置为有效（官方同样只发到 QOF，不发 EOF）。 */
    private fun finishIssue(bizId: Long, sessionToken: String) {
        val response = execute(
            bizId, 3, "QOF", sessionToken,
            listOf(command(1, "sendIssueKeyResult", "success")),
        )
        val body = bodyOf(response)
        emit("execute3: QOF next=${body?.optInt("nextStep") ?: "-"}/${body?.optString("nextStepCode").orEmpty()}")
    }

    private data class VehicleInfo(val vSeId: String, val bleServiceUuid: String)

    private fun vehicleOf(vin: String): VehicleInfo {
        val response = forward("getByVin", "/digital-key-service/vehicle/getByVin",
            SnbpsWire.jsonObject(fields("vin" to vin)))
        val body = bodyOf(response) ?: fail("getByVin", "云端未返回 body")
        val bleServiceUuid = body.optString("bleServiceUuid")
        val vSeId = body.optString("vSeId")
        emit("getByVin: ble=${bleServiceUuid.ifBlank { "-" }} vSeId=${vSeId.ifBlank { "-" }}")
        return VehicleInfo(vSeId, bleServiceUuid)
    }

    // ---------------------------------------------------------------- HTTP

    private fun execute(bizId: Long, step: Int, stepCode: String, sessionToken: String,
                        results: List<Map<String, Any?>>): JSONObject {
        val body = SnbpsWire.jsonObject(fields(
            "bizId" to bizId,
            "bizType" to "1",
            "currentStep" to step,
            "currentStepCode" to stepCode,
            "sessionToken" to sessionToken,
            "prevCmdResult" to results,
        ))
        return forward("execute$step", "/digital-key-service/biz/execute", body)
    }

    private fun direct(stage: String, path: String, body: String): JSONObject =
        post(stage, path, transmitted = body, signedBody = body)

    private fun forward(stage: String, innerPath: String, businessBody: String): JSONObject {
        val envelope = SnbpsWire.forwardEnvelope(innerPath, businessBody, SnbpsWire.serialNumber())
        // 外层 HTTP 签名仍然用未包装的业务 body，与实测抓包一致；日志里显示内层路径更好定位。
        return post(stage, "/dispatcher/app/v1/common/forward", transmitted = envelope,
            signedBody = businessBody, logPath = innerPath)
    }

    private fun post(stage: String, path: String, transmitted: String, signedBody: String,
                     logPath: String = path): JSONObject {
        val timestamp = SnbpsWire.timestamp()
        val headers = headers(timestamp)
        headers["x-snbps-sign"] = SnbpsWire.headerSign(timestamp, headers, signedBody, sdkSecret)
        val bytes = transmitted.toByteArray(Charsets.UTF_8)
        val started = System.currentTimeMillis()
        val connection = try {
            openConnection(path)
        } catch (failure: Exception) {
            throw SnbpsProvisionException(stage, message = "无法建立连接：${failure.message}")
        }
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = if (stage == "calibration") 2000 else 15000
            connection.readTimeout = if (stage == "calibration") 3000 else 30000
            connection.doOutput = true
            connection.setRequestProperty("User-Agent", "okhttp/5.2.1")
            connection.setFixedLengthStreamingMode(bytes.size)
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            connection.outputStream.use { it.write(bytes) }
            val httpCode = connection.responseCode
            val stream = if (httpCode in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            val elapsed = System.currentTimeMillis() - started
            val json = try {
                JSONObject(text)
            } catch (_: Exception) {
                null
            }
            val businessCode = json?.optString("code").orEmpty()
            emit("$stage ${pathTail(logPath)} http=$httpCode code=${businessCode.ifBlank { "-" }} ${elapsed}ms")
            if (httpCode !in 200..299) {
                throw SnbpsProvisionException(stage, httpCode, businessCode, "HTTP 请求失败")
            }
            if (json == null) throw SnbpsProvisionException(stage, httpCode, businessCode, "响应不是合法 JSON")
            if (businessCode != "200") {
                throw SnbpsProvisionException(stage, httpCode, businessCode,
                    json.optString("msg").ifBlank { "云端返回失败" })
            }
            return json
        } catch (failure: SnbpsProvisionException) {
            throw failure
        } catch (failure: Exception) {
            throw SnbpsProvisionException(stage, message = "网络异常 ${failure.javaClass.simpleName}: ${failure.message}")
        } finally {
            connection.disconnect()
        }
    }

    private fun headers(timestamp: String): LinkedHashMap<String, String> = linkedMapOf(
        "Content-Type" to "application/json; charset=UTF8",
        "x-snbps-app-id" to APP_ID,
        "x-dk-app-type" to "chery",
        "x-dk-client-system-os" to "Android",
        "x-dk-app-pack-name" to DK_APP_PACKAGE,
        "x-dk-app-version" to identity.appVersion,
        "x-dk-sdk-version" to DK_SDK_VERSION,
        "x-request-time" to (System.currentTimeMillis() / 1000).toString(),
        "x-serial-number" to SnbpsWire.serialNumber(),
        "x-snbps-account-id" to accountId,
        "x-snbps-vendor" to identity.vendor,
        "x-snbps-brand" to identity.brand,
        "x-snbps-module" to identity.module,
        "x-snbps-lang" to LANG,
        "x-lion-tsp-auth" to tspToken,
        "x-dk-user-platform" to "1",
        "x-snbps-timestamp" to timestamp,
        "x-snbps-app-name" to APP_NAME,
        "x-snbps-app-ver" to identity.appVersion,
        "x-snbps-device-id" to deviceId,
        "x-snbps-rom-ver" to identity.romVersion,
        "x-snbps-sdk-ver" to identity.sdkVersion,
        "x-snbps-sign-policy" to "sha256",
        "x-snbps-wallet-ver" to walletVersion,
    ).apply {
        if (authToken.isNotBlank()) put("x-snbps-auth-token", authToken)
    }

    // ---------------------------------------------------------------- 解密 / 解析

    private fun rsaDecrypt(privateKey: PrivateKey, data: ByteArray): ByteArray =
        Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
            init(Cipher.DECRYPT_MODE, privateKey)
            doFinal(data)
        }

    private fun rsaEncrypt(publicKey: PublicKey, data: ByteArray): ByteArray =
        Cipher.getInstance("RSA/ECB/PKCS1Padding").run {
            init(Cipher.ENCRYPT_MODE, publicKey)
            doFinal(data)
        }

    private fun aesCbcDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(data)
        }

    private fun aesEcbDecrypt(key: ByteArray, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/ECB/PKCS5Padding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            doFinal(data)
        }

    /** `sendObCertificate.result` 是双层 base64（外层 base64 里再套一层 DER 的 base64 文本）。 */
    private fun obPublicKey(result: String): PublicKey {
        val der = try {
            val inner = Base64.getDecoder().decode(result).toString(Charsets.UTF_8)
            Base64.getDecoder().decode(inner)
        } catch (failure: Exception) {
            fail("execute1", "OB 证书不是双层 base64：${failure.message}")
        }
        val certificate = try {
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der))
        } catch (failure: Exception) {
            fail("execute1", "OB 证书解析失败：${failure.message}")
        }
        return certificate.publicKey
    }

    private fun base64(stage: String, value: String): ByteArray = try {
        Base64.getDecoder().decode(value)
    } catch (failure: Exception) {
        fail(stage, "字段不是合法 base64：${failure.message}")
    }

    private fun hexBytes(stage: String, value: String): ByteArray = try {
        SnbpsWire.unhex(value)
    } catch (failure: Exception) {
        fail(stage, "字段不是合法 hex：${failure.message}")
    }

    private fun bizIdOf(body: JSONObject): Long {
        val raw: Any = body.opt("bizId") ?: body.opt("bizIdStr")
            ?: fail("apply", "云端未返回业务号")
        val value = when (raw) {
            is Number -> raw.toLong()
            is String -> raw.toLongOrNull()
            else -> null
        }
        return value?.takeIf { it > 0 } ?: fail("apply", "业务号格式异常：$raw")
    }

    private fun bodyOf(json: JSONObject): JSONObject? = (json.opt("body") as? JSONObject)

    private fun commandOf(body: JSONObject, code: String): JSONObject? {
        val commands = body.optJSONArray("commands") ?: return null
        for (index in 0 until commands.length()) {
            val command = commands.optJSONObject(index) ?: continue
            if (command.optString("code") == code) return command
        }
        return null
    }

    private fun command(cmdType: Int, code: String, result: String): Map<String, Any?> =
        fields("checker" to "", "cmdType" to cmdType, "code" to code, "index" to 0, "result" to result)

    private fun fields(vararg pairs: Pair<String, Any?>): LinkedHashMap<String, Any?> = linkedMapOf(*pairs)

    private fun fail(stage: String, message: String): Nothing = throw SnbpsProvisionException(stage, message = message)

    private fun normalizeTsp(raw: String): String = when {
        raw.isBlank() -> ""
        raw.startsWith("NTSP") -> raw
        else -> "NTSP$raw"
    }

    private fun isTokenExpired(token: String): Boolean =
        SnbpsIdentity.jwtExpiry(token)?.let { it * 1000 <= System.currentTimeMillis() } ?: false

    private fun emit(message: String) {
        log?.invoke(message)
    }

    private fun pathTail(path: String): String = path.trim('/').split('/').takeLast(2).joinToString("/")

    private fun mask(value: String): String = if (value.length <= 8) value else value.take(8) + "…"

    private fun maskVin(vin: String): String = vin.take(3) + "****" + vin.takeLast(4)
}

internal fun verifyCardCmac(key: ByteArray, cipher: ByteArray, received: ByteArray) {
    val expected = SnbpsWire.aesCmac(key, SnbpsWire.sha256(cipher))
    if (!java.security.MessageDigest.isEqual(expected, received)) {
        throw SnbpsProvisionException("execute2", message = "卡数据 CMAC 校验失败")
    }
}
