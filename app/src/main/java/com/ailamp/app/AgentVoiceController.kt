package com.ailamp.app

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import com.chaquo.python.Python
import org.json.JSONArray
import java.io.IOException
import java.text.BreakIterator

/** Owns the audio and conversation state. Commands and recognizer callbacks run on the main thread. */
internal class AgentVoiceController(private val context: Context) {
    data class State(
        val draft: String = "",
        val reply: String = "",
        val status: String = "",
        val showingReply: Boolean = false,
        val showText: Boolean = false,
        val waiting: Boolean = false,
        val playing: Boolean = false,
        val dictating: Boolean = false,
        val canStop: Boolean = true,
        val canSend: Boolean = false,
        val canEdit: Boolean = false,
        val inputLevel: Float = 0f,
        val showDraftPanel: Boolean = false,
        val waitingChatId: String? = null,
    )

    private data class DraftEdit(val index: Int, val original: String, val remaining: String)
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val preferences = VoiceSettings.preferences(context)
    private val transport = VoiceChatTransport(context)
    private val currentState = MutableStateFlow(State())
    val state = currentState.asStateFlow()
    private var isOpen = false
    private var panelVisible = false
    private var headsetChatId: String? = null
    private var headsetDictation = false
    private var showDraftPanel = false

    fun selectHeadsetChat(chat: String?) {
        headsetChatId = chat
    }

    fun setPanelVisible(visible: Boolean) {
        panelVisible = visible
        if (!visible && showingReply && showText && reply.isNotBlank()) {
            showText = false
            speakReply()
        }
    }

    fun acknowledgeDraftPanel() {
        if (!showDraftPanel) return
        showDraftPanel = false
        publish()
    }

    fun takeCreatedChat(): String? = createdChatId.also { createdChatId = null }
    private var showingReply = false
    private var status = ""
    private var undo: DraftEdit? = null
    private var inputLevel = 0f
    private var headsetSession: MediaSession? = null
    private var communicationAudio: AudioManager? = null
    private var headsetDeviceId: Int? = null
    private var routeStart: Job? = null
    private var tts: TtsBridge? = null
    private var chatId: String? = null
    private var createdChatId: String? = null
    private var speech: SpeechRecognizer? = null
    private var turn: Job? = null
    private val phrases = mutableListOf<String>()
    private var partial = ""
    private var finishing = false
    private var sendAfterRecognition = false
    private var dictating = false
    private var pauseSeconds = 0
    private var silence: Job? = null
    private var pauseArmed = false
    private var pendingSpeech = false
    private var touchActive = false
    private var restart: Job? = null
    private var finalizeRecognition: Job? = null
    private var stopRequested = false
    private var waiting = false
    private var sendWhenReady = false
    private var reply = ""
    private var spokenIntroduction: String? = null
    private var showText = false
    private var playing = false

    fun open(chat: String?) {
        if (isOpen && (chatId == chat || dictating || waiting || playing || showDraftPanel || phrases.isNotEmpty())) return
        isOpen = true
        chatId = chat
        showRecording()
        val language = VoiceSettings.recognitionLanguage(context)
        scope.launch(Dispatchers.IO) {
            val warmed = voiceGateway("warm_voice_turn", chat, language)
            Log.d("AILampVoice", "Voice predictor warmup: ${warmed ?: "gateway unavailable"}")
        }
    }

    fun close(): String? {
        isOpen = false
        panelVisible = false
        showDraftPanel = false
        setHeadsetControls(false)
        val newChat = createdChatId
        createdChatId = null
        chatId = null
        turn?.cancel()
        turn = null
        waiting = false
        sendWhenReady = false
        endDictation()
        touchActive = false
        tts?.destroy()
        tts = null
        playing = false
        showRecording()
        return newChat
    }

