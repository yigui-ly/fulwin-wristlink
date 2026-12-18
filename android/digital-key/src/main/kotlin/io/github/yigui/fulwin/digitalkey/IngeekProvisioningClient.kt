package io.github.yigui.fulwin.digitalkey

import org.json.JSONObject
import java.net.URI
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection

/** Authorization issued for this watch by an initialized provider. Keep only in memory. */
class InitializedStatusSession(
    internal val endpoint: URI, internal val appId: String, internal val userId: String,
    internal val deviceId: String, authorization: String
) {
    internal var authorization = authorization
        private set
    init { require(validAuthorization(deviceId, 256) && validAuthorization(authorization, 8192)) }
    internal fun rotate(value: String) { require(validAuthorization(value, 8192)); authorization = value }
    override fun toString() = "InitializedStatusSession([redacted])"
}

internal class StatusCredentials(val phone: String?, val sdkToken: String?, val userId: String?,
                                 val accessToken: String? = null) {
    fun missing(): String? = when {
        phone?.matches(Regex("[0-9]{11}")) != true -> "缺少有效手机号"
        !cookieValue(sdkToken) -> "缺少有效 SDK 登录凭据"
        !cookieValue(userId) -> "缺少有效用户标识"
        else -> null
    }
    private fun cookieValue(v: String?) = v != null && validHeader(v, 8192) && v.none { it in ";,\\\"" }
    override fun toString() = "StatusCredentials([redacted])"
}

internal class StatusHttpResult(val code: Int, val authorization: String?, val body: ByteArray)
internal fun interface HTTPTransport {
    fun post(endpoint: URI, headers: Map<String, String>, body: ByteArray): StatusHttpResult
}

private object StatusHttpsTransport : HTTPTransport {
    override fun post(endpoint: URI, headers: Map<String, String>, body: ByteArray): StatusHttpResult {
        val conn = endpoint.toURL().openConnection() as HttpsURLConnection
        try {
            conn.requestMethod = "POST"
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.connectTimeout = 20000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            headers.forEach { (key, value) -> conn.setRequestProperty(key, value) }
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val body = if (code == 200) conn.inputStream.use { it.readBounded(131072) }
                       else conn.errorStream?.use { it.readBounded(8192) } ?: byteArrayOf()
            return StatusHttpResult(code, conn.getHeaderField("Authorization"), body)
        } finally { conn.disconnect() }
    }
}

private const val TA_MARKER = "AABBCCDDAABBCCDDEEFF200000000020"

/** Header values may contain spaces (for example "Bearer ..."), but never CR/LF. */
private fun validAuthorization(value: String, limit: Int) =
    value.isNotEmpty() && value.length <= limit && value.none { it == '\r' || it == '\n' }

/** Read-only operation 35 and one-shot operation 00. No key download or vehicle control. */
internal class IngeekProvisioningClient(private val transport: HTTPTransport = StatusHttpsTransport) {
    /** Constructs an offline draft for an existing family grant. Sending it requires separate review of the original key. */
    fun buildSharedKeyLoadDraft(grantedKeyId: String, authCode: String, deviceId: String, taUUID: String,
                                teeUUID: String, system: String, model: String, brand: String,
                                protect: (ByteArray) -> String): ByteArray {
        val fields = mapOf("keyId" to grantedKeyId, "deviceId" to deviceId, "taUUID" to taUUID,
            "teeUUID" to teeUUID, "system" to system, "model" to model, "brand" to brand)
        require((fields.values + authCode).all { it.isNotBlank() && it.toByteArray().size <= 1024 })
        val clear = JSONObject(fields).toString().toByteArray()
        val protected = try {
            protect(clear).also { require(it.isNotEmpty() && it.toByteArray().size <= 32768 && !it.toByteArray().contentEquals(clear)) }
        } finally { clear.fill(0) }
        val publicData = JSONObject().put("keyId", grantedKeyId).put("authCode", authCode)
        return JSONObject().put("operation", "20").put("parameters", protected).put("publicData", publicData).toString().toByteArray()
    }

