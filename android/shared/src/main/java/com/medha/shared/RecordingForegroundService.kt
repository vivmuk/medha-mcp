package com.medha.shared

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.util.UUID

/**
 * Foreground Service keeping microphone capture alive with the screen OFF for
 * up to 1 hour (3600s) on Galaxy Watch Ultra (Wear OS) and Android phones.
 */
class RecordingForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var recorder: WavChunkRecorder? = null
    private var localSessionId: String? = null
    private var currentSource: String = "wearos"
    private var currentMode: RecordingMode = RecordingMode.NOTE
    private lateinit var queue: UploadQueue

    override fun onCreate() {
        super.onCreate()
        queue = UploadQueue(this)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                currentSource = intent.getStringExtra(EXTRA_SOURCE) ?: "wearos"
                val modeName = intent.getStringExtra(EXTRA_MODE) ?: RecordingMode.NOTE.name
                currentMode = runCatching { RecordingMode.valueOf(modeName) }.getOrDefault(RecordingMode.NOTE)
                startRecordingSession()
            }
            ACTION_STOP -> stopRecordingSession()
            ACTION_PAUSE_TOGGLE -> togglePause()
            ACTION_BOOKMARK -> pinBookmark(intent.getStringExtra(EXTRA_LABEL) ?: "Highlight")
        }
        return START_NOT_STICKY
    }

    private fun startRecordingSession() {
        if (recorder?.isRecording() == true) return

        val sessionId = UUID.randomUUID().toString()
        localSessionId = sessionId
        val chunkDir = File(filesDir, "chunks/$sessionId")

        val notif = buildNotification(0, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        // Acquire partial wake lock for 65 minutes (covers full 60-min max recording + final flush)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "medha:recording").apply {
            setReferenceCounted(false)
            acquire(65L * 60L * 1000L)
        }

        _state.value = RecordingUiState(
            isRecording = true,
            isPaused = false,
            mode = currentMode,
            elapsedSec = 0,
            statusText = "Recording…",
            activeSessionId = sessionId
        )

        recorder = WavChunkRecorder(
            outputDir = chunkDir,
            onChunkReady = { file, seq, durSec ->
                queue.enqueueChunk(
                    PendingChunk(
                        localSessionId = sessionId,
                        remoteNoteId = null,
                        seq = seq,
                        filePath = file.absolutePath,
                        durationSec = durSec,
                        source = currentSource,
                        mode = currentMode.apiValue
                    )
                )
                _state.update { it.copy(chunksCreated = it.chunksCreated + 1) }
            },
            onProgress = { elapsed, amp ->
                _state.update { it.copy(elapsedSec = elapsed, amplitude = amp) }
                if (elapsed % 5 == 0) {
                    updateNotification(elapsed, recorder?.isPaused() == true)
                }
            },
            onMaxReached = {
                stopRecordingSession()
            }
        )
        try {
            recorder?.start()
        } catch (e: Exception) {
            _state.update { it.copy(isRecording = false, lastError = e.message, statusText = "Mic error") }
            releaseWakeLock()
            stopSelf()
        }
    }

    private fun togglePause() {
        val r = recorder ?: return
        val isPaused = r.togglePause()
        _state.update {
            it.copy(
                isPaused = isPaused,
                amplitude = if (isPaused) 0f else it.amplitude,
                statusText = if (isPaused) "Paused" else "Recording…"
            )
        }
        updateNotification(r.elapsedSec(), isPaused)
    }

    private fun pinBookmark(label: String) {
        val sessionId = localSessionId ?: return
        val offset = recorder?.elapsedSec() ?: 0
        queue.enqueueBookmark(sessionId, null, offset, label)
        _state.update { it.copy(bookmarksCount = it.bookmarksCount + 1, statusText = "Pinned ${Formatters.mmSs(offset)}") }
    }

    private fun stopRecordingSession() {
        val r = recorder
        val sessionId = localSessionId
        val totalElapsed = r?.elapsedSec() ?: _state.value.elapsedSec
        val src = currentSource
        val modeApi = currentMode.apiValue
        val modeKeep = currentMode
        recorder = null
        localSessionId = null

        // Reset UI state immediately so the watch/phone is ready for the next recording right away
        _state.value = RecordingUiState(
            isRecording = false,
            isPaused = false,
            mode = modeKeep,
            elapsedSec = 0,
            amplitude = 0f,
            chunksCreated = 0,
            chunksUploaded = 0,
            bookmarksCount = 0,
            activeSessionId = null,
            statusText = "Ready · Tap REC"
        )

        stopForeground(STOP_FOREGROUND_REMOVE)

        // Flush final WAV chunk & enqueue upload off the main thread so the UI never freezes
        Thread({
            try {
                r?.stopAndJoin(3500L)
                if (sessionId != null) {
                    queue.enqueueFinish(sessionId, null, totalElapsed, src, modeApi)
                }
            } catch (_: Exception) {
            } finally {
                releaseWakeLock()
                // Only stop the service if a new recording hasn't already started
                if (recorder == null) {
                    stopSelf()
                }
            }
        }, "medha-stop-flush").start()
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
    }

    override fun onDestroy() {
        if (recorder?.isRecording() == true) {
            stopRecordingSession()
        }
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Medhā Recording",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Active voice recording session"
        }
        nm.createNotificationChannel(ch)
    }

    private fun updateNotification(elapsedSec: Int, paused: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(elapsedSec, paused))
    }

    private fun buildNotification(elapsedSec: Int, paused: Boolean): Notification {
        val stopIntent = Intent(this, RecordingForegroundService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = Intent(this, RecordingForegroundService::class.java).setAction(ACTION_PAUSE_TOGGLE)
        val pausePi = PendingIntent.getService(
            this, 2, pauseIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = if (paused) "Medhā · Paused" else "Medhā · Recording"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText("${Formatters.mmSs(elapsedSec)} / 60:00 (${currentMode.label})")
            .setOngoing(true)
            .addAction(0, if (paused) "Resume" else "Pause", pausePi)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "medha_recording_channel"
        const val NOTIF_ID = 4201
        const val ACTION_START = "com.medha.action.START"
        const val ACTION_STOP = "com.medha.action.STOP"
        const val ACTION_PAUSE_TOGGLE = "com.medha.action.PAUSE_TOGGLE"
        const val ACTION_BOOKMARK = "com.medha.action.BOOKMARK"
        const val EXTRA_SOURCE = "source"
        const val EXTRA_MODE = "mode"
        const val EXTRA_LABEL = "label"

        private val _state = MutableStateFlow(RecordingUiState())
        val state: StateFlow<RecordingUiState> = _state.asStateFlow()

        fun notifyChunkUploaded() {
            _state.update { if (it.isRecording) it.copy(chunksUploaded = it.chunksUploaded + 1) else it }
        }

        fun start(context: Context, source: String, mode: RecordingMode) {
            val intent = Intent(context, RecordingForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SOURCE, source)
                putExtra(EXTRA_MODE, mode.name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val sent = runCatching {
                context.startService(Intent(context, RecordingForegroundService::class.java).setAction(ACTION_STOP))
            }.isSuccess
            if (!sent) {
                _state.value = RecordingUiState(statusText = "Ready · Tap REC")
            }
        }

        fun togglePause(context: Context) {
            context.startService(Intent(context, RecordingForegroundService::class.java).setAction(ACTION_PAUSE_TOGGLE))
        }

        fun bookmark(context: Context, label: String = "Highlight") {
            context.startService(
                Intent(context, RecordingForegroundService::class.java).apply {
                    action = ACTION_BOOKMARK
                    putExtra(EXTRA_LABEL, label)
                }
            )
        }
    }
}