    fun setHeadsetControls(enabled: Boolean) {
        if (!enabled) {
            headsetSession?.release()
            headsetSession = null
            return
        }
        if (headsetSession != null) return
        headsetSession = MediaSession(context, "AI-Lamp Voice").apply {
            setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE)
                .setState(PlaybackState.STATE_PAUSED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
                .build())
            setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    return (event != null && handleHeadsetKey(event)) || super.onMediaButtonEvent(mediaButtonIntent)
                }
            })
            isActive = true
        }
    }

    fun handleHeadsetKey(event: KeyEvent, onPermissionNeeded: (() -> Unit)? = null): Boolean {
        if (headsetSession == null) return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> Unit
            else -> return false
        }
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (!panelVisible && !dictating && !waiting && !playing) open(headsetChatId)
            if (!prepareMicrophone()) return true
            val locked = context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked
            Log.d("AILampVoice", "Headset requested dictation: key=${event.keyCode}, locked=$locked")
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startListening(fromHeadset = true)
            } else {
                onPermissionNeeded?.invoke() ?: showPermissionError()
            }
        }
        return true
    }

    private fun selectHeadsetInput(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        if (audio.mode != AudioManager.MODE_NORMAL) return false
        val headset = audio.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLE_HEADSET || it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        } ?: return false
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        if (!audio.setCommunicationDevice(headset)) {
            audio.mode = AudioManager.MODE_NORMAL
            return false
        }
        communicationAudio = audio
        headsetDeviceId = headset.id
        return true
    }

    fun prepareMicrophone(): Boolean {
        if (!isOpen || dictating) return false
        if (showingReply) showRecording()
        return true
    }

    fun setTouchActive(active: Boolean) {
        touchActive = active
        if (pauseArmed) armSilence()
    }

    fun toggleReplyMode() = setReplyMode(!showText, remember = true)

    private fun showRecording() {
        tts?.stop()
        undo = null
        phrases.clear()
        partial = ""
        reply = ""
        spokenIntroduction = null
        showingReply = false
        showStatus("")
    }

    private fun showStatus(message: String) {
        status = message
        publish()
    }

    private fun updateInputLevel(level: Float) {
        inputLevel = level
        currentState.value = currentState.value.copy(inputLevel = level)
    }

    private fun publish() {
        val draft = if (partial.isBlank()) phrases.joinToString(" ")
            else (phrases + partial).joinToString(" ")
        currentState.value = State(
            draft, reply, status, showingReply, showText, waiting, playing, dictating,
            !stopRequested, draft.isNotBlank() && !sendAfterRecognition,
            phrases.isNotEmpty() && !sendAfterRecognition, inputLevel, showDraftPanel,
            chatId.takeIf { waiting },
        )
    }

    fun startListening(fromHeadset: Boolean = false) {
        if (!isOpen || showingReply || dictating) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            showStatus(context.getString(R.string.voice_unavailable))
            return
        }
        tts?.stop()
        showStatus("")
        pauseSeconds = preferences.getInt(VoiceSettings.DICTATION_PAUSE, VoiceSettings.DEFAULT_DICTATION_PAUSE)
        headsetDictation = fromHeadset
        dictating = true
        val headsetInput = fromHeadset && selectHeadsetInput()
        if (fromHeadset) Log.d("AILampVoice", "Bluetooth microphone route selected: $headsetInput")
        if (headsetInput) {
            publish()
            routeStart = scope.launch {
                delay(250)
                routeStart = null
                beginRecognition()
            }
        } else {
            beginRecognition()
        }
    }

    private fun beginRecognition() {
        if (!dictating || speech != null) return
        try {
            val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
            speech = recognizer
            publish()
            recognizer.setRecognitionListener(listenerFor(recognizer))
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, VoiceSettings.recognitionLanguage(context))
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            recognizer.startListening(intent)
        } catch (error: RuntimeException) {
            Log.w("AILampVoice", "Speech recognizer failed to start: ${error.javaClass.simpleName}")
            releaseRecognizer()
            if (!pauseArmed) {
                endDictation()
                showStatus(context.getString(R.string.voice_start_failed))
            }
            publish()
        }
    }

    private fun listenerFor(recognizer: SpeechRecognizer) = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (speech == recognizer) Log.d("AILampVoice", "Speech recognizer ready")
        }
        override fun onBeginningOfSpeech() {
            if (speech != recognizer || finishing || stopRequested) return
            Log.d("AILampVoice", "Speech detected in current recognition segment")
            pendingSpeech = true
            if (pauseArmed) {
                // A new phrase owns the microphone until its results or error arrive.
                silence?.cancel()
                silence = null
            }
        }
        override fun onRmsChanged(rmsdB: Float) {
            if (speech == recognizer && !finishing) updateInputLevel((rmsdB + 2f) / 12f)
        }
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            if (speech != recognizer) return
            finishing = true
            updateInputLevel(0f)
            publish()
        }
        override fun onPartialResults(partialResults: Bundle?) {
            if (speech != recognizer) return
            val text = transcription(partialResults)
            if (text.isNotBlank() && text != partial) {
                partial = text
                // Confirmed words cancel the deadline. Speech onset alone gets a short grace period.
                if (!finishing && !stopRequested) cancelSilence()
            }
            publish()
        }
        override fun onResults(results: Bundle?) {
            if (speech != recognizer) return
            pendingSpeech = false
            val text = transcription(results).ifBlank { partial }
            Log.d("AILampVoice", "Speech recognition completed: hasText=${text.isNotBlank()}")
            if (stopRequested || pauseSeconds == 0) {
                completeDictation(text)
                return
            }
            if (text.isBlank() && !pauseArmed) {
                completeDictation("")
                return
            }
            if (text.isNotBlank()) {
                phrases.add(text)
            }
            if (text.isNotBlank() || silence == null) armSilence()
            resumeRecognition()
        }

        override fun onError(error: Int) {
            if (speech != recognizer) return
            Log.w("AILampVoice", "Speech recognition error: $error")
            pendingSpeech = false
            val noSpeech = error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (stopRequested) {
                completeDictation(partial)
                return
            }
            if (pauseSeconds > 0 && noSpeech && (pauseArmed || partial.isNotBlank())) {
                if (partial.isNotBlank()) {
                    phrases.add(partial)
                }
                if (partial.isNotBlank() || silence == null) armSilence()
                resumeRecognition()
                return
            }
            if (pauseArmed) {
                // A failed attempt to resume listening must not cancel a completed draft.
                releaseRecognizer()
                if (silence == null) armSilence()
                publish()
                return
            }
            if (partial.isNotBlank()) phrases.add(partial)
            endDictation()
            publish()
            showStatus(when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                    context.getString(R.string.voice_no_match)
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> context.getString(R.string.voice_mic_denied)
                else -> context.getString(R.string.voice_recognition_failed)
            })
        }
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun cancelSilence() {
        pauseArmed = false
        silence?.cancel()
        silence = null
    }

    private fun armSilence() {
        if (pauseSeconds <= 0 || stopRequested) return
        cancelSilence()
        pauseArmed = true
        if (touchActive || pendingSpeech) return
        silence = scope.launch {
            delay(pauseSeconds * 1000L)
            silence = null
            pauseArmed = false
            Log.d("AILampVoice", "Dictation completed after ${pauseSeconds}s without a new phrase")
            completeDictation(partial)
        }
    }

    private fun resumeRecognition() {
        releaseRecognizer()
        publish()
        restart = scope.launch {
            delay(100)
            if (restoreHeadsetRoute()) delay(250)
            restart = null
            beginRecognition()
        }
    }

    private fun restoreHeadsetRoute(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val audio = communicationAudio ?: return false
        val deviceId = headsetDeviceId ?: return false
        if (audio.communicationDevice?.id == deviceId) return false
        val headset = audio.availableCommunicationDevices.firstOrNull { it.id == deviceId } ?: return false
        if (audio.mode == AudioManager.MODE_NORMAL) audio.mode = AudioManager.MODE_IN_COMMUNICATION
        if (audio.mode != AudioManager.MODE_IN_COMMUNICATION) return false
        val restored = audio.setCommunicationDevice(headset)
        Log.d("AILampVoice", "Bluetooth microphone route restored for next segment: $restored")
        return restored
    }

    private fun completeDictation(text: String) {
        val send = sendAfterRecognition || sendWhenReady ||
            preferences.getBoolean("voice_chat_auto_send", false)
        if (text.isNotBlank()) phrases.add(text)
        val needsPanel = headsetDictation && !panelVisible && !send && phrases.isNotEmpty()
        endDictation()
        if (needsPanel) {
            // Queue the feedback before publishing the request to open the panel.
            voiceOutput().speakVoiceReply(context.getString(R.string.voice_manual_send_open_app)) {}
            showDraftPanel = true
        }
        publish()
        if (send && phrases.isNotEmpty()) sendDraft()
        else if (phrases.isEmpty()) showStatus(context.getString(R.string.voice_no_match))
    }

    private fun endDictation() {
        dictating = false
        stopRequested = false
        sendAfterRecognition = false
        cancelSilence()
        restart?.cancel()
        restart = null
        finalizeRecognition?.cancel()
        finalizeRecognition = null
        routeStart?.cancel()
        routeStart = null
        releaseRecognizer()
        communicationAudio?.let { audio ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audio.clearCommunicationDevice()
            audio.mode = AudioManager.MODE_NORMAL
        }
        communicationAudio = null
        headsetDeviceId = null
    }

    private fun transcription(results: Bundle?): String =
        results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull()?.trim().orEmpty()

    fun requestSend() {
        if (!dictating) {
            sendDraft()
        } else {
            sendAfterRecognition = true
            finishRecording()
            publish()
        }
    }

    fun removeFromDraft(wordOnly: Boolean): Boolean {
        if (!isOpen || showingReply || sendAfterRecognition || phrases.isEmpty()) return false
        if (pauseArmed) armSilence()
        val index = phrases.lastIndex
        val original = phrases[index]
        val remaining = if (wordOnly) withoutLastWord(original) else ""
        if (remaining.isEmpty()) phrases.removeAt(index) else phrases[index] = remaining
        undo = DraftEdit(index, original, remaining)
        if (sendWhenReady && phrases.isEmpty()) {
            sendWhenReady = false
            status = ""
        }
        publish()
        return true
    }

    fun undoDraftEdit() {
        val edit = undo ?: return
        if (!isOpen || showingReply) return
        undo = null
        if (edit.remaining.isEmpty()) {
            phrases.add(edit.index.coerceAtMost(phrases.size), edit.original)
        } else if (phrases.getOrNull(edit.index) == edit.remaining) {
            phrases[edit.index] = edit.original
        }
        if (pauseArmed) armSilence()
        publish()
    }

    private fun withoutLastWord(phrase: String): String {
        val words = BreakIterator.getWordInstance(context.resources.configuration.locales[0])
        words.setText(phrase)
        var end = words.last()
        var start = words.previous()
        while (start != BreakIterator.DONE) {
            if (phrase.substring(start, end).codePoints().anyMatch(Character::isLetterOrDigit)) {
                return phrase.substring(0, start).trimEnd()
            }
            end = start
            start = words.previous()
        }
        // Keep punctuation-only or emoji-only fragments editable as well.
        val text = phrase.trimEnd()
        return text.dropLastWhile { !it.isWhitespace() }.trimEnd()
    }

    fun finishRecording() {
        if (!dictating || stopRequested) return
        stopRequested = true
        cancelSilence()
        val recognizer = speech
        if (recognizer == null) {
            completeDictation(partial)
            return
        }
        // Give the service one brief chance to return its final text on swipe.
        finalizeRecognition = scope.launch {
            delay(700)
            finalizeRecognition = null
            completeDictation(partial)
        }
        if (!finishing) {
            finishing = true
            updateInputLevel(0f)
            publish()
            try {
                recognizer.stopListening()
            } catch (_: RuntimeException) {
                completeDictation(partial)
            }
        }
    }

    fun showPermissionError() = showStatus(context.getString(R.string.voice_mic_permission))

    fun pauseRecording() {
        if (!dictating) return
        if (partial.isNotBlank()) phrases.add(partial)
        endDictation()
        publish()
        sendWhenReady = false
        showStatus(context.getString(R.string.voice_stopped))
    }

    private fun sendDraft() {
        if (!isOpen) return
        val target = chatId
        if (phrases.isEmpty() || showingReply) return
        if (waiting) {
            sendWhenReady = true
            showStatus(context.getString(R.string.voice_send_queued))
            return
        }
        sendWhenReady = false
        showDraftPanel = false
        undo = null
        val text = phrases.joinToString(" ")
        showingReply = true
        waiting = true
        reply = ""
        spokenIntroduction = null
        showText = panelVisible && preferences.getBoolean("voice_chat_text_replies", false)
        showStatus(context.getString(if (target == null) R.string.voice_creating_chat else R.string.voice_waiting))
        turn = scope.launch {
            val currentTurn = coroutineContext[Job]
            try {
                val language = VoiceSettings.recognitionLanguage(context)
                val introduction = if (!showText) prepareIntroduction(text, language, target) else null
                val outgoing = if (!showText && introduction != null &&
                    voiceOutput().queueVoiceIntroduction(introduction.first)
                ) {
                    spokenIntroduction = introduction.first
                    Log.d("AILampVoice", "Voice introduction queued")
                    introduction.second
                } else {
                    if (!showText) Log.d("AILampVoice", "Voice turn proceeding without introduction")
                    text
                }
                reply = withTimeout(120_000) {
                    transport.send(target, outgoing) { id ->
                        if (turn == currentTurn && isOpen) {
                            chatId = id
                            createdChatId = id
                            if (headsetChatId == target) headsetChatId = id
                            if (showingReply) showStatus(context.getString(R.string.voice_waiting))
                        }
                    }
                }
                val completedChat = chatId
                if (completedChat != null && reply.isNotBlank()) {
                    val completedReply = reply
                    val spoken = spokenIntroduction.orEmpty()
                    withContext(Dispatchers.IO) {
                        voiceGateway("complete_voice_turn", completedChat, target == null,
                            text, completedReply, spoken, language)
                    }
                }
                if (!showingReply) return@launch
                if (reply.isBlank()) showStatus(context.getString(R.string.voice_empty_reply))
                else {
                    showStatus("")
                    if (!panelVisible) showText = false
                    if (!showText) speakReply()
                }
            } catch (_: TimeoutCancellationException) {
                if (showingReply) showStatus(context.getString(R.string.voice_timeout))
            } catch (error: CancellationException) {
                throw error
            } catch (error: IOException) {
                if (showingReply) showStatus(error.message ?: context.getString(R.string.voice_reply_failed))
            } catch (_: Exception) {
                if (showingReply) showStatus(context.getString(R.string.voice_connection_failed))
            } finally {
                if (turn == coroutineContext[Job]) {
                    turn = null
                    waiting = false
                    if (showingReply && target == null && chatId == null) {
                        val failure = status
                        val draft = phrases.toList()
                        showRecording()
                        phrases.addAll(draft)
                        publish()
                        showStatus(failure)
                    } else if (!showingReply && sendWhenReady && !dictating) {
                        sendDraft()
                    } else {
                        publish()
                    }
                }
            }
        }
    }

    private fun voiceGateway(method: String, vararg args: Any?): String? {
        return try {
            if (!Python.isStarted()) null
            else Python.getInstance().getModule("start_gateway").callAttr(method, *args)?.toString()
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Log.w("AILampVoice", "Voice predictor unavailable: ${error.javaClass.simpleName}")
            null
        }
    }

    private suspend fun prepareIntroduction(text: String, language: String, chat: String?): Pair<String, String>? {
        // A slow Python call cannot delay sending the ordinary model request.
        val preview = scope.async(Dispatchers.IO) {
            voiceGateway("prepare_voice_turn", text, language, chat)
        }
        try {
            val result = withTimeoutOrNull(120L) { preview.await() }
            return if (result == null || result == "null") null
            else runCatching { JSONArray(result).let { it.getString(0) to it.getString(1) } }.getOrNull()
        } finally {
            preview.cancel()
        }
    }

    private fun setReplyMode(text: Boolean, remember: Boolean) {
        if (!showingReply || showText == text) return
        showText = text
        if (remember) preferences.edit().putBoolean("voice_chat_text_replies", text).apply()
        if (text) tts?.stop()
        else if (reply.isNotBlank()) speakReply()
        publish()
    }

    private fun voiceOutput(): TtsBridge {
        val engine = tts ?: TtsBridge(context) { active ->
            playing = active
            publish()
        }.also {
            tts = it
            it.setVoiceChat(true)
        }
        engine.reloadSettings()
        return engine
    }

    private fun speakReply() {
        val speech = spokenIntroduction?.let { SpeechText.withoutRepeatedIntroduction(reply, it) } ?: reply
        if (speech.isBlank()) return
        voiceOutput().speakVoiceReply(speech) onFinished@{ success ->
            if (!isOpen || !showingReply || showText) return@onFinished
            if (success) showRecording()
            else {
                setReplyMode(text = true, remember = false)
                showStatus(context.getString(R.string.voice_playback_failed))
            }
        }
    }

    private fun releaseRecognizer() {
        val current = speech
        speech = null
        finishing = false
        pendingSpeech = false
        partial = ""
        inputLevel = 0f
        current?.destroy()
    }

    fun destroy() {
        close()
        scope.cancel()
    }
}
