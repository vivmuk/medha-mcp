package com.medha.shared

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

class MedhaApiClient(private val prefs: MedhaPrefs) {
    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val wavType = "audio/wav".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .build()

    private fun baseUrl(): String = prefs.serverUrl.trimEnd('/')

    private fun authBuilder(url: String): Request.Builder {
        val b = Request.Builder().url(url)
        val tok = prefs.deviceToken
        if (!tok.isNullOrBlank()) {
            b.header("Authorization", "Bearer $tok")
        }
        return b
    }

    private fun execJson(req: Request): JSONObject {
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val obj = try {
                if (raw.isBlank()) JSONObject() else JSONObject(raw)
            } catch (_: Exception) {
                JSONObject().put("raw", raw)
            }
            if (!resp.isSuccessful) {
                val msg = obj.optString("error").ifBlank { "HTTP ${resp.code}" }
                throw IllegalStateException(msg)
            }
            return obj
        }
    }

    fun exchangePairingCode(code: String, deviceName: String, deviceType: String): PairingResult {
        val payload = JSONObject()
            .put("code", code.trim())
            .put("device_name", deviceName)
            .put("device_type", deviceType)
        val req = Request.Builder()
            .url("${baseUrl()}/api/devices/exchange")
            .post(payload.toString().toRequestBody(jsonType))
            .build()
        val res = execJson(req)
        val token = res.getString("token")
        val resolvedUrl = res.optString("serverUrl").ifBlank { baseUrl() }
        prefs.deviceToken = token
        prefs.deviceName = res.optString("deviceName").ifBlank { deviceName }
        prefs.serverUrl = resolvedUrl
        return PairingResult(
            token = token,
            deviceId = res.optString("deviceId"),
            deviceName = prefs.deviceName,
            serverUrl = resolvedUrl
        )
    }

    fun createPairingCode(deviceType: String = "wearos"): String {
        val payload = JSONObject().put("device_type", deviceType)
        val req = authBuilder("${baseUrl()}/api/devices/pair-code")
            .post(payload.toString().toRequestBody(jsonType))
            .build()
        return execJson(req).getString("code")
    }

    fun startRecording(source: String, mode: String, deviceName: String): String {
        val payload = JSONObject()
            .put("source", source)
            .put("mode", mode)
            .put("device_name", deviceName)
        val req = authBuilder("${baseUrl()}/api/recordings/start")
            .post(payload.toString().toRequestBody(jsonType))
            .build()
        return execJson(req).getString("id")
    }

    fun uploadChunk(noteId: String, seq: Int, file: File, durationSec: Int): JSONObject {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("seq", seq.toString())
            .addFormDataPart("duration_sec", durationSec.toString())
            .addFormDataPart("audio", file.name, file.asRequestBody(wavType))
            .build()
        val req = authBuilder("${baseUrl()}/api/recordings/$noteId/chunk")
            .post(body)
            .build()
        return execJson(req)
    }

    fun addBookmark(noteId: String, offsetSec: Int, label: String = "Highlight"): JSONObject {
        val payload = JSONObject()
            .put("offset_sec", offsetSec)
            .put("label", label)
        val req = authBuilder("${baseUrl()}/api/recordings/$noteId/bookmark")
            .post(payload.toString().toRequestBody(jsonType))
            .build()
        return execJson(req)
    }

    fun finishRecording(noteId: String, durationSec: Int, wantTts: Boolean = false): JSONObject {
        val payload = JSONObject()
            .put("duration_sec", durationSec)
            .put("want_tts", wantTts)
        val req = authBuilder("${baseUrl()}/api/recordings/$noteId/finish")
            .post(payload.toString().toRequestBody(jsonType))
            .build()
        return execJson(req)
    }

    fun listNotes(query: String? = null, category: String? = null, limit: Int = 50): List<VoiceNoteSummary> {
        val sb = StringBuilder("${baseUrl()}/api/notes?limit=$limit")
        if (!query.isNullOrBlank()) sb.append("&q=").append(java.net.URLEncoder.encode(query, "UTF-8"))
        if (!category.isNullOrBlank() && category != "All") {
            sb.append("&category=").append(java.net.URLEncoder.encode(category, "UTF-8"))
        }
        val req = authBuilder(sb.toString()).get().build()
        val arr = execJson(req).optJSONArray("notes") ?: JSONArray()
        val out = mutableListOf<VoiceNoteSummary>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val tagsArr = o.optJSONArray("tags")
            val tags = mutableListOf<String>()
            if (tagsArr != null) {
                for (j in 0 until tagsArr.length()) tags.add(tagsArr.optString(j))
            }
            out.add(
                VoiceNoteSummary(
                    id = o.optString("id"),
                    title = o.optString("title", "Untitled Recording"),
                    summary = o.optString("summary", ""),
                    category = o.optString("category", "Personal"),
                    sentiment = o.optString("sentiment", "neutral"),
                    durationSec = o.optInt("duration_sec", 0),
                    source = o.optString("source", "wearos"),
                    createdAt = o.optString("created_at", ""),
                    hasAudio = !o.isNull("audio_key") && o.optString("audio_key").isNotBlank(),
                    polishedText = o.optString("polished_text", ""),
                    rawTranscript = o.optString("raw_transcript", ""),
                    tags = tags
                )
            )
        }
        return out
    }

    fun getNoteDetail(noteId: String): VoiceNoteSummary {
        val res = execJson(authBuilder("${baseUrl()}/api/notes/$noteId").get().build())
        val o = res.getJSONObject("note")
        val itemsArr = res.optJSONArray("actionItems") ?: JSONArray()
        val items = mutableListOf<ActionItemDto>()
        for (i in 0 until itemsArr.length()) {
            val a = itemsArr.getJSONObject(i)
            items.add(
                ActionItemDto(
                    id = a.optLong("id"),
                    noteId = a.optString("note_id").ifBlank { null },
                    text = a.optString("text"),
                    completed = a.optBoolean("completed", false),
                    dueDate = a.optString("due_date").ifBlank { null }
                )
            )
        }
        return VoiceNoteSummary(
            id = o.optString("id"),
            title = o.optString("title", "Untitled Recording"),
            summary = o.optString("summary", ""),
            category = o.optString("category", "Personal"),
            sentiment = o.optString("sentiment", "neutral"),
            durationSec = o.optInt("duration_sec", 0),
            source = o.optString("source", "wearos"),
            createdAt = o.optString("created_at", ""),
            hasAudio = !o.isNull("audio_key") && o.optString("audio_key").isNotBlank(),
            polishedText = o.optString("polished_text", ""),
            rawTranscript = o.optString("raw_transcript", ""),
            actionItems = items
        )
    }

    fun toggleActionItem(id: Long, completed: Boolean) {
        val payload = JSONObject().put("completed", completed)
        val req = authBuilder("${baseUrl()}/api/action-items/$id")
            .patch(payload.toString().toRequestBody(jsonType))
            .build()
        execJson(req)
    }

    fun createTextNote(title: String, text: String, improve: Boolean = true): VoiceNoteSummary {
        val payload = JSONObject()
            .put("title", title)
            .put("text", text)
            .put("improve", improve)
            .put("source", "android")
        val res = execJson(authBuilder("${baseUrl()}/api/notes").post(payload.toString().toRequestBody(jsonType)).build())
        val o = res.getJSONObject("note")
        return VoiceNoteSummary(
            id = o.optString("id"),
            title = o.optString("title"),
            summary = o.optString("summary"),
            category = o.optString("category", "Personal"),
            sentiment = o.optString("sentiment", "neutral"),
            durationSec = 0,
            source = "android",
            createdAt = o.optString("created_at"),
            hasAudio = false,
            polishedText = o.optString("polished_text")
        )
    }

    fun sendAgentMessage(message: String, threadId: String? = null, source: String = "android", wantTts: Boolean = false): HermesReply {
        val payload = JSONObject()
            .put("message", message)
            .put("source", source)
            .put("mirrorTelegram", true)
            .put("wantTts", wantTts)
        if (!threadId.isNullOrBlank()) payload.put("threadId", threadId)
        val res = execJson(authBuilder("${baseUrl()}/api/agent/message").post(payload.toString().toRequestBody(jsonType)).build())
        return parseHermesReply(res)
    }

    fun sendAgentVoice(audioFile: File, source: String = "wearos", wantTts: Boolean = true): HermesReply {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("source", source)
            .addFormDataPart("wantTts", if (wantTts) "1" else "0")
            .addFormDataPart("audio", audioFile.name, audioFile.asRequestBody(wavType))
            .build()
        val req = authBuilder("${baseUrl()}/api/agent/voice?tts=${if (wantTts) 1 else 0}")
            .post(body)
            .build()
        return parseHermesReply(execJson(req))
    }

    fun listAgentThreads(): List<AgentThreadDto> {
        val res = execJson(authBuilder("${baseUrl()}/api/agent/threads").get().build())
        val arr = res.optJSONArray("threads") ?: JSONArray()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            AgentThreadDto(
                id = o.optString("id"),
                title = o.optString("title").ifBlank { "Conversation" },
                model = o.optString("model", "deepseek-v4-1-flash-1214"),
                updatedAt = o.optString("updated_at")
            )
        }
    }

    fun getAgentThreadMessages(threadId: String): List<AgentMessageDto> {
        val res = execJson(authBuilder("${baseUrl()}/api/agent/threads/$threadId").get().build())
        val arr = res.optJSONArray("messages") ?: JSONArray()
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val tcs = o.optJSONArray("tool_calls_json") ?: JSONArray()
            val names = mutableListOf<String>()
            for (j in 0 until tcs.length()) {
                tcs.optJSONObject(j)?.optString("name")?.takeIf { it.isNotBlank() }?.let { names.add(it) }
            }
            AgentMessageDto(
                role = o.optString("role", "assistant"),
                content = o.optString("content"),
                toolNames = names
            )
        }
    }

    private fun parseHermesReply(res: JSONObject): HermesReply {
        val tcs = res.optJSONArray("toolCalls") ?: JSONArray()
        val names = mutableListOf<String>()
        for (i in 0 until tcs.length()) {
            names.add(tcs.getJSONObject(i).optString("name"))
        }
        return HermesReply(
            threadId = res.optString("threadId"),
            transcript = res.optString("transcript").ifBlank { null },
            reply = res.optString("reply"),
            model = res.optString("model"),
            toolNames = names,
            ttsAudioBase64 = res.optString("ttsAudioBase64").ifBlank { null },
            telegramMirrored = res.optBoolean("telegramMirrored", false)
        )
    }
}
