package com.aura.live.live

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Thin, single-use WebSocket wrapper. One instance represents one connection
 * attempt; reconnects create a fresh instance so late callbacks can never leak
 * into a newer session.
 */
class GeminiLiveClient(private val listener: Listener) {

    interface Listener {
        fun onSetupComplete()
        fun onAudio(pcm: ByteArray)
        fun onInputText(text: String)
        fun onOutputText(text: String)
        fun onInterrupted()
        fun onTurnComplete()
        fun onToolCall(call: ToolCall)
        fun onResumption(handle: String, resumable: Boolean)
        fun onGoAway(timeLeftMs: Long)
        fun onFailure(message: String)
        fun onClosed()
    }

    private val httpClient = sharedClient()
    private var socket: WebSocket? = null
    private var setupJson: String? = null

    @Volatile
    private var closedByClient = false

    fun connect(apiKey: String, setup: String) {
        setupJson = setup
        val url = buildString {
            append(LiveProtocol.WEBSOCKET_URL)
            append("?key=")
            append(URLEncoder.encode(apiKey, "UTF-8"))
        }
        val request = Request.Builder().url(url).build()
        socket = httpClient.newWebSocket(request, SocketListener())
    }

    fun sendAudio(pcm: ByteArray): Boolean = send(LiveProtocol.audioMessage(pcm))

    fun sendImage(jpeg: ByteArray): Boolean = send(LiveProtocol.imageMessage(jpeg))

    fun sendToolResponse(callId: String, name: String, result: String): Boolean =
        send(LiveProtocol.toolResponse(callId, name, result))

    /** Sends one app-originated text turn (mission pilot continuation cue). */
    fun sendClientText(text: String): Boolean =
        send(LiveProtocol.clientTextMessage(text))

    fun send(payload: String): Boolean = socket?.send(payload) == true

    fun close() {
        closedByClient = true
        socket?.close(1000, "client closed")
        socket = null
    }

    private inner class SocketListener : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            setupJson?.let { webSocket.send(it) }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            dispatch(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            dispatch(bytes.utf8())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!closedByClient) listener.onClosed()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (closedByClient) return
            val detail = response?.let { "HTTP ${it.code}" } ?: t.message
            listener.onFailure(detail ?: t.javaClass.simpleName)
        }
    }

    private fun dispatch(text: String) {
        for (event in LiveProtocol.parse(text)) {
            when (event) {
                is ServerEvent.SetupComplete -> listener.onSetupComplete()
                is ServerEvent.Audio -> listener.onAudio(event.pcm)
                is ServerEvent.InputText -> listener.onInputText(event.text)
                is ServerEvent.OutputText -> listener.onOutputText(event.text)
                is ServerEvent.Interrupted -> listener.onInterrupted()
                is ServerEvent.TurnComplete -> listener.onTurnComplete()
                is ServerEvent.ToolCallEvent -> listener.onToolCall(event.call)
                is ServerEvent.Resumption ->
                    listener.onResumption(event.handle, event.resumable)
                is ServerEvent.GoAway -> listener.onGoAway(event.timeLeftMs)
                is ServerEvent.GenerationComplete -> Unit
                is ServerEvent.ModelText -> Unit
            }
        }
    }

    private companion object {
        var client: OkHttpClient? = null

        fun sharedClient(): OkHttpClient {
            client?.let { return it }
            val created = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
            client = created
            return created
        }
    }
}