    /** Operation 00: registers this watch identity with the provider and returns the session authorization. */
    fun initialize(config: BleLocalConfig, deviceId: String, teeUUID: String, credentials: StatusCredentials,
                   system: String, model: String, brand: String, authMode: Int = 0): InitializedStatusSession {
        require(credentials.missing() == null)
        require(config.expiresAtSeconds > System.currentTimeMillis() / 1000)
        require(config.endpoint.scheme.equals("https", true))
        require(validHeader(deviceId, 256) && validHeader(teeUUID, 4096))
        require(listOf(system, model, brand).all { validHeader(it, 256) })
        val fields = JSONObject()
            .put("deviceId", deviceId).put("taUUID", TA_MARKER).put("teeUUID", teeUUID)
            .put("system", system).put("model", model).put("brand", brand)
            .put("userid", credentials.userId).put("mobileNo", credentials.phone)
            .put("sign", config.fingerprint)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(config.parameterKey, "AES"), IvParameterSpec(ByteArray(16)))
        val protected = cipher.doFinal(fields.toString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        val publicData = JSONObject().put("userid", credentials.userId).put("mobileNo", credentials.phone)
        val body = JSONObject().put("operation", "00").put("parameters", protected)
            .put("publicData", publicData).toString().toByteArray(Charsets.UTF_8)
        val response = transport.post(config.endpoint, headers(config, credentials, deviceId, null, authMode), body)
        require(response.code == 200) { "HTTP ${response.code}: ${response.body.toString(Charsets.UTF_8).take(300)}" }
        require(response.body.size <= 131072) { "响应过大" }
        val envelope = JSONObject(response.body.toString(Charsets.UTF_8))
        val business = envelope.get("code").toString().toIntOrNull()
        require(business == 0) { "业务码 $business" }
        val authorization = response.authorization?.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("服务端未返回会话")
        if (!validAuthorization(authorization, 8192)) {
            throw IllegalStateException("Authorization 格式无效，长度 ${authorization.length}")
        }
        return InitializedStatusSession(config.endpoint, config.appId, credentials.userId!!, deviceId, authorization)
    }

    fun queryStatus(config: BleLocalConfig, vin: String, deviceId: String, credentials: StatusCredentials,
                    session: InitializedStatusSession): Int {
        require(credentials.missing() == null && config.expiresAtSeconds > System.currentTimeMillis() / 1000)
        require(config.vin == vin && config.endpoint == session.endpoint && config.appId == session.appId &&
            credentials.userId == session.userId && deviceId == session.deviceId)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        val key = SecretKeySpec(config.parameterKey, "AES")
        val iv = IvParameterSpec(ByteArray(16))
        cipher.init(Cipher.ENCRYPT_MODE, key, iv)
        val clear = JSONObject().put("vin", vin).toString().toByteArray()
        val protected = cipher.doFinal(clear).joinToString("") { "%02x".format(it) }
        val body = JSONObject().put("operation", "35").put("parameters", protected).toString().toByteArray()
        val response = transport.post(config.endpoint, headers(config, credentials, deviceId, session.authorization, 0), body)
        response.authorization?.takeIf { it.isNotEmpty() }?.let(session::rotate)
        require(response.code == 200) { "HTTP ${response.code}: ${response.body.toString(Charsets.UTF_8).take(300)}" }
        require(response.body.size <= 131072) { "响应过大" }
        val envelope = JSONObject(response.body.toString(Charsets.UTF_8))
        val business = envelope.get("code").toString().toIntOrNull()
        require(business == 0) { "业务码 $business" }
        val hex = envelope.getJSONObject("data").get("resData") as String
        require(hex.length in 32..32768 && hex.length % 32 == 0 && hex.matches(Regex("[a-fA-F0-9]+")))
        cipher.init(Cipher.DECRYPT_MODE, key, iv)
        val payload = JSONObject(cipher.doFinal(ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }).toString(Charsets.UTF_8))
        require(!payload.has("vin") || payload.get("vin") == vin)
        require(!payload.has("userid") || payload.get("userid").toString() == session.userId)
        return payload.get("status").toString().toInt()
    }

    private fun headers(config: BleLocalConfig, credentials: StatusCredentials, deviceId: String,
                        authorization: String?, authMode: Int): Map<String, String> {
        val now = System.currentTimeMillis()
        val id = credentials.userId!!
        val result = mutableMapOf(
            "Content-Type" to "application/json", "Service-Type" to "vck.service",
            "User-Agent" to "vck.product.1.0", "App-Token" to credentials.sdkToken!!,
            "CompanyId" to config.companyId, "App-Session" to "0000", "AppId" to config.appId,
            "Cookie" to "userid=$id; usersig=${credentials.sdkToken}",
            "X-Ingeek-RootId" to "default$now-$id-${now / 3600000}-${java.util.concurrent.ThreadLocalRandom.current().nextInt(100)}",
            "X-Ingeek-UserId" to id, "X-Ingeek-DeviceId" to deviceId, "X-Ingeek-Date" to "0",
            "X-Ingeek-Color" to "orange", "Nonce" to "0", "Signature" to "0", "X-Ingeek-SDK-Version" to "3.0.9"
        )
        if (authorization != null) {
            result["Authorization"] = authorization
            return result
        }
        val sdk = credentials.sdkToken
        val access = credentials.accessToken
        when (authMode) {
            0 -> if (access != null && validHeader(access, 8192)) {
                result["access_token"] = access
                result["Authorization"] = "Bearer $access"
            }
            1 -> if (sdk != null && validHeader(sdk, 8192)) result["Authorization"] = "Bearer $sdk"
            2 -> if (sdk != null && validHeader(sdk, 8192)) result["Authorization"] = sdk
            3 -> if (sdk != null && validHeader(sdk, 8192)) result["access_token"] = sdk
            else -> {}
        }
        return result
    }
}
