package io.github.yigui.fulwin.digitalkey

import android.content.Context
import android.os.Build
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Synchronous app-private journal. A successful return from append includes the flush. */
class BleDiagLogger internal constructor(
    private var directory: File?,
    private val fallback: File? = null,
    private val maxBytes: Long = 2L * 1024 * 1024
) {
    companion object {
        private var instance: BleDiagLogger? = null
        @Synchronized fun forApp(context: Context): BleDiagLogger {
            instance?.let { return it }
            val app = context.applicationContext
            val local = File(app.filesDir, "logs")
            return BleDiagLogger(runCatching { app.getExternalFilesDir("logs") }.getOrNull() ?: local, local).also {
                it.log("DEVICE", "android=${Build.VERSION.RELEASE} api=${Build.VERSION.SDK_INT} abis=${Build.SUPPORTED_ABIS.joinToString()} model=${Build.MODEL} brand=${Build.BRAND}")
                instance = it
            }
        }
        private val credential = Regex("""(?i)(https?://|apiBase|apiPath|dkParamKey|dkFingerprint|vckInfo|encKey|authCode|sessionKey|rootKey|password|passwd|pwd|token|authorization|bearer|secret|cookie|密码|口令|令牌|密钥)""")
        private val identifier = Regex("""(?i)(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}|(?<![a-z0-9])[0-9a-f]{12}(?![a-z0-9])|(?<![a-z0-9])[a-hj-npr-z0-9]{17}(?![a-z0-9])|eyJ[\w-]+\.[\w-]+\.[\w-]+|(?:\+?86[ -]?)?1[3-9](?:[ -]?\d){9}""")
        private val controls = Regex("""[\p{Cc}\p{Zl}\p{Zp}]""")
        private val uuid = Regex("""(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}""")
        private fun clean(value: String, preserveUuids: Boolean = false): String {
            val line = controls.replace(value.take(8192), " ")
            if (!preserveUuids) return identifier.replace(line, "••••")
            return buildString {
                var start = 0
                for (match in uuid.findAll(line)) {
                    append(identifier.replace(line.substring(start, match.range.first), "••••"))
                    append(match.value)
                    start = match.range.last + 1
                }
                append(identifier.replace(line.substring(start), "••••"))
            }
        }
    }

    private val clock = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)
    private var count = 0

    fun log(tag: String, message: String) = write(tag, message, false)

    internal fun logGattMetadata(tag: String, message: String) = write(tag, message, true)

    @Synchronized private fun write(tag: String, message: String, preserveUuids: Boolean) {
        val dir = directory ?: return
        val sensitiveTag = credential.containsMatchIn(tag)
        val detail = if (sensitiveTag || credential.containsMatchIn(message)) "••••" else clean(message, preserveUuids)
        val label = if (sensitiveTag) "••••" else clean(tag.take(48))
        val line = "${clock.format(Date())} [$label] $detail\n".toByteArray(Charsets.UTF_8)
        if (!tryAppend(dir, line)) {
            val local = fallback ?: return
            if (local == dir) return
            if (!tryAppend(local, line)) return
            directory = local
        }
        count++
    }

    private fun tryAppend(dir: File, bytes: ByteArray): Boolean = try {
        append(dir, bytes)
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun append(dir: File, bytes: ByteArray) {
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("mkdir")
        fun file(index: Int) = File(dir, if (index == 0) "ble-diag-current.log" else "ble-diag-$index.log")
        val current = file(0)
        if (current.length() > 0 && current.length() + bytes.size > maxBytes) {
            for (index in 3 downTo 0) {
                val src = file(index)
                if (src.exists()) java.nio.file.Files.move(src.toPath(), file(index + 1).toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
        java.io.FileOutputStream(current, true).use { stream ->
            stream.write(bytes)
            stream.flush()
        }
    }

    fun mark(note: String = "车旁手动标记") = log("=== USER_MARK ===", note)
    @Synchronized fun entryCount(): Int = count
    @Synchronized fun logDirectoryPath(): String = directory?.absolutePath.orEmpty()
}
