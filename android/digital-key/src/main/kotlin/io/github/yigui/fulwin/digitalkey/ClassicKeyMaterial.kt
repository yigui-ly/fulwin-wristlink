package io.github.yigui.fulwin.digitalkey

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.PublicKey
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.interfaces.RSAPublicKey
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec
import java.util.UUID

/** A provider verifies the exact carrier with the watch's retained identity, including the
 * authenticated material's VIN, recipient, integrity and usage period. Only wrapped bytes are stored. */
fun interface ClassicMaterialVerifier {
    fun verify(carrier: ByteArray, issuerKey: PublicKey?): ClassicMaterialClaims
}

class ClassicMaterialClaims(
    val vin: String, val accountPhone: String, val deviceId: String, val recipientFingerprint: String,
    val keyId: String, val validFromMs: Long, val expiresMs: Long, val issuerVerified: Boolean
)

internal class ImportRejected(val reason: String) : Exception(reason)

internal class ValidatedKeyMaterial(
    val vehicle: BleVehicleContext, val claims: ClassicMaterialClaims, val carrier: ByteArray
)

internal class ClassicKeyMaterialImporter(
    private val directory: () -> File?,
    private val verifier: ClassicMaterialVerifier?,
    private val save: (ValidatedKeyMaterial) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val recipient: () -> KeyPair? = ::retainedRecipient
) {
    private companion object { val lock = Any() }

    fun import(vehicle: BleVehicleContext?, phone: String?, deviceId: String?, config: BleLocalConfig?): String? =
        synchronized(lock) { importFile(vehicle, phone, deviceId, config) }

    private fun importFile(vehicle: BleVehicleContext?, phone: String?, deviceId: String?, config: BleLocalConfig?): String? {
        val file = directory()?.resolve("key-material-import.json") ?: return null
        val incoming = file.toPath()
        val staged = incoming.resolveSibling(".key-material-import.pending")
        val path = if (Files.exists(staged, LinkOption.NOFOLLOW_LINKS)) staged else incoming
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null
        fun checkInput(ok: Boolean, message: String) { if (!ok) throw ImportRejected(message) }
        checkInput(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS), "材料导入路径不是普通文件")
        val target = vehicle ?: throw ImportRejected("请先选择导入材料的车辆")
        checkInput(config == null || config.vin == target.vin, "领钥配置与导入车辆不匹配")
        val issuer = config?.issuerPublicKey
        checkInput(target.accountScope != WatchDigitalKeyController.DEMO_ACCOUNT_SCOPE, "演示账号无法导入钥匙")
        checkInput(phone != null, "缺少当前受邀账号手机号")
        checkInput(deviceId != null, "无法读取本表设备标识")
        val bytes = try {
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readBounded(16384) }
        } catch (_: IllegalArgumentException) { throw ImportRejected("材料超过 16 KiB") }
        try {
            val obj = try { JSONObject(bytes.toString(Charsets.UTF_8)) }
                catch (_: Exception) { throw ImportRejected("材料 JSON 无效") }
            checkInput(obj.opt("version") == 1, "材料版本不受支持")
            val downloaded = obj.opt("downloadedAt") as? String
            checkInput(downloaded != null && downloaded.toByteArray().size <= 80, "材料下载时间字段无效")
            val vin = obj.opt("vin")
            checkInput(vin is String && BleLocalConfig.vinPattern.matches(vin) && vin == target.vin, "材料 VIN 与当前车辆不匹配")
            checkInput(phone!!.matches(Regex("[0-9]{11}")) && obj.opt("accountPhone") == phone, "材料账号与当前登录账号不匹配")
            val uuid = runCatching { UUID.fromString(deviceId).toString() }.getOrNull()
            checkInput(uuid != null && uuid.equals(deviceId, true) && deviceId.equals(obj.opt("targetDeviceID") as? String, true),
                "材料接收设备与本表不匹配")
            val fingerprint = obj.opt("targetFingerprint") as? String ?: ""
            checkInput(fingerprint.matches(Regex("[0-9a-fA-F]{64}")), "材料接收公钥指纹无效")
            val payload = obj.optJSONObject("payload") ?: throw ImportRejected("缺少材料载荷")
            fun hex(name: String, range: IntRange): String {
                val value = payload.opt(name) as? String ?: throw ImportRejected("材料载荷字段缺失")
                checkInput(value.length in range && value.length % 2 == 0 &&
                    value.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }, "材料载荷编码或长度无效")
                return value
            }
            val info = hex("vckInfo", 294..294)
            val number = phone.toByteArray().joinToString("") { "%02x".format(it) }
            checkInput(info.regionMatches(238, number, 0, number.length, true), "载荷中的账号与受邀账号不匹配")
            hex("df", 0..722)
            val packet = hex("encKey", 30..8222).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val envelope = parseClassicEnvelope(packet)
            val pair = recipient() ?: throw ImportRejected("缺少本表已登记的接收密钥")
            envelope.verifyRecipient(pair, fingerprint)
            val provider = verifier ?: throw ImportRejected("接收方信封完整性校验通过，缺少可验证的钥匙起止时间")
            val copy = bytes.copyOf()
            val claims = try { provider.verify(copy, issuer) }
                catch (_: Exception) { throw ImportRejected("材料校验器拒绝载荷") }
                finally { copy.fill(0) }
            checkInput(claims.vin == vin && claims.accountPhone == phone && claims.deviceId.equals(deviceId, true) &&
                claims.recipientFingerprint.equals(fingerprint, true), "已校验载荷与目标身份不匹配")
            checkInput(claims.keyId.isNotBlank() && claims.validFromMs >= 0 && claims.expiresMs > claims.validFromMs,
                "缺少有效的钥匙标识或授权起止时间")
            val time = now()
            checkInput(time >= claims.validFromMs, "钥匙尚未生效")
            checkInput(time < claims.expiresMs, "钥匙已过期")
            checkInput(issuer == null || claims.issuerVerified, "指定的签发公钥未通过验签")
            if (path == incoming) Files.move(incoming, staged, ATOMIC_MOVE)
            val stagedBytes = Files.newInputStream(staged, LinkOption.NOFOLLOW_LINKS).use { it.readBounded(16384) }
            try {
                checkInput(stagedBytes.contentEquals(bytes), "导入期间文件已更换，请重新校验")
                save(ValidatedKeyMaterial(target, claims, bytes))
            } finally { stagedBytes.fill(0) }
            val trust = if (claims.issuerVerified) "签发链已验签" else "签发链未验签"
            return if (staged.toFile().delete()) "材料已入仓并删除导入文件，$trust"
                   else "材料已入仓，暂存文件待清理，$trust"
        } finally { bytes.fill(0) }
    }
}

