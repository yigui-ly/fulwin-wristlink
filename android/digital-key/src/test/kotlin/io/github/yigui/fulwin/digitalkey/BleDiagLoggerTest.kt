package io.github.yigui.fulwin.digitalkey

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BleDiagLoggerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun writesImmediatelyAndCountsMarkers() {
        val logger = BleDiagLogger(tmp.root)
        logger.mark()
        val line = File(tmp.root, "ble-diag-current.log").readLines().single()
        assertTrue(line.contains("[=== USER_MARK ===] 车旁手动标记"))
        assertEquals(1, logger.entryCount())
        assertEquals(tmp.root.absolutePath, logger.logDirectoryPath())
    }

    @Test fun masksIdentifiersCredentialsAndLineBreaks() {
        val logger = BleDiagLogger(tmp.root)
        val ids = listOf("AA:BB:CC:DD:EE:FF", "AABBCCDDEEFF", "13800138000", "LVVDC11B8RD123456")
        logger.log("TEST", ids.joinToString() + "\nextra")
        logger.log("TEST", "token=private-value")
        val text = File(tmp.root, "ble-diag-current.log").readText()
        for (secret in ids + "private-value") assertFalse(text.contains(secret))
        assertEquals(2, text.lines().count { it.isNotEmpty() })
    }

    @Test fun keepsUuidWithPhoneLikeSuffixInGattMetadata() {
        val logger = BleDiagLogger(tmp.root)
        val uuid = "0000fff0-0000-1000-8000-138001380001"
        logger.logGattMetadata("SERVICE", uuid)
        assertTrue(File(tmp.root, "ble-diag-current.log").readText().contains(uuid))
    }

    @Test fun suppressesUrlsAndProvisioningFields() {
        val logger = BleDiagLogger(tmp.root)
        logger.log("CONFIG", "endpoint https://fixture.invalid/private")
        logger.log("dkParamKey", "encKey=fixture-value")
        val text = File(tmp.root, "ble-diag-current.log").readText()
        assertFalse(text.contains("fixture"))
        assertFalse(text.contains("dkParamKey"))
    }

    @Test fun retainsFiveNewestFilesInOrder() {
        val logger = BleDiagLogger(tmp.root, maxBytes = 50)
        repeat(8) { logger.log("TEST", "event-$it") }
        assertEquals(5, tmp.root.listFiles()!!.size)
        for (index in 0..4) {
            val suffix = if (index == 0) "current" else index.toString()
            assertTrue(File(tmp.root, "ble-diag-$suffix.log").readText().trimEnd().endsWith("event-${7 - index}"))
        }
        assertEquals(8, logger.entryCount())
    }

    @Test fun fallsBackOnUnwritableDirectory() {
        val logger = BleDiagLogger(tmp.newFile(), tmp.root)
        logger.log("TEST", "fallback")
        assertEquals(tmp.root.absolutePath, logger.logDirectoryPath())
        assertEquals(1, logger.entryCount())
    }
}
