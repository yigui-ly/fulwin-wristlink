package io.github.yigui.fulwin.digitalkey

import org.junit.Assert.assertEquals
import org.junit.Test

class RelayEvidenceTest {
    @Test fun queueFailureAndMissingCallbacksStayVisible() {
        val evidence = RelayEvidence()
        repeat(3) { evidence.recordAttempt(false) }
        assertEquals("attempts=3 queued=0 callbackOk=0 callbackFailed=0", evidence.summary())
        repeat(3) { evidence.recordAttempt(true) }
        evidence.recordCallback(false)
        evidence.recordCallback(true)
        assertEquals("attempts=6 queued=3 callbackOk=1 callbackFailed=1", evidence.summary())
    }

    @Test fun silenceAndRepeatedNotificationsNeverReportAuthorization() {
        fun reason(observing: Boolean = false, idle: Long = 0, frames: Int = 1,
                   subscribed: Boolean = true, tried: Int = 0) =
            relayTimeoutReason(observing, idle, true, true, 55_000, frames, 50_000,
                subscribed, tried, 9, idle, 300_000)
        assertEquals("", reason(observing = true, idle = 7999))
        assertEquals("follow-up-observed authorization=unverified", reason(observing = true, idle = 8000))
        assertEquals("attempts-exhausted tried=9", reason(idle = 5000, tried = 9))
        assertEquals("subscription-unconfirmed(45s)", reason(frames = 0, subscribed = false))
        assertEquals("no-vehicle-frame(45s)", reason(frames = 0))
    }
}
