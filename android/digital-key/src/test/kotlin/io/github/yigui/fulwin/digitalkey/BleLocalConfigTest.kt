package io.github.yigui.fulwin.digitalkey

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URI
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import javax.crypto.spec.IvParameterSpec

internal fun fixtureConfig(): JSONObject = JSONObject()
    .put("v", 1).put("vin", "A".repeat(17)).put("exp", 4102444800L)
    .put("apiBase", "https://status.example.invalid").put("apiPath", "/fixture")
    .put("appId", "fixture").put("companyId", "1").put("dkFingerprint", "f".repeat(40))
    .put("dkParamKey", Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() }))

class BleLocalConfigTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun importAndCacheOnlyRecognizedFields() {
        val dir = temp.newFolder()
        var cache: String? = null
        val loader = BleLocalConfigStore({ dir }, { cache }, { cache = it })
        assertNull(loader.load())
        val file = dir.resolve("ble-local-config.json")
        file.writeText(fixtureConfig().put("sdkToken", "do-not-save").toString())
        val cfg = loader.load()!!
        assertTrue(cfg.summary.contains("已配置"))
        assertFalse(cfg.summary.contains("status.example"))
        assertFalse(cache!!.contains("do-not-save"))
        file.delete()
        assertEquals(cfg.endpoint, loader.load()!!.endpoint)
        file.writeText("broken")
        assertThrows(Exception::class.java) { loader.load() }
    }

    @Test fun rejectsInvalidAndExpiredFiles() {
        for ((field, value) in listOf("exp" to 1, "v" to 2, "apiBase" to "http://test.invalid",
            "apiPath" to "//evil.invalid", "apiPath" to "/../test", "dkParamKey" to "AA==",
            "vin" to "", "appId" to "a\nb", "dkFingerprint" to "fixture")) {
            assertThrows(Exception::class.java) { BleLocalConfig.parse(fixtureConfig().put(field, value), 1000) }
        }
    }

    @Test fun readOnlyRequestChecksBindingsAndRotatesAuthorization() {
        val cfg = BleLocalConfig.parse(fixtureConfig(), 1000)
        val auth = InitializedStatusSession(cfg.endpoint, cfg.appId, "test-user", "fixture-watch", "old")
        val credentials = StatusCredentials("0".repeat(11), "test-session", "test-user")
        var count = 0
        var replyVin = cfg.vin
        val client = IngeekProvisioningClient { uri, headers, body ->
            assertEquals(cfg.endpoint, uri)
            assertEquals(if (count++ == 0) "old" else "rotated", headers["Authorization"])
            val request = JSONObject(body.toString(Charsets.UTF_8))
            assertEquals("35", request.getString("operation"))
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            val key = SecretKeySpec(cfg.parameterKey, "AES")
            val iv = IvParameterSpec(ByteArray(16))
            cipher.init(Cipher.DECRYPT_MODE, key, iv)
            val params = JSONObject(cipher.doFinal(hex(request.getString("parameters"))).toString(Charsets.UTF_8))
            assertEquals(cfg.vin, params.getString("vin"))
            cipher.init(Cipher.ENCRYPT_MODE, key, iv)
            val payload = JSONObject().put("vin", replyVin).put("userid", auth.userId).put("status", 2)
            val encrypted = cipher.doFinal(payload.toString().toByteArray()).joinToString("") { "%02x".format(it) }
            val response = JSONObject().put("code", 0).put("data", JSONObject().put("resData", encrypted))
            StatusHttpResult(200, "rotated", response.toString().toByteArray())
        }
        val wrong = InitializedStatusSession(URI("https://different.invalid"), cfg.appId, auth.userId, auth.deviceId, "old")
        assertThrows(Exception::class.java) { client.queryStatus(cfg, cfg.vin, auth.deviceId, credentials, wrong) }
        assertThrows(Exception::class.java) { client.queryStatus(cfg, cfg.vin, "other", credentials, auth) }
        assertEquals(0, count)
        assertEquals(2, client.queryStatus(cfg, cfg.vin, auth.deviceId, credentials, auth))
        replyVin = "Z".repeat(17)
        assertThrows(Exception::class.java) { client.queryStatus(cfg, cfg.vin, auth.deviceId, credentials, auth) }
        assertEquals(2, count)
    }

    @Test fun sharedDraftDoesNotUseTransport() {
        val client = IngeekProvisioningClient { _, _, _ -> error("Unexpected network traffic") }
        val draft = client.buildSharedKeyLoadDraft("grant", "fixture-auth", "watch", "ta", "tee", "test", "model", "brand") {
            assertEquals("watch", JSONObject(it.toString(Charsets.UTF_8)).getString("deviceId"))
            "protected-fixture"
        }
        val json = JSONObject(draft.toString(Charsets.UTF_8))
        assertEquals("20", json.getString("operation"))
        assertEquals("grant", json.getJSONObject("publicData").getString("keyId"))
        assertEquals("protected-fixture", json.getString("parameters"))
    }
}
