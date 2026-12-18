package io.github.yigui.fulwin.digitalkey

internal class RelayEvidence {
    private var attempts = 0
    private var queued = 0
    private var callbackOk = 0
    private var callbackFailed = 0

    @Synchronized fun recordAttempt(enqueued: Boolean) {
        attempts++
        if (enqueued) queued++
    }

    @Synchronized fun recordCallback(success: Boolean) {
        if (success) callbackOk++ else callbackFailed++
    }

    @Synchronized fun summary() =
        "attempts=$attempts queued=$queued callbackOk=$callbackOk callbackFailed=$callbackFailed"
}

internal fun relayTimeoutReason(
    observing: Boolean, frameIdleMs: Long, ready: Boolean, everConnected: Boolean,
    elapsedMs: Long, frames: Int, readyMs: Long, subscribed: Boolean,
    tried: Int, limit: Int, writeIdleMs: Long, capMs: Long,
): String = when {
    observing && frameIdleMs >= 8_000 -> "follow-up-observed authorization=unverified"
    !ready && elapsedMs > 60_000 -> if (everConnected) "connection-setup-incomplete(60s)" else "no-connection(60s)"
    ready && frames == 0 && readyMs > 45_000 -> if (subscribed) "no-vehicle-frame(45s)" else "subscription-unconfirmed(45s)"
    tried >= limit && !observing && writeIdleMs >= 5_000 -> "attempts-exhausted tried=$tried"
    elapsedMs >= capMs -> "cap ${capMs / 1000}s"
    else -> ""
}
