package com.ailamp.app

import android.util.Log
import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class TtsClient(
    private val ttsBridge: TtsBridge,
    private val baseUrl: String
) {
    companion object {
        private const val TAG = "TtsClient"
    }

    private var webSocket: WebSocket? = null
    private var chatId: String? = null
    private var attachedChatId: String? = null
    private var textBuffer = StringBuilder()
    private var currentJob: Job? = null
    @Volatile private var connectionGeneration = 0
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    @Synchronized
    fun attachToChat(newChatId: String) {
        if (newChatId == attachedChatId) return
        stop()
        attachedChatId = newChatId
        connectAndAttach(newChatId)
    }

    @Synchronized
    fun stop() {
        connectionGeneration++
        currentJob?.cancel()
        currentJob = null
        webSocket?.cancel()
        webSocket = null
        attachedChatId = null
        chatId = null
        textBuffer = StringBuilder()
    }

    private fun connectAndAttach(chatId: String) {
        val generation = ++connectionGeneration
        currentJob?.cancel()
        val jobScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        currentJob = jobScope.launch {
            try {
                val token = fetchToken()
                if (token == null) {
                    Log.e(TAG, "Failed to fetch token")
                    return@launch
                }

                val wsUrl = "${baseUrl.replaceFirst("http://", "ws://")}/?token=$token"

                val wsClient = OkHttpClient.Builder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(0, TimeUnit.SECONDS)
                    .build()

                val request = Request.Builder()
                    .url(wsUrl)
                    .build()

                wsClient.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        synchronized(this@TtsClient) {
                            if (generation != connectionGeneration) {
                                webSocket.cancel()
                                return
                            }
                            this@TtsClient.webSocket = webSocket
                            sendAttach(chatId)
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        handleMessage(generation, text)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        synchronized(this@TtsClient) {
                            if (generation != connectionGeneration) return
                            Log.e(TAG, "WebSocket failure", t)
                            this@TtsClient.webSocket = null
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        synchronized(this@TtsClient) {
                            if (generation != connectionGeneration) return
                            Log.d(TAG, "WebSocket closed: $code $reason")
                            this@TtsClient.webSocket = null
                        }
                    }
                })

            } catch (e: Exception) {
                Log.e(TAG, "connectAndAttach error", e)
            }
        }
    }

    private fun sendAttach(chatId: String) {
        val msg = JSONObject().apply {
            put("type", "attach")
            put("chat_id", chatId)
        }.toString()
        Log.d(TAG, "Sending attach: $msg")
        webSocket?.send(msg)
    }

    @Synchronized
    private fun handleMessage(generation: Int, message: String) {
        if (generation != connectionGeneration) return
        try {
            val json = JSONObject(message)
            val event = json.optString("event", "")

            when (event) {
                "ready" -> {
                    chatId = json.optString("chat_id", null)
                    Log.d(TAG, "Ready, my chat_id: $chatId")
                }
                "attached" -> {
                    Log.d(TAG, "Attached to chat: ${json.optString("chat_id")}")
                }
                "delta" -> {
                    val text = json.optString("text", "")
                    if (text.isNotEmpty()) {
                        textBuffer.append(text)
                        flushSentences(generation)
                    }
                }
                "stream_end" -> {
                    val remainder = textBuffer.toString().trim()
                    textBuffer = StringBuilder()
                    if (remainder.length >= 5) {
                        ttsBridge.speakIfCurrent(remainder) { generation == connectionGeneration }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "handleMessage error", e)
        }
    }

    /**
     * Ищет в буфере законченные предложения и отправляет их в TTS.
     */
    private fun flushSentences(generation: Int) {
        val content = textBuffer.toString()
        val sentenceEnd = findSentenceBoundary(content)
        if (sentenceEnd > 0) {
            val sentence = content.substring(0, sentenceEnd).trim()
            if (sentence.length >= 5) {
                ttsBridge.speakIfCurrent(sentence) { generation == connectionGeneration }
            }
            // Оставляем остаток в буфере
            textBuffer = StringBuilder(content.substring(sentenceEnd))
        }
    }

    /**
     * Ищет границу предложения: . ! ? за которыми следует пробел или конец строки.
     * Возвращает индекс символа после знака препинания (включая пробел),
     * или -1 если граница не найдена.
     */
    private fun findSentenceBoundary(text: String): Int {
        val match = Regex("""[.!?](?:\s|$)""").find(text)
        return if (match != null) match.range.last + 1 else -1
    }

    private fun fetchToken(): String? {
        return try {
            val request = Request.Builder()
                .url("$baseUrl/webui/bootstrap")
                .build()
            val response = httpClient.newCall(request).execute()
            val body = response.body?.string()
            if (body != null) {
                val json = JSONObject(body)
                json.optString("token", null)
            } else null
        } catch (e: Exception) {
            Log.e(TAG, "fetchToken error", e)
            null
        }
    }
}
