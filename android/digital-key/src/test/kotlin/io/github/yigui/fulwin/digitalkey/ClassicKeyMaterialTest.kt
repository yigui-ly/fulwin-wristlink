package io.github.yigui.fulwin.digitalkey

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ClassicKeyMaterialTest {
    @get:Rule val temp = TemporaryFolder()
    private val vin = "A".repeat(17)
    // 合成蓝牙地址：动作路径要求 MAC 合法才会进入认证判定，用真实值没有任何意义。
    private val vehicle = BleVehicleContext("fixture-account", vin, "fixture", bleMac = "00:11:22:33:44:55")
    private val phone = "0".repeat(11)
    private val watch = "00000000-0000-4000-8000-000000000001"
    private companion object {
        val recipient = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(recipient.public.encoded).hex()
    }
    private val file get() = temp.root.resolve("key-material-import.json")
    private var writes = 0
    private var start = 500L
    private var end = 2000L
    private var signed = false
    private val verifier = ClassicMaterialVerifier { _, _ ->
        ClassicMaterialClaims(vin, phone, watch, fingerprint, "fixture", start, end, signed)
    }
    private val importer = ClassicKeyMaterialImporter({ temp.root }, verifier, {
        assertEquals(vehicle, it.vehicle)
        assertEquals(vin, JSONObject(it.carrier.decodeToString()).getString("vin"))
        writes++
    }, { 1000L }, { recipient })

    private fun record(): JSONObject {
        val transport = ByteArray(32).also(SecureRandom()::nextBytes)
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        val wrapped = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding").run {
            init(Cipher.ENCRYPT_MODE, recipient.public)
            doFinal(transport)
        }
        val desc = byteArrayOf(0x30, 5, 2, 1, 3, 0x30, 0)
        val sealed = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(transport, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(desc)
            doFinal(ByteArray(16) { it.toByte() }).hex()
        }
        val fields = "02010004820100" + wrapped.hex() + "040c" + nonce.hex() + desc.hex() +
            "0410" + sealed.take(32) + "0410" + sealed.drop(32)
        val der = "3082%04x".format(fields.length / 2) + fields
        val packet = "00".repeat(10) + "008001%04x".format(der.length / 2) + der
        val payload = JSONObject().put("df", "").put("encKey", packet)
            .put("vckInfo", "00".repeat(119) + "30".repeat(11) + "00".repeat(17))
        return JSONObject().put("version", 1).put("vin", vin).put("accountPhone", phone)
            .put("downloadedAt", "2026-01-01T00:00:00Z").put("targetFingerprint", fingerprint)
            .put("targetDeviceID", watch).put("payload", payload)
    }

    @Test fun successfulCommitDeletesOnlyProcessedFile() {
        file.writeText(record().toString())
        assertTrue(importer.import(vehicle, phone, watch, null)!!.contains("签发链未验签"))
        assertEquals(1, writes)
        assertTrue(temp.root.listFiles()!!.isEmpty())
        assertNull(importer.import(vehicle, phone, watch, null))
    }

    @Test fun validatesBindingEnvelopeAndRequiresValidityEvidence() {
        val source = record()
        for (edit in listOf<(JSONObject) -> Unit>(
            { it.put("vin", "B".repeat(17)) }, { it.put("accountPhone", "1".repeat(11)) },
            { it.put("targetDeviceID", "other") }, { it.put("targetFingerprint", "short") },
            { it.getJSONObject("payload").put("encKey", "00".repeat(15)) },
            { it.getJSONObject("payload").put("vckInfo", "00".repeat(147)) }
        )) {
            file.writeText(JSONObject(source.toString()).also(edit).toString())
            assertThrows(ImportRejected::class.java) { importer.import(vehicle, phone, watch, null) }
            assertTrue(file.exists())
        }
        file.writeText(source.toString())
        val absent = ClassicKeyMaterialImporter({ temp.root }, null, { writes++ }, recipient = { recipient })
        assertThrows(ImportRejected::class.java) { absent.import(vehicle, phone, watch, null) }
        start = 1001
        assertThrows(ImportRejected::class.java) { importer.import(vehicle, phone, watch, null) }
        start = 0
        end = 1000
        assertThrows(ImportRejected::class.java) { importer.import(vehicle, phone, watch, null) }
        assertEquals(0, writes)
        assertTrue(file.exists())
    }

    @Test fun configuredIssuerRequiresVerification() {
        val issuer = KeyPairGenerator.getInstance("EC").generateKeyPair().public
        val config = BleLocalConfig.parse(fixtureConfig().put("issuerPublicKeySpki",
            Base64.getEncoder().encodeToString(issuer.encoded)), 1000)
        assertEquals(issuer, config.issuerPublicKey)
        file.writeText(record().toString())
        assertThrows(ImportRejected::class.java) { importer.import(vehicle, phone, watch, config) }
        signed = true
        assertTrue(importer.import(vehicle, phone, watch, config)!!.contains("签发链已验签"))
    }

    @Test fun storageFailureResumesWithoutRemovingNewDelivery() {
        file.writeText(record().toString())
        val failing = ClassicKeyMaterialImporter({ temp.root }, verifier, { throw IOException() }, { 1000L }, { recipient })
        assertThrows(IOException::class.java) { failing.import(vehicle, phone, watch, null) }
        file.writeText("new delivery")
        importer.import(vehicle, phone, watch, null)
        assertEquals("new delivery", file.readText())
        assertEquals(1, writes)
    }

    @Test fun corruptedGcmTagIsRejectedEvenWithVerifierInstalled() {
        val source = record()
        val payload = source.getJSONObject("payload")
        val packet = payload.getString("encKey")
        payload.put("encKey", packet.dropLast(1) + if (packet.last() == '0') '1' else '0')
        file.writeText(source.toString())
        val failure = assertThrows(ImportRejected::class.java) { importer.import(vehicle, phone, watch, null) }
        assertTrue(failure.reason.contains("完整性"))
        assertEquals(0, writes)
    }

    @Test fun reloadPublishesTrustAndKeepsUnauthenticatedActionsBlocked() {
        var status = VaultStatus()
        val store = object : KeyStoreView {
            override fun status(vehicle: BleVehicleContext) = status
            override fun setPassive(vehicle: BleVehicleContext, enabled: Boolean) = Unit
        }
        val radio = object : ProbeLink {
            override fun start(vehicle: BleVehicleContext, receive: (ProbeUpdate) -> Unit) = error("unexpected scan")
            override fun disconnect() = Unit
            override fun close() = Unit
        }
        val loader = ClassicKeyMaterialImporter({ temp.root }, verifier, {
            status = VaultStatus(ProvisioningState.LOCAL_MATERIAL_READY, issuerVerified = it.claims.issuerVerified)
        }, { 1000L }, { recipient })
        val direct = java.util.concurrent.Executor { it.run() }
        val controller = WatchDigitalKeyController({ BleEnvironment(true, emptyList(), true, true) },
            store, radio, direct, direct, deviceId = { watch }, importer = loader)
        file.writeText(record().toString())
        controller.updateVehicleContext(vehicle)
        controller.updateSessionCredentials(phone, "fixture", "fixture-user")
        controller.reloadLocalConfig()
        val current = controller.currentSnapshot()
        assertEquals(ProvisioningState.LOCAL_MATERIAL_READY, current.provisioning)
        assertEquals(false, current.issuerVerified)
        assertTrue(current.blockerMessage.contains("未验签"))
        assertFalse(file.exists())
        controller.perform(KeyAction.UNLOCK)
        assertEquals(KeyBlocker.NOT_AUTHENTICATED, controller.currentSnapshot().blocker)
        controller.close()
    }
}
