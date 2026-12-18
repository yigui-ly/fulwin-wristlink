package io.github.yigui.fulwin.wristlink

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** A single atomic record keeps the SDK session and any outstanding receipt together. */
internal class CloudVault(context: Context, private val alias: String) {
    private val target = File(context.noBackupFilesDir, "cloud-v1.bin")
    private val temp = File(context.noBackupFilesDir, "cloud-v1.bin.tmp")

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val spec = KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }.generateKey()
    }

    fun read(): JSONObject {
        val bytes = try {
            target.readBytes()
        } catch (_: FileNotFoundException) {
            return JSONObject()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        require(bytes.size > 12)
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return JSONObject(String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8))
    }

    fun write(value: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        check(cipher.iv.size == 12)
        val ciphertext = cipher.doFinal(value.toString().toByteArray(Charsets.UTF_8))
        target.parentFile?.mkdirs()
        try {
            FileOutputStream(temp).use { stream ->
                stream.write(cipher.iv)
                stream.write(ciphertext)
                stream.flush()
                stream.fd.sync()
            }
            if (!temp.renameTo(target)) {
                throw IOException("Failed to atomically commit encrypted vault record")
            }
        } catch (error: Exception) {
            temp.delete()
            throw error
        }
    }
}