// Parse the v1 wrapped-key header and bounded DER container. The device provider
// verifies the authenticated description and ciphertext with the retained recipient key.
private fun parseClassicEnvelope(packet: ByteArray): ClassicWrappedEnvelope {
    fun byte(index: Int) = packet[index].toInt() and 255
    fun valid(ok: Boolean) { if (!ok) throw ImportRejected("材料密钥信封格式无效") }
    val bits = byte(10) * 256 + byte(11)
    valid(bits == 128 || bits == 256)
    valid(byte(12) == 1 && byte(13) * 256 + byte(14) == packet.size - 15)
    var pos = 15
    fun endOf(tag: Int, limit: Int): Int {
        valid(limit - pos >= 2 && byte(pos++) == tag)
        var size = byte(pos++)
        if (size >= 128) {
            val count = size - 128
            valid(count in 1..2 && count <= limit - pos && byte(pos) != 0)
            size = 0
            repeat(count) { size = size * 256 + byte(pos++) }
            valid(size >= 128)
        }
        valid(size <= limit - pos)
        return pos + size
    }
    fun field(tag: Int, limit: Int, lengths: IntRange): ByteArray {
        val end = endOf(tag, limit)
        valid(end - pos in lengths)
        val data = packet.copyOfRange(pos, end)
        pos = end
        return data
    }
    fun integer(expected: Int, limit: Int) {
        val end = endOf(2, limit)
        valid(end == pos + 1 && byte(pos++) == expected)
    }
    val end = endOf(0x30, packet.size)
    valid(end == packet.size)
    integer(0, end)
    val transport = field(4, end, 1..1024)
    val iv = field(4, end, 12..12)
    val startDescription = pos
    val description = endOf(0x30, end)
    integer(3, description)
    field(0x30, description, 0..4096)
    valid(pos == description)
    val ciphertext = field(4, end, bits / 8..bits / 8)
    val tag = field(4, end, 16..16)
    valid(pos == end)
    return ClassicWrappedEnvelope(transport, iv, packet.copyOfRange(startDescription, description), ciphertext + tag)
}

private const val RECIPIENT_ALIAS = "wristlink.digitalkey.recipient.v1"

/** Returns this installation's SPKI for authorized registration. Repeated calls retain the identity. */
@Synchronized fun classicRecipientPublicKeyForEnrollment(): PublicKey {
    retainedRecipient()?.let { return it.public }
    val keys = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
    keys.initialize(KeyGenParameterSpec.Builder(RECIPIENT_ALIAS, KeyProperties.PURPOSE_DECRYPT)
        .setKeySize(2048).setDigests(KeyProperties.DIGEST_SHA1)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP).build())
    return keys.generateKeyPair().public
}

private fun retainedRecipient(): KeyPair? {
    val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val entry = keys.getEntry(RECIPIENT_ALIAS, null) as? KeyStore.PrivateKeyEntry ?: return null
    return KeyPair(entry.certificate.publicKey, entry.privateKey)
}

private class ClassicWrappedEnvelope(
    val wrapped: ByteArray, val iv: ByteArray, val description: ByteArray, val sealed: ByteArray
) {
    fun verifyRecipient(pair: KeyPair, fingerprint: String) {
        val rsa = pair.public as? RSAPublicKey ?: throw ImportRejected("本表接收公钥类型不匹配")
        val digest = MessageDigest.getInstance("SHA-256").digest(rsa.encoded).joinToString("") { "%02x".format(it) }
        if (!digest.equals(fingerprint, true) || wrapped.size != (rsa.modulus.bitLength() + 7) / 8)
            throw ImportRejected("材料接收公钥与本表不匹配")
        try {
            val oaep = Cipher.getInstance("RSA/ECB/OAEPPadding")
            oaep.init(Cipher.DECRYPT_MODE, pair.private,
                OAEPParameterSpec("SHA-1", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT))
            val transport = oaep.doFinal(wrapped)
            try {
                require(transport.size == 32)
                val gcm = Cipher.getInstance("AES/GCM/NoPadding")
                gcm.init(Cipher.DECRYPT_MODE, SecretKeySpec(transport, "AES"), GCMParameterSpec(128, iv))
                gcm.updateAAD(description)
                gcm.doFinal(sealed).fill(0)
            } finally { transport.fill(0) }
        } catch (_: java.security.GeneralSecurityException) { throw ImportRejected("接收方解包或材料完整性校验失败") }
          catch (_: IllegalArgumentException) { throw ImportRejected("传输密钥宽度无效") }
    }
}
