package com.medha.shared

import java.io.File

enum class RecordingMode(val apiValue: String, val label: String) {
    NOTE("note", "Note"),
    MEETING("meeting", "Meeting"),
    JOURNAL("journal", "Journal"),
    AGENT("agent", "Hermes");

    fun next(): RecordingMode {
        val list = entries
        return list[(ordinal + 1) % list.size]
    }
}

data class RecordingUiState(
    val isRecording: Boolean = false,
    val isPaused: Boolean = false,
    val mode: RecordingMode = RecordingMode.NOTE,
    val elapsedSec: Int = 0,
    val maxDurationSec: Int = WavChunkRecorder.MAX_DURATION_SEC,
    val amplitude: Float = 0f,
    val chunksCreated: Int = 0,
    val chunksUploaded: Int = 0,
    val bookmarksCount: Int = 0,
    val statusText: String = "Ready",
    val activeSessionId: String? = null,
    val lastError: String? = null
)

data class PendingChunk(
    val localSessionId: String,
    val remoteNoteId: String?,
    val seq: Int,
    val filePath: String,
    val durationSec: Int,
    val isFinal: Boolean = false,
    val source: String = "wearos",
    val mode: String = "note"
) {
    val file: File get() = File(filePath)
}

data class VoiceNoteSummary(
    val id: String,
    val title: String,
    val summary: String,
    val category: String,
    val sentiment: String,
    val durationSec: Int,
    val source: String,
    val createdAt: String,
    val hasAudio: Boolean,
    val polishedText: String = "",
    val rawTranscript: String = "",
    val tags: List<String> = emptyList(),
    val actionItems: List<ActionItemDto> = emptyList()
)

data class ActionItemDto(
    val id: Long,
    val noteId: String?,
    val text: String,
    val completed: Boolean,
    val dueDate: String?
)

data class HermesReply(
    val threadId: String,
    val transcript: String?,
    val reply: String,
    val model: String,
    val toolNames: List<String>,
    val ttsAudioBase64: String?,
    val telegramMirrored: Boolean
)

data class AgentThreadDto(
    val id: String,
    val title: String,
    val model: String,
    val updatedAt: String
)

data class AgentMessageDto(
    val role: String,
    val content: String,
    val toolNames: List<String> = emptyList()
)

data class PairingResult(
    val token: String,
    val deviceId: String,
    val deviceName: String,
    val serverUrl: String
)

object Formatters {
    fun mmSs(totalSec: Int): String {
        val s = totalSec.coerceAtLeast(0)
        val m = s / 60
        val r = s % 60
        return "%02d:%02d".format(m, r)
    }

    fun hMmSs(totalSec: Int): String {
        val s = totalSec.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val r = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, r) else "%02d:%02d".format(m, r)
    }
}
