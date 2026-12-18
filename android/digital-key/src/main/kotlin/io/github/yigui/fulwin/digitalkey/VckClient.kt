package io.github.yigui.fulwin.digitalkey

import android.os.Build
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.RSAKeyGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class VckResult(val http: Int, val body: String) {
    val json: JSONObject? get() = try { JSONObject(body) } catch (_: Throwable) { null }
    val code: Int get() = json?.optInt("code", -1) ?: -1
    val ok: Boolean get() = http in 200..299 && code == 0
    override fun toString() = "VckResult(http=$http code=$code)"
}

internal data class VckIdentity(
    val sdkToken: String,
    val userId: String,
    val phone: String,
    val deviceId: String,
    val brand: String = Build.BRAND,
    val model: String = Build.MODEL,
    val system: String = Build.VERSION.RELEASE,
)

/**
 * Ingeek (银基) TrustLink device registration client.
 * Wire format recovered from the official app: AES-128-CBC/PKCS7 with a fixed SDK constant and a
 * zero IV, wrapped in {"operation","parameters","publicData"} over the DKtrans endpoint.
 */
internal class VckClient(private val identity: VckIdentity) {
    private companion object {
        const val ENDPOINT = "https://cloudrivechery.mychery.com/cheryAppData/DKtrans/business"
        val PARAM_KEY = "1234567887654321".toByteArray(Charsets.US_ASCII)
        const val APP_ID = "9b1668a095ad05c7"
        const val TA_UUID = "AABBCCDDAABBCCDDEEFF200000000020"
        const val APP_SESSION = "0000"
        const val COMPANY_ID = "1"
        const val SDK_VERSION = "3.0.9"
    }

    fun registerDevice(keyPair: KeyPair): VckResult {
        val spki = keyPair.public.encoded
        val pem = Base64.encodeToString(spki, Base64.NO_WRAP or Base64.NO_PADDING)
            .chunked(64).joinToString("\n", postfix = "\n")
        val sign = sha1Hex(spki)
        val payload = JSONObject()
            .put("brand", identity.brand)
            .put("deviceId", identity.deviceId)
            .put("mobileNo", identity.phone)
            .put("model", identity.model)
            .put("sign", sign)
            .put("system", identity.system)
            .put("taUUID", TA_UUID)
            .put("teeUUID", pem)
            .put("userid", identity.userId)
            .toString()
        return call("00", payload.toByteArray(Charsets.UTF_8))
    }

    fun queryApp(): VckResult =
        call("110", JSONObject().put("appId", APP_ID).toString().toByteArray(Charsets.UTF_8))

    fun ping(): VckResult = call("102", ByteArray(0))

    private fun call(operation: String, clear: ByteArray): VckResult {
        val bodyText = JSONObject()
            .put("operation", operation)
            .put("parameters", hex(encrypt(clear)))
            .toString()
        val conn = URI(ENDPOINT).toURL().openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Service-Type", "vck.service")
            conn.setRequestProperty("User-Agent", "vck.product.1.0")
            conn.setRequestProperty("App-Token", identity.sdkToken)
            conn.setRequestProperty("AppId", APP_ID)
            conn.setRequestProperty("CompanyId", COMPANY_ID)
            conn.setRequestProperty("App-Session", APP_SESSION)
            conn.setRequestProperty("Cookie", "userid=${identity.userId}; usersig=${identity.sdkToken}")
            conn.setRequestProperty("X-Ingeek-UserId", identity.userId)
            conn.setRequestProperty("X-Ingeek-DeviceId", identity.deviceId)
            conn.setRequestProperty("X-Ingeek-Date", "0")
            conn.setRequestProperty("X-Ingeek-Color", "orange")
            conn.setRequestProperty("X-Ingeek-SDK-Version", SDK_VERSION)
            conn.setRequestProperty("Signature", "0")
            val bytes = bodyText.toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            Log.i("VckProbe", "op=$operation http=$code body=${text.take(300)}")
            return VckResult(code, text.take(4096))
        } finally {
            conn.disconnect()
        }
    }

    private fun encrypt(clear: ByteArray): ByteArray {
        val pad = 16 - clear.size % 16
        val padded = clear + ByteArray(pad) { pad.toByte() }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(PARAM_KEY, "AES"), IvParameterSpec(ByteArray(16)))
        return cipher.doFinal(padded)
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun sha1Hex(bytes: ByteArray) =
        java.security.MessageDigest.getInstance("SHA-1").digest(bytes)
            .joinToString("") { "%02X".format(it) }
}

/** Android Keystore RSA identity used as the VCK device key (teeUUID). */
internal object VckDeviceKey {
    private const val ALIAS = "wristlink.vck.device.v1"

    fun obtain(): KeyPair {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry
        if (existing != null) return KeyPair(existing.certificate.publicKey, existing.privateKey)
        val generator = KeyPairGenerator.getInstance(
            android.security.keystore.KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore"
        )
        generator.initialize(
            android.security.keystore.KeyGenParameterSpec.Builder(
                ALIAS,
                android.security.keystore.KeyProperties.PURPOSE_SIGN or
                    android.security.keystore.KeyProperties.PURPOSE_VERIFY
            ).setKeySize(2048).setDigests(android.security.keystore.KeyProperties.DIGEST_SHA256)
                .setSignaturePaddings(android.security.keystore.KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .build()
        )
        return generator.generateKeyPair()
    }
}
