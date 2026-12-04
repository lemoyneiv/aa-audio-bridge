package com.lemoyneiv.marcopolobridge.core

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.Locale

data class DiagnosticLogStats(
    val entryCount: Int = 0,
    val totalBytes: Long = 0L,
    val lastEventWallTime: String? = null,
    val tailText: String = ""
)

/**
 * Pure-JVM decoders and privacy-safe formatting utilities for diagnostic logs.
 * Kept free of `android.*` dependencies so formatting, MAC redaction, and file rotation
 * are deterministically unit-tested on the host JVM.
 */
object DiagnosticFormat {
    private val MAC_REGEX =
        Regex("""\b([0-9A-Fa-f]{2}):([0-9A-Fa-f]{2}):([0-9A-Fa-f]{2}):([0-9A-Fa-f]{2}):([0-9A-Fa-f]{2}):([0-9A-Fa-f]{2})\b""")

    /**
     * Redacts middle octets of Bluetooth/Wi-Fi MAC addresses (`11:22:33:44:55:66` -> `11:**:**:**:55:66`)
     * so logs still distinguish different paired devices without exposing full hardware identifiers.
     */
    fun redactMacAddress(input: String?): String {
        if (input.isNullOrEmpty()) return ""
        return MAC_REGEX.replace(input) { match ->
            val first = match.groupValues[1].uppercase(Locale.US)
            val fifth = match.groupValues[5].uppercase(Locale.US)
            val sixth = match.groupValues[6].uppercase(Locale.US)
            "$first:**:**:**:$fifth:$sixth"
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        return String.format(Locale.US, "%.2f MB", mb)
    }

    fun audioModeName(mode: Int): String = when (mode) {
        -2 -> "MODE_INVALID(-2)"
        -1 -> "MODE_CURRENT(-1)"
        0 -> "MODE_NORMAL(0)"
        1 -> "MODE_RINGTONE(1)"
        2 -> "MODE_IN_CALL(2)"
        3 -> "MODE_IN_COMMUNICATION(3)"
        4 -> "MODE_CALL_SCREENING(4)"
        5 -> "MODE_CALL_REDIRECT(5)"
        6 -> "MODE_COMMUNICATION_REDIRECT(6)"
        else -> "MODE_UNKNOWN($mode)"
    }

    fun audioUsageName(usage: Int): String = when (usage) {
        0 -> "USAGE_UNKNOWN(0)"
        1 -> "USAGE_MEDIA(1)"
        2 -> "USAGE_VOICE_COMMUNICATION(2)"
        3 -> "USAGE_VOICE_COMMUNICATION_SIGNALLING(3)"
        4 -> "USAGE_ALARM(4)"
        5 -> "USAGE_NOTIFICATION(5)"
        6 -> "USAGE_NOTIFICATION_RINGTONE(6)"
        7 -> "USAGE_NOTIFICATION_COMMUNICATION_REQUEST(7)"
        8 -> "USAGE_NOTIFICATION_COMMUNICATION_INSTANT(8)"
        9 -> "USAGE_NOTIFICATION_COMMUNICATION_DELAYED(9)"
        10 -> "USAGE_NOTIFICATION_EVENT(10)"
        11 -> "USAGE_ASSISTANCE_ACCESSIBILITY(11)"
        12 -> "USAGE_ASSISTANCE_NAVIGATION_GUIDANCE(12)"
        13 -> "USAGE_ASSISTANCE_SONIFICATION(13)"
        14 -> "USAGE_GAME(14)"
        15 -> "USAGE_VIRTUAL_SOURCE(15)"
        16 -> "USAGE_ASSISTANT(16)"
        17 -> "USAGE_CALL_ASSISTANT(17)"
        else -> "USAGE_$usage"
    }

    fun audioContentTypeName(contentType: Int): String = when (contentType) {
        0 -> "CONTENT_UNKNOWN(0)"
        1 -> "CONTENT_SPEECH(1)"
        2 -> "CONTENT_MUSIC(2)"
        3 -> "CONTENT_MOVIE(3)"
        4 -> "CONTENT_SONIFICATION(4)"
        else -> "CONTENT_$contentType"
    }

    fun capturePolicyName(policy: Int): String = when (policy) {
        1 -> "ALLOW_ALL(1)"
        2 -> "ALLOW_SYSTEM(2)"
        3 -> "ALLOW_NONE(3)"
        else -> "CAPTURE_$policy"
    }

    fun audioDeviceTypeName(type: Int): String = when (type) {
        0 -> "TYPE_UNKNOWN(0)"
        1 -> "TYPE_BUILTIN_EARPIECE(1)"
        2 -> "TYPE_BUILTIN_SPEAKER(2)"
        3 -> "TYPE_WIRED_HEADSET(3)"
        4 -> "TYPE_WIRED_HEADPHONES(4)"
        5 -> "TYPE_LINE_ANALOG(5)"
        6 -> "TYPE_LINE_DIGITAL(6)"
        7 -> "TYPE_BLUETOOTH_SCO(7)"
        8 -> "TYPE_BLUETOOTH_A2DP(8)"
        9 -> "TYPE_HDMI(9)"
        10 -> "TYPE_HDMI_ARC(10)"
        11 -> "TYPE_USB_DEVICE(11)"
        12 -> "TYPE_USB_ACCESSORY(12)"
        13 -> "TYPE_DOCK(13)"
        14 -> "TYPE_FM(14)"
        15 -> "TYPE_BUILTIN_MIC(15)"
        18 -> "TYPE_TELEPHONY(18)"
        20 -> "TYPE_IP(20)"
        21 -> "TYPE_BUS(21)"
        22 -> "TYPE_USB_HEADSET(22)"
        23 -> "TYPE_HEARING_AID(23)"
        24 -> "TYPE_BUILTIN_SPEAKER_SAFE(24)"
        25 -> "TYPE_REMOTE_SUBMIX(25)"
        26 -> "TYPE_BLE_HEADSET(26)"
        27 -> "TYPE_BLE_SPEAKER(27)"
        28 -> "TYPE_ECHO_REFERENCE(28)"
        29 -> "TYPE_HDMI_EARC(29)"
        30 -> "TYPE_BLE_BROADCAST(30)"
        31 -> "TYPE_DOCK_ANALOG(31)"
        else -> "TYPE_$type"
    }

    fun audioFocusName(focus: Int): String = when (focus) {
        1 -> "AUDIOFOCUS_GAIN(1)"
        2 -> "AUDIOFOCUS_GAIN_TRANSIENT(2)"
        3 -> "AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK(3)"
        4 -> "AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE(4)"
        -1 -> "AUDIOFOCUS_LOSS(-1)"
        -2 -> "AUDIOFOCUS_LOSS_TRANSIENT(-2)"
        -3 -> "AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK(-3)"
        else -> "AUDIOFOCUS_$focus"
    }

    fun audioFocusResultName(result: Int): String = when (result) {
        0 -> "REQUEST_FAILED(0)"
        1 -> "REQUEST_GRANTED(1)"
        2 -> "REQUEST_DELAYED(2)"
        else -> "REQUEST_$result"
    }

    fun scoAudioStateName(state: Int): String = when (state) {
        -1 -> "SCO_ERROR(-1)"
        0 -> "SCO_DISCONNECTED(0)"
        1 -> "SCO_CONNECTED(1)"
        2 -> "SCO_CONNECTING(2)"
        else -> "SCO_$state"
    }

    fun btHeadsetAudioStateName(state: Int): String = when (state) {
        10 -> "HFP_AUDIO_DISCONNECTED(10)"
        11 -> "HFP_AUDIO_CONNECTING(11)"
        12 -> "HFP_AUDIO_CONNECTED(12)"
        else -> "HFP_AUDIO_$state"
    }

    fun btProfileConnectionStateName(state: Int): String = when (state) {
        0 -> "DISCONNECTED(0)"
        1 -> "CONNECTING(1)"
        2 -> "CONNECTED(2)"
        3 -> "DISCONNECTING(3)"
        else -> "STATE_$state"
    }

    fun carConnectionTypeName(type: Int): String = when (type) {
        0 -> "NOT_CONNECTED(0)"
        1 -> "NATIVE_AUTOMOTIVE(1)"
        2 -> "PROJECTION_ANDROID_AUTO(2)"
        else -> "CAR_CONN_$type"
    }

    fun audioSourceName(source: Int): String = when (source) {
        -1 -> "SOURCE_INVALID(-1)"
        0 -> "DEFAULT(0)"
        1 -> "MIC(1)"
        2 -> "VOICE_UPLINK(2)"
        3 -> "VOICE_DOWNLINK(3)"
        4 -> "VOICE_CALL(4)"
        5 -> "CAMCORDER(5)"
        6 -> "VOICE_RECOGNITION(6)"
        7 -> "VOICE_COMMUNICATION(7)"
        8 -> "REMOTE_SUBMIX(8)"
        9 -> "UNPROCESSED(9)"
        10 -> "VOICE_PERFORMANCE(10)"
        else -> "SOURCE_$source"
    }

    fun playStateName(state: Int): String = when (state) {
        1 -> "STOPPED(1)"
        2 -> "PAUSED(2)"
        3 -> "PLAYING(3)"
        else -> "PLAYSTATE_$state"
    }
}

/**
 * Persistent two-file rotating log store (`bridge-events.log` + `bridge-events.prev.log`).
 * Caps disk footprint at `2 * maxCurrentBytes` (default 1 MB total) while surviving app
 * restarts and phone reboots.
 */
class RotatingLogStore(
    private val directory: File,
    private val maxCurrentBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxTailLines: Int = DEFAULT_MAX_TAIL_LINES
) {
    private val currentFile = File(directory, CURRENT_FILE_NAME)
    private val prevFile = File(directory, PREV_FILE_NAME)
    private val tailLines = ArrayDeque<String>(maxTailLines + 1)
    private var entryCount: Int = 0
    private var lastWallTime: String? = null

    init {
        directory.mkdirs()
        seedFromDisk()
    }

    @Synchronized
    private fun seedFromDisk() {
        tailLines.clear()
        var count = 0
        val combinedTail = mutableListOf<String>()
        for (file in listOf(prevFile, currentFile)) {
            if (!file.exists()) continue
            runCatching {
                file.useLines(StandardCharsets.UTF_8) { seq ->
                    seq.forEach { line ->
                        if (line.isNotBlank()) {
                            count++
                            combinedTail.add(line)
                            if (combinedTail.size > maxTailLines) {
                                combinedTail.removeAt(0)
                            }
                        }
                    }
                }
            }
        }
        entryCount = count
        tailLines.addAll(combinedTail)
        lastWallTime = tailLines.lastOrNull()?.take(19)
    }

    @Synchronized
    fun appendLine(formattedLine: String, wallTimeDisplay: String? = null): DiagnosticLogStats {
        val sanitized = DiagnosticFormat.redactMacAddress(formattedLine)
            .replace('\r', ' ')
            .replace('\n', ' ')
            .trim()
        if (sanitized.isEmpty()) return snapshotStats()

        runCatching {
            if (!directory.exists()) directory.mkdirs()
            val lineBytes = "$sanitized\n".toByteArray(StandardCharsets.UTF_8)
            if (currentFile.exists() && currentFile.length() + lineBytes.size > maxCurrentBytes) {
                if (prevFile.exists()) {
                    prevFile.delete()
                }
                currentFile.renameTo(prevFile)
            }
            FileOutputStream(currentFile, true).use { fos ->
                fos.write(lineBytes)
            }
        }

        entryCount++
        if (wallTimeDisplay != null) {
            lastWallTime = wallTimeDisplay
        } else if (sanitized.length >= 19) {
            lastWallTime = sanitized.take(19)
        }
        tailLines.addLast(sanitized)
        while (tailLines.size > maxTailLines) {
            tailLines.removeFirst()
        }
        return snapshotStats()
    }

    @Synchronized
    fun snapshotStats(): DiagnosticLogStats {
        val total = (if (prevFile.exists()) prevFile.length() else 0L) +
            (if (currentFile.exists()) currentFile.length() else 0L)
        val preview = if (tailLines.isEmpty()) {
            "No diagnostic events recorded yet."
        } else {
            tailLines.joinToString("\n")
        }
        return DiagnosticLogStats(
            entryCount = entryCount,
            totalBytes = total,
            lastEventWallTime = lastWallTime,
            tailText = preview
        )
    }

    @Synchronized
    fun readAllChronological(maxBytes: Int = DEFAULT_MAX_EXPORT_BYTES): String {
        val chunks = mutableListOf<String>()
        val prevLen = if (prevFile.exists()) prevFile.length() else 0L
        val currLen = if (currentFile.exists()) currentFile.length() else 0L
        val total = prevLen + currLen
        if (total == 0L) return "(No persistent events recorded)"

        var budget = maxBytes.toLong()
        if (currLen >= budget) {
            chunks.add(readTailUtf8(currentFile, budget))
        } else {
            val prevBudget = budget - currLen
            if (prevLen > 0L && prevBudget > 0L) {
                chunks.add(readTailUtf8(prevFile, prevBudget))
            }
            if (currLen > 0L) {
                chunks.add(readTailUtf8(currentFile, currLen))
            }
        }
        return chunks.joinToString("").trimEnd()
    }

    private fun readTailUtf8(file: File, maxBytes: Long): String {
        return runCatching {
            val len = file.length()
            if (len <= 0L) return@runCatching ""
            val toRead = minOf(len, maxBytes).toInt()
            val startOffset = len - toRead
            val buf = ByteArray(toRead)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(startOffset)
                raf.readFully(buf)
            }
            val text = String(buf, StandardCharsets.UTF_8)
            if (startOffset > 0L) {
                val firstNewline = text.indexOf('\n')
                if (firstNewline in 0 until text.length - 1) {
                    "... [older log entries truncated] ...\n" + text.substring(firstNewline + 1)
                } else {
                    text
                }
            } else {
                text
            }
        }.getOrDefault("")
    }

    @Synchronized
    fun clear(): DiagnosticLogStats {
        runCatching { if (prevFile.exists()) prevFile.delete() }
        runCatching { if (currentFile.exists()) currentFile.delete() }
        tailLines.clear()
        entryCount = 0
        lastWallTime = null
        return snapshotStats()
    }

    companion object {
        const val CURRENT_FILE_NAME = "bridge-events.log"
        const val PREV_FILE_NAME = "bridge-events.prev.log"
        const val DEFAULT_MAX_FILE_BYTES = 512L * 1024L
        const val DEFAULT_MAX_TAIL_LINES = 80
        const val DEFAULT_MAX_EXPORT_BYTES = 900 * 1024
    }
}
