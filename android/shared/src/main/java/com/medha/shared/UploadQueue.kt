package com.medha.shared

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Disk-backed durable upload queue for sequential WAV chunks + finish signal.
 * Never deletes a local .wav chunk until the server confirms HTTP 200.
 */
class UploadQueue(context: Context) {
    private val appCtx = context.applicationContext
    private val queueFile = File(appCtx.filesDir, "medha_upload_queue.json")
    private val lock = Any()

    fun enqueueChunk(chunk: PendingChunk) {
        synchronized(lock) {
            val arr = readAll()
            arr.put(
                JSONObject()
                    .put("type", "chunk")
                    .put("localSessionId", chunk.localSessionId)
                    .put("remoteNoteId", chunk.remoteNoteId ?: JSONObject.NULL)
                    .put("seq", chunk.seq)
                    .put("filePath", chunk.filePath)
                    .put("durationSec", chunk.durationSec)
                    .put("source", chunk.source)
                    .put("mode", chunk.mode)
            )
            writeAll(arr)
        }
        scheduleWorker(appCtx)
    }

    fun enqueueFinish(localSessionId: String, remoteNoteId: String?, durationSec: Int, source: String, mode: String) {
        synchronized(lock) {
            val arr = readAll()
            arr.put(
                JSONObject()
                    .put("type", "finish")
                    .put("localSessionId", localSessionId)
                    .put("remoteNoteId", remoteNoteId ?: JSONObject.NULL)
                    .put("durationSec", durationSec)
                    .put("source", source)
                    .put("mode", mode)
            )
            writeAll(arr)
        }
        scheduleWorker(appCtx)
    }

    fun enqueueBookmark(localSessionId: String, remoteNoteId: String?, offsetSec: Int, label: String) {
        synchronized(lock) {
            val arr = readAll()
            arr.put(
                JSONObject()
                    .put("type", "bookmark")
                    .put("localSessionId", localSessionId)
                    .put("remoteNoteId", remoteNoteId ?: JSONObject.NULL)
                    .put("offsetSec", offsetSec)
                    .put("label", label)
            )
            writeAll(arr)
        }
        scheduleWorker(appCtx)
    }

    fun bindRemoteSession(localSessionId: String, remoteNoteId: String) {
        synchronized(lock) {
            val arr = readAll()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                if (obj.optString("localSessionId") == localSessionId) {
                    obj.put("remoteNoteId", remoteNoteId)
                }
            }
            writeAll(arr)
        }
    }

    fun peek(): JSONObject? = synchronized(lock) {
        val arr = readAll()
        if (arr.length() == 0) null else arr.getJSONObject(0)
    }

    fun popFirst() = synchronized(lock) {
        val arr = readAll()
        if (arr.length() == 0) return@synchronized
        val next = JSONArray()
        for (i in 1 until arr.length()) next.put(arr.get(i))
        writeAll(next)
    }

    private fun readAll(): JSONArray {
        return try {
            if (!queueFile.exists()) JSONArray() else JSONArray(queueFile.readText())
        } catch (_: Exception) {
            JSONArray()
        }
    }

    private fun writeAll(arr: JSONArray) {
        queueFile.parentFile?.mkdirs()
        queueFile.writeText(arr.toString())
    }

    companion object {
        private const val WORK_NAME = "medha_chunk_uploader"

        fun scheduleWorker(context: Context) {
            val req = OneTimeWorkRequestBuilder<ChunkUploadWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
        }
    }
}

class ChunkUploadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefs = MedhaPrefs(applicationContext)
        if (!prefs.isPaired) return Result.retry()

        val api = MedhaApiClient(prefs)
        val queue = UploadQueue(applicationContext)

        while (true) {
            val item = queue.peek() ?: break
            val localId = item.optString("localSessionId")
            var remoteId = item.optString("remoteNoteId").takeIf { it.isNotBlank() && it != "null" }
            val source = item.optString("source", "wearos")
            val mode = item.optString("mode", "note")

            try {
                if (remoteId == null) {
                    remoteId = api.startRecording(source, mode, prefs.deviceName)
                    queue.bindRemoteSession(localId, remoteId)
                }

                when (item.optString("type")) {
                    "chunk" -> {
                        val file = File(item.optString("filePath"))
                        val seq = item.optInt("seq", 0)
                        val dur = item.optInt("durationSec", 60)
                        if (file.exists() && file.length() > 44) {
                            api.uploadChunk(remoteId, seq, file, dur)
                            file.delete()
                            RecordingForegroundService.notifyChunkUploaded()
                        }
                        queue.popFirst()
                    }
                    "bookmark" -> {
                        api.addBookmark(
                            remoteId,
                            item.optInt("offsetSec", 0),
                            item.optString("label", "Highlight")
                        )
                        queue.popFirst()
                    }
                    "finish" -> {
                        api.finishRecording(
                            remoteId,
                            item.optInt("durationSec", 0),
                            wantTts = (mode == "agent")
                        )
                        queue.popFirst()
                        // Clean up local session folder once fully confirmed
                        File(applicationContext.filesDir, "chunks/$localId").deleteRecursively()
                    }
                    else -> queue.popFirst()
                }
            } catch (_: Exception) {
                return Result.retry()
            }
        }
        return Result.success()
    }
}
