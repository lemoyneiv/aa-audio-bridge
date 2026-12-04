package com.lemoyneiv.marcopolobridge.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class DiagnosticFormattingTest {

    @Test
    fun `redacts Bluetooth MAC addresses while preserving device names and surrounding text`() {
        val raw = "Connected to \"IONIQ 5\" (11:22:33:aa:bb:cc) and watch AA:BB:CC:11:22:33"
        val redacted = DiagnosticFormat.redactMacAddress(raw)

        assertEquals(
            "Connected to \"IONIQ 5\" (11:**:**:**:BB:CC) and watch AA:**:**:**:22:33",
            redacted
        )
        assertFalse(redacted.contains("22:33:aa", ignoreCase = true))
    }

    @Test
    fun `decodes Android audio, Bluetooth SCO, and CarConnection constants into readable labels`() {
        assertEquals("MODE_IN_COMMUNICATION(3)", DiagnosticFormat.audioModeName(3))
        assertEquals("USAGE_VOICE_COMMUNICATION(2)", DiagnosticFormat.audioUsageName(2))
        assertEquals("USAGE_MEDIA(1)", DiagnosticFormat.audioUsageName(1))
        assertEquals("USAGE_ASSISTANCE_ACCESSIBILITY(11)", DiagnosticFormat.audioUsageName(11))
        assertEquals("CONTENT_MOVIE(3)", DiagnosticFormat.audioContentTypeName(3))
        assertEquals("ALLOW_NONE(3)", DiagnosticFormat.capturePolicyName(3))
        assertEquals("TYPE_BLUETOOTH_SCO(7)", DiagnosticFormat.audioDeviceTypeName(7))
        assertEquals("TYPE_BUILTIN_SPEAKER(2)", DiagnosticFormat.audioDeviceTypeName(2))
        assertEquals("TYPE_REMOTE_SUBMIX(25)", DiagnosticFormat.audioDeviceTypeName(25))
        assertEquals("HFP_AUDIO_CONNECTED(12)", DiagnosticFormat.btHeadsetAudioStateName(12))
        assertEquals("PROJECTION_ANDROID_AUTO(2)", DiagnosticFormat.carConnectionTypeName(2))
    }

    @Test
    fun `persists log entries across reloads, rotates files cleanly, and clears on demand`() {
        val tempDir = Files.createTempDirectory("cab_diag_test").toFile()
        try {
            val store = RotatingLogStore(
                directory = tempDir,
                maxCurrentBytes = 240L,
                maxTailLines = 3
            )

            store.appendLine("2026-12-03 18:00:01.000 [+1.0s] [INIT] Entry one 11:22:33:44:55:66", "18:00:01")
            store.appendLine("2026-12-03 18:00:02.000 [+2.0s] [PLAYBACK] Entry two", "18:00:02")
            store.appendLine("2026-12-03 18:00:03.000 [+3.0s] [ROUTE] Entry three", "18:00:03")
            val stats = store.appendLine("2026-12-03 18:00:04.000 [+4.0s] [BT_SCO] Entry four", "18:00:04")

            assertEquals(4, stats.entryCount)
            assertEquals("18:00:04", stats.lastEventWallTime)
            assertTrue(stats.totalBytes > 0L)
            // Tail preview keeps the last 3 lines
            assertEquals(3, stats.tailText.lines().size)
            assertFalse(stats.tailText.contains("Entry one"))
            assertTrue(stats.tailText.contains("Entry four"))

            // Chronological export includes rotated previous file + current file with MAC redacted
            val fullChronological = store.readAllChronological()
            assertTrue(fullChronological.contains("Entry one 11:**:**:**:55:66"))
            assertTrue(fullChronological.contains("Entry four"))
            assertTrue(fullChronological.indexOf("Entry one") < fullChronological.indexOf("Entry four"))

            // Reloading store from same directory preserves count and tail across process restarts
            val reloaded = RotatingLogStore(
                directory = tempDir,
                maxCurrentBytes = 240L,
                maxTailLines = 3
            )
            val reloadedStats = reloaded.snapshotStats()
            assertEquals(4, reloadedStats.entryCount)
            assertTrue(reloadedStats.tailText.contains("Entry four"))

            // Clearing removes both files and resets stats
            val cleared = reloaded.clear()
            assertEquals(0, cleared.entryCount)
            assertEquals(0L, cleared.totalBytes)
            assertEquals("(No persistent events recorded)", reloaded.readAllChronological())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
