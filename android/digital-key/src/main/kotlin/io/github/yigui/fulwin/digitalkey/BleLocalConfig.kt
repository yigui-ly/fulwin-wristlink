package io.github.yigui.fulwin.digitalkey

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Base64
import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec

internal fun InputStream.readBounded(limit: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(count <= limit - output.size())
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

internal class BleLocalConfig private constructor(
    val endpoint: URI, val vin: String, val appId: String, val companyId: String,
    val fingerprint: String, val parameterKey: ByteArray, val expiresAtSeconds: Long,
    val issuerPublicKey: PublicKey?
) {
    val summary get() = "已配置 · " + mask(endpoint.host, 3)
    override fun toString() = summary

    internal fun withVin(value: String) = BleLocalConfig(
        endpoint, value, appId, companyId, fingerprint, parameterKey, expiresAtSeconds, issuerPublicKey)

    companion object {
        internal val vinPattern = Regex("[A-HJ-NPR-Z0-9]{17}")
        fun parse(json: JSONObject, now: Long): BleLocalConfig {
            fun field(name: String) = (json.get(name) as? String)?.takeIf { it.isNotBlank() } ?: error("Invalid field")
            require(json.getInt("v") == 1)
            val base = URI(field("apiBase"))
            val path = URI(field("apiPath"))
            require(base.scheme.equals("https", true) && !base.host.isNullOrBlank() && base.rawUserInfo == null &&
                base.rawQuery == null && base.rawFragment == null && base.port in -1..65535 && base.port != 0)
            require(!path.isAbsolute && path.rawAuthority == null && path.rawQuery == null && path.rawFragment == null &&
                path.rawPath.startsWith("/") && !path.rawPath.startsWith("//") && path.normalize() == path)
            require(listOf(base, path).all { uri ->
                uri.path.split('/').none { it == "." || it == ".." } &&
                    uri.path.none { it == '\\' || it.isISOControl() }
            })
            val endpoint = URI(base.toASCIIString().trimEnd('/') + path.toASCIIString())
            val vin = field("vin")
            val appId = field("appId")
            val company = field("companyId")
            val fingerprint = field("dkFingerprint")
            val key = Base64.getDecoder().decode(field("dkParamKey"))
            val expiry = json.getLong("exp")
            require(vinPattern.matches(vin) && expiry > now && key.size == 16)
            require(listOf(appId, company).all { validHeader(it, 256) } && fingerprint.matches(Regex("[0-9a-fA-F]{40}")))
            val issuer = if (json.has("issuerPublicKeySpki")) {
                val encoded = field("issuerPublicKeySpki")
                require(encoded.length <= 4096)
                val spec = X509EncodedKeySpec(Base64.getDecoder().decode(encoded))
                listOf("RSA", "EC").firstNotNullOfOrNull { algorithm ->
                    runCatching { KeyFactory.getInstance(algorithm).generatePublic(spec) }.getOrNull()
                } ?: error("Invalid issuer public key")
            } else null
            return BleLocalConfig(endpoint, vin, appId, company, fingerprint, key, expiry, issuer)
        }
    }
}

internal fun validHeader(value: String, limit: Int) = value.length in 1..limit && value.all { it.code in 33..126 }

/** Only validated configuration fields can enter the encrypted cache. Login credentials are excluded. */
internal class BleLocalConfigStore(
    private val directory: () -> File?, private val cached: () -> String?,
    private val cache: (String) -> Unit, private val now: () -> Long = { System.currentTimeMillis() / 1000 }
) {
    constructor(context: Context, vault: DigitalKeyVault) : this(
        { context.getExternalFilesDir("config") }, vault::cachedConfig, vault::cacheConfig)

    fun load(): BleLocalConfig? {
        val file = directory()?.resolve("ble-local-config.json")
        val imported = file != null && file.exists()
        val source = if (imported) file!!.inputStream().use { it.readBounded(32 * 1024).toString(Charsets.UTF_8) }
                     else cached() ?: return null
        val raw = JSONObject(source)
        val config = BleLocalConfig.parse(raw, now())
        if (imported) {
            val clean = JSONObject()
            for (name in listOf("v", "apiBase", "apiPath", "vin", "appId", "companyId", "dkFingerprint", "dkParamKey", "exp")) {
                clean.put(name, raw.get(name))
            }
            if (raw.has("issuerPublicKeySpki")) clean.put("issuerPublicKeySpki", raw.getString("issuerPublicKeySpki"))
            cache(clean.toString())
        }
        return config
    }
}
