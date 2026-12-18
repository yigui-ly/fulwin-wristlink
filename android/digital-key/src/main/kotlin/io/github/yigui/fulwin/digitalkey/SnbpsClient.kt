package io.github.yigui.fulwin.digitalkey

import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

internal class SnbpsResult(val code: Int, val body: String) {
    val json: JSONObject? get() = try { JSONObject(body) } catch (_: Throwable) { null }
    val ok: Boolean get() = code in 200..299 && json?.optString("code") == "200"
}

/**
 * Identity used by the SNBPS digital-key gateway. [authToken] is the ES256 device token the official
 * app receives at SNB device binding; it is bearer-style and expires, so it is provisioned locally.
 */
internal data class SnbpsIdentity(
    val authToken: String,
    val tspToken: String,
    val serialNumber: String,
    val accountId: String = jwtClaim(authToken, "ntspUserId").orEmpty(),
    val deviceId: String = jwtClaim(authToken, "deviceId").orEmpty(),
    val vendor: String = Build.BRAND,
    val brand: String = Build.BRAND,
    val module: String = Build.MODEL,
    val romVersion: String = "Android ${Build.VERSION.RELEASE}",
    val appVersion: String = "3.8.7",
    val sdkVersion: String = "2.0.0",
    val walletVersion: String = "0",
) {
    companion object {
        fun jwtClaim(token: String, name: String): String? = try {
            val payload = token.split('.').getOrNull(1) ?: return null
            val json = String(Base64.getUrlDecoder().decode(payload), Charsets.UTF_8)
            JSONObject(json).optString(name).takeIf { it.isNotBlank() }
        } catch (_: Throwable) { null }

        fun jwtExpiry(token: String): Long? = jwtClaim(token, "exp")?.toLongOrNull()
    }
}

/**
 * Read-only SNBPS client for the official Chery digital-key gateway.
 * Only capability and list queries are implemented; nothing here applies for or replaces a key.
 *
 * 注意（2026-12-14 实测）：本客户端**不带 `x-snbps-sign`**，服务端会回 200 但业务数据为空，
 * 例如 `querySupportProto` 的 `total=0`/`targetList=[]`。这**不代表账号没有开卡资格**——
 * 带签名的请求在同样身份下返回 `total=1` 与三条 targetList。需要真实数据请用 [SnbpsProvisioner]。
 */
internal class SnbpsClient(private val identity: SnbpsIdentity) {
    private companion object {
        const val BASE = "https://terminal-dk-lioncloud.mychery.com"
        const val APP_ID = "digital_key_xs_xsy"
        const val APP_NAME = "chery"
    }

    fun querySupportProto(vin: String): SnbpsResult =
        post("/key/biz/key/querySupportProto", JSONObject().put("vin", vin).toString())

    fun listByVinAndType(vin: String, type: String = "1"): SnbpsResult =
        post("/key/biz/key/list/byVinAndType", JSONObject().put("vin", vin).put("type", type).toString())

    /**
     * Device bootstrap endpoint: needs no x-snbps-auth-token and mints an sdkSecret for whatever
     * x-snbps-device-id the client claims. Used here to learn whether a new device can self-enrol.
     */
    fun applySecret(vin: String? = null): SnbpsResult {
        val body = JSONObject()
        if (!vin.isNullOrBlank()) body.put("vin", vin)
        return post("/dispatcher/app/v1/apply/secret", body.toString(), requireAuthToken = false)
    }

    private fun post(path: String, bodyText: String, requireAuthToken: Boolean = true): SnbpsResult {
        val body = bodyText.toByteArray(Charsets.UTF_8)
        val conn = URI(BASE + path).toURL().openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF8")
            conn.setRequestProperty("User-Agent", "okhttp/5.2.1")
            conn.setRequestProperty("x-snbps-app-id", APP_ID)
            conn.setRequestProperty("x-snbps-app-name", APP_NAME)
            conn.setRequestProperty("x-snbps-app-ver", identity.appVersion)
            conn.setRequestProperty("x-snbps-sdk-ver", identity.sdkVersion)
            conn.setRequestProperty("x-snbps-sign-policy", "sha256")
            conn.setRequestProperty("x-snbps-wallet-ver", identity.walletVersion)
            conn.setRequestProperty("x-snbps-device-id", identity.deviceId)
            conn.setRequestProperty("x-snbps-account-id", identity.accountId)
            conn.setRequestProperty("x-serial-number", identity.serialNumber)
            conn.setRequestProperty("x-snbps-vendor", identity.vendor)
            conn.setRequestProperty("x-snbps-brand", identity.brand)
            conn.setRequestProperty("x-snbps-module", identity.module)
            conn.setRequestProperty("x-snbps-rom-ver", identity.romVersion)
            conn.setRequestProperty("x-snbps-lang", "zh-CN")
            conn.setRequestProperty("x-dk-user-platform", "1")
            conn.setRequestProperty("x-snbps-timestamp",
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date()))
            conn.setRequestProperty("x-lion-tsp-auth", identity.tspToken)
            if (requireAuthToken) conn.setRequestProperty("x-snbps-auth-token", identity.authToken)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            return SnbpsResult(code, text.take(4096))
        } finally {
            conn.disconnect()
        }
    }
}
