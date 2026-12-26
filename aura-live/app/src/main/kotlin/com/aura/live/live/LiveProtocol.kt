package com.aura.live.live

import android.util.Base64
import com.aura.live.core.AppSettings
import org.json.JSONArray
import org.json.JSONObject

/**
 * Every JSON shape the app sends to, or expects from, the Gemini Live
 * WebSocket API lives here. Keeping the protocol in one place means a future
 * model or field change never leaks into UI or audio code.
 */
object LiveProtocol {

    const val WEBSOCKET_URL =
        "wss://generativelanguage.googleapis.com/ws/" +
            "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    const val INPUT_MIME = "audio/pcm;rate=16000"
    const val OUTPUT_MIME = "audio/pcm;rate=24000"
    const val INPUT_SAMPLE_RATE = 16_000
    const val OUTPUT_SAMPLE_RATE = 24_000

    /** Builds the first frame after the socket opens. */
    fun setupMessage(
        settings: AppSettings,
        systemPrompt: String,
        tools: JSONArray? = null,
        resumeHandle: String? = null
    ): String {
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))

        val speechConfig = JSONObject()
            .put(
                "voiceConfig",
                JSONObject().put(
                    "prebuiltVoiceConfig",
                    JSONObject().put("voiceName", VoiceCatalog.find(settings.voice).name)
                )
            )
        if (settings.languageCode.isNotBlank()) {
            speechConfig.put("languageCode", settings.languageCode)
        }
        generationConfig.put("speechConfig", speechConfig)

        val setup = JSONObject()
            .put("model", "models/${settings.model}")
            .put("generationConfig", generationConfig)
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemPrompt))
                )
            )
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put(
                "realtimeInputConfig",
                JSONObject()
                    .put(
                        "automaticActivityDetection",
                        JSONObject()
                            .put("disabled", false)
                            .put("prefixPaddingMs", 20)
                            .put("silenceDurationMs", 650)
                    )
                    // MAX gates its microphone to silence while the assistant
                    // is audible, so barge-in is handled by the local echo
                    // guard. Server VAD must never cut MAX off on stray noise.
                    .put("activityHandling", "NO_INTERRUPTION")
            )
            .put(
                "sessionResumption",
                if (resumeHandle.isNullOrBlank()) JSONObject()
                else JSONObject().put("handle", resumeHandle)
            )
            .put(
                "contextWindowCompression",
                JSONObject().put("slidingWindow", JSONObject())
            )

        if (tools != null && tools.length() > 0) {
            setup.put("tools", tools)
        }

        return JSONObject().put("setup", setup).toString()
    }

    /** Realtime microphone frame: little-endian PCM16 mono at 16 kHz. */
    fun audioMessage(pcm: ByteArray): String {
        val data = Base64.encodeToString(pcm, Base64.NO_WRAP)
        return JSONObject()
            .put(
                "realtimeInput",
                JSONObject().put(
                    "audio",
                    JSONObject()
                        .put("data", data)
                        .put("mimeType", INPUT_MIME)
                )
            )
            .toString()
    }

    /**
     * One JPEG frame attached to the live session as realtime video input.
     * Used for two explicit user-approved paths: the one-shot screen_look
     * visual snapshot, and frames from the visible screen-share control at
     * most about once per second while sharing is on. Frames are never
     * persisted by MAX.
     */
    fun imageMessage(jpeg: ByteArray): String {
        val data = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        return JSONObject()
            .put(
                "realtimeInput",
                JSONObject().put(
                    "video",
                    JSONObject()
                        .put("data", data)
                        .put("mimeType", "image/jpeg")
                )
            )
            .toString()
    }

    /**
     * One text turn from the client side (`clientContent`). Used only for the
     * mission pilot's internal continuation cue while an explicitly started
     * mission is active. It is a user-role text turn in the Live protocol, so
     * the system prompt and the cue itself label it as an app cue, never as
     * user speech or consent.
     */
    fun clientTextMessage(text: String): String {
        val turn = JSONObject()
            .put("role", "user")
            .put(
                "parts",
                JSONArray().put(JSONObject().put("text", text))
            )
        return JSONObject()
            .put(
                "clientContent",
                JSONObject()
                    .put("turns", JSONArray().put(turn))
                    .put("turnComplete", true)
            )
            .toString()
    }

    /**
     * A function-call result. The client must answer every function call with
     * the same id and name, and a response object containing "result".
     */
    fun toolResponse(callId: String, name: String, result: String): String {
        val response = JSONObject()
            .put("id", callId)
            .put("name", name)
            .put("response", JSONObject().put("result", result))
        return JSONObject()
            .put(
                "toolResponse",
                JSONObject().put("functionResponses", JSONArray().put(response))
            )
            .toString()
    }

    fun parse(serverJson: String): List<ServerEvent> {
        val events = ArrayList<ServerEvent>(4)
        val root = runCatching { JSONObject(serverJson) }.getOrNull() ?: return events

        if (root.has("setupComplete")) events += ServerEvent.SetupComplete

        root.optJSONObject("serverContent")?.let { parseServerContent(it, events) }

        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
            for (index in 0 until calls.length()) {
                val call = calls.optJSONObject(index) ?: continue
                val name = call.optString("name", "")
                if (name.isBlank()) continue
                events += ServerEvent.ToolCallEvent(
                    ToolCall(
                        id = call.optString("id", name),
                        name = name,
                        args = call.optJSONObject("args") ?: JSONObject()
                    )
                )
            }
        }

        root.optJSONObject("sessionResumptionUpdate")?.let { update ->
            val handle = update.optString("newHandle", "")
            if (handle.isNotBlank()) {
                events += ServerEvent.Resumption(
                    handle = handle,
                    resumable = update.optBoolean("resumable", true)
                )
            }
        }

        root.optJSONObject("goAway")?.let { goAway ->
            events += ServerEvent.GoAway(parseDurationMs(goAway.optString("timeLeft", "")))
        }

        return events
    }

    private fun parseServerContent(content: JSONObject, out: MutableList<ServerEvent>) {
        content.optJSONObject("inputTranscription")?.optString("text", "")?.let { text ->
            if (text.isNotBlank()) out += ServerEvent.InputText(text)
        }

        content.optJSONObject("outputTranscription")?.optString("text", "")?.let { text ->
            if (text.isNotBlank()) out += ServerEvent.OutputText(text)
        }

        content.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (index in 0 until parts.length()) {
                val part = parts.optJSONObject(index) ?: continue
                val inline = part.optJSONObject("inlineData")
                if (inline != null) {
                    val mime = inline.optString("mimeType", "")
                    val data = inline.optString("data", "")
                    if (mime.startsWith("audio/pcm") && data.isNotEmpty()) {
                        val pcm = runCatching {
                            Base64.decode(data, Base64.DEFAULT)
                        }.getOrNull()
                        if (pcm != null && pcm.isNotEmpty()) {
                            out += ServerEvent.Audio(pcm)
                        }
                    }
                }
                val text = part.optString("text", "")
                if (text.isNotBlank()) out += ServerEvent.ModelText(text)
            }
        }

        if (content.optBoolean("interrupted", false)) out += ServerEvent.Interrupted
        if (content.optBoolean("turnComplete", false)) out += ServerEvent.TurnComplete
        if (content.optBoolean("generationComplete", false)) {
            out += ServerEvent.GenerationComplete
        }
    }

    private fun parseDurationMs(raw: String): Long {
        if (raw.isBlank()) return 0L
        val seconds = raw.removeSuffix("s").toDoubleOrNull() ?: return 0L
        return (seconds * 1000).toLong()
    }
}

data class ToolCall(
    val id: String,
    val name: String,
    val args: JSONObject
)

sealed class ServerEvent {
    object SetupComplete : ServerEvent()
    object Interrupted : ServerEvent()
    object TurnComplete : ServerEvent()
    object GenerationComplete : ServerEvent()
    class Audio(val pcm: ByteArray) : ServerEvent()
    class InputText(val text: String) : ServerEvent()
    class OutputText(val text: String) : ServerEvent()
    class ModelText(val text: String) : ServerEvent()
    class ToolCallEvent(val call: ToolCall) : ServerEvent()
    class Resumption(val handle: String, val resumable: Boolean) : ServerEvent()
    class GoAway(val timeLeftMs: Long) : ServerEvent()
}
