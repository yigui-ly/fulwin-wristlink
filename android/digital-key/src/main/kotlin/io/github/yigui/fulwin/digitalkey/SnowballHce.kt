package io.github.yigui.fulwin.digitalkey

import android.util.Log
import com.snowballtech.digital.NativeLib

/**
 * Thin wrapper around the vendor HCE card applet bundled as libcarkey.so.
 * The library computes card responses locally; nothing here talks to the cloud.
 */
internal object SnowballHce {
    private const val TAG = "HceProbe"
    @Volatile private var state: String? = null

    val status: String
        get() = state ?: load().also { state = it }

    private fun load(): String = try {
        System.loadLibrary("carkey")
        "loaded"
    } catch (t: Throwable) {
        "load-failed: ${t.javaClass.simpleName}: ${t.message}"
    }

    fun selfTest(): String = try {
        "${status} / stringFromJNI=${NativeLib.stringFromJNI()}"
    } catch (t: Throwable) {
        "selfTest failed ${t.javaClass.simpleName}: ${t.message}"
    }

    /** The JNI method returns void. Never propagate exception text containing its input. */
    fun initParams(params: String): Boolean = try {
        status // This can be the first native call on a cold start.
        NativeLib.initParams(params)
        true
    } catch (_: Throwable) {
        false
    }

    fun cardId(cardJson: String): String = try {
        "cardId=${NativeLib.getCardId(cardJson)}"
    } catch (t: Throwable) {
        "getCardId failed ${t.javaClass.simpleName}: ${t.message}"
    }

    fun vSeId(cardJson: String): String = try {
        "vSeId=${NativeLib.getVSeId(cardJson)}"
    } catch (t: Throwable) {
        "getVSeId failed ${t.javaClass.simpleName}: ${t.message}"
    }

    /**
     * Argument order is APDU first, card JSON second. The applet is a stateful singleton:
     * SELECT must be processed once before any data command, otherwise the engine answers 6985.
     *
     * The APDU hex **must be uppercase**: the engine matches CLA/INS against uppercase string
     * literals ("80", "CA", "A4"…), so a lowercase APDU matches nothing and the call returns null.
     * Frames decoded from the vehicle are lowercase, which is why this normalisation matters.
     *
     * The applet wants a JSON *array* of card objects; the stored card is a bare object, so it is
     * wrapped here. A bare object makes the engine answer 6F00.
     */
    fun process(apdu: String, cardJson: String, param: String = ""): String = try {
        status // ensure the native library is loaded before the first call
        val out = NativeLib.process(apdu.uppercase(), asCardArray(cardJson), param) ?: ""
        out
    } catch (t: Throwable) {
        Log.i(TAG, "process failed ${t.javaClass.simpleName}")
        ""
    }

    private fun asCardArray(cardJson: String): String {
        val t = cardJson.trim()
        return if (t.startsWith("[")) t else "[$t]"
    }

    /** Extracts the `res` field of the applet reply, or empty when it did not produce one. */
    fun responseOf(reply: String): String = try {
        if (reply.isBlank()) "" else org.json.JSONObject(reply).optString("res", "")
    } catch (_: Throwable) {
        ""
    }
}
