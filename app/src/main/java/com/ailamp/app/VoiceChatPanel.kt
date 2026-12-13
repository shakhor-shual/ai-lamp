package com.ailamp.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.graphics.Bitmap
import android.view.KeyEvent
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import com.chaquo.python.Python
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class VoiceChatPanel(
    private val activity: AppCompatActivity,
    val view: VoiceChatGestureLayout,
    private val onClose: () -> Unit,
    private val onMicrophone: () -> Unit,
    private val onVoiceState: (AgentVoiceController.State, Boolean) -> Unit,
) {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val preferences = VoiceSettings.preferences(activity)
    private val heading = view.findViewById<TextView>(R.id.voice_chat_heading)
    private val status = view.findViewById<TextView>(R.id.voice_chat_status)
    private val recording = view.findViewById<View>(R.id.voice_chat_recording)
    private val response = view.findViewById<View>(R.id.voice_chat_reply)
    private val transcriptScroll = view.findViewById<ScrollView>(R.id.voice_chat_transcript_scroll)
    private val prompt = view.findViewById<TextView>(R.id.voice_chat_prompt)
    private val replyScroll = view.findViewById<ScrollView>(R.id.voice_chat_reply_scroll)
    private val answer = view.findViewById<TextView>(R.id.voice_chat_answer)
    private val avatar = view.findViewById<ImageView>(R.id.voice_chat_avatar)
    private val inputWave = view.findViewById<VoiceWaveView>(R.id.voice_chat_input_wave)
    private val outputWave = view.findViewById<VoiceWaveView>(R.id.voice_chat_output_wave)
    private val microphone = view.findViewById<ImageButton>(R.id.voice_chat_mic)
    private val sendButton = view.findViewById<ImageButton>(R.id.voice_chat_send)
    private val autoSend = view.findViewById<SwitchCompat>(R.id.voice_chat_autosend)
    private val replyMode = view.findViewById<ImageButton>(R.id.voice_chat_text_mode)
    private data class VoiceProfile(val agentName: String?, val avatar: Bitmap?, val userName: String?)

    private var profileLoad: Job? = null
    private var agentName: String? = null
    private var userName: String? = null
    private var undoNotice: Snackbar? = null
    private var binding = false
    private var requestedChat: String? = null
    private var panelResumed = false
    private var service: AgentBackgroundService.VoiceBinder? = null
    private val controller get() = service?.controller
    private var stateCollection: Job? = null
    private var state = AgentVoiceController.State()
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val connection = binder as AgentBackgroundService.VoiceBinder
            service = connection
            val voice = connection.controller
            voice.selectHeadsetChat(requestedChat)
            if (isOpen) voice.open(requestedChat)
            if (panelResumed) resumeHeadsetControls()
            stateCollection?.cancel()
            stateCollection = scope.launch { voice.state.collect(::receiveState) }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            stateCollection?.cancel()
            service = null
            render(AgentVoiceController.State(status = activity.getString(R.string.voice_gateway_unavailable)))
        }
    }

    val isOpen get() = view.isVisible

    init {
        view.findViewById<View>(R.id.voice_chat_close).setOnClickListener { onClose() }
        TooltipCompat.setTooltipText(sendButton, sendButton.contentDescription)
        autoSend.isChecked = preferences.getBoolean("voice_chat_auto_send", false)
        autoSend.setOnCheckedChangeListener { _, enabled ->
            preferences.edit().putBoolean("voice_chat_auto_send", enabled).apply()
        }
        microphone.setOnClickListener {
            if (state.dictating) controller?.finishRecording()
            else requestMicrophone()
        }
        sendButton.setOnClickListener { controller?.requestSend() }
        view.onTouchActive = { active -> controller?.setTouchActive(active) }
        view.setSwipeActions(
            canSwipe = { swipe ->
                when (swipe) {
                    VoiceChatSwipe.UP -> sendButton.isEnabled
                    VoiceChatSwipe.LEFT, VoiceChatSwipe.DOWN -> recording.isVisible && state.canEdit
                }
            },
            onSwipe = { swipe ->
                when (swipe) {
                    VoiceChatSwipe.UP -> controller?.requestSend()
                    VoiceChatSwipe.LEFT -> removeFromDraft(wordOnly = true)
                    VoiceChatSwipe.DOWN -> removeFromDraft(wordOnly = false)
                }
            },
        )
        replyMode.setOnClickListener { controller?.toggleReplyMode() }
    }

    fun selectHeadsetChat(chat: String?) {
        requestedChat = chat
        controller?.selectHeadsetChat(chat)
    }

    private fun connectService() {
        if (binding) return
        binding = activity.bindService(
            Intent(activity, AgentBackgroundService::class.java), serviceConnection, Context.BIND_AUTO_CREATE,
        )
        if (!binding && isOpen) {
            render(AgentVoiceController.State(status = activity.getString(R.string.voice_gateway_unavailable)))
        }
    }

    private fun receiveState(next: AgentVoiceController.State) {
        if (isOpen) render(next)
        onVoiceState(next, panelResumed)
    }

    fun open(chat: String?, resumeDraft: Boolean = false) {
        if (!resumeDraft) selectHeadsetChat(chat)
        agentName = null
        userName = null
        view.findViewById<VoiceControlDock>(R.id.voice_chat_dock).applyAppearance()
        view.keepScreenOn = preferences.getBoolean(VoiceSettings.KEEP_VOICE_SCREEN_ON, true)
        view.isVisible = true
        controller?.let { voice ->
            if (!resumeDraft) voice.open(chat)
            voice.setPanelVisible(panelResumed)
            voice.acknowledgeDraftPanel()
        }
        render(controller?.state?.value ?: AgentVoiceController.State())
        resumeHeadsetControls()
        avatar.setImageResource(R.drawable.voice_agent_avatar)
        profileLoad?.cancel()
        profileLoad = scope.launch {
            val profile = withContext(Dispatchers.IO) { readVoiceProfile() }
            if (!isOpen || profile == null) return@launch
            agentName = profile.agentName
            userName = profile.userName
            profile.avatar?.let(avatar::setImageBitmap)
            updateHeading()
        }
    }

    private fun readVoiceProfile(): VoiceProfile? = try {
        val values = Python.getInstance().getModule("start_gateway")
            .callAttr("read_agent_voice_profile").asList()
        val name = values[0]?.toJava(String::class.java)?.takeIf(String::isNotBlank)
        val bitmap = values[1]?.toJava(ByteArray::class.java)?.let(::decodeAgentAvatar)
        VoiceProfile(name, bitmap, values[2]?.toJava(String::class.java))
    } catch (_: RuntimeException) {
        null
    }

    fun close(): String? {
        profileLoad?.cancel()
        profileLoad = null
        undoNotice?.dismiss()
        val newChat = controller?.takeCreatedChat()
        controller?.setTouchActive(false)
        controller?.setPanelVisible(false)
        outputWave.animatePlayback(false)
        view.keepScreenOn = false
        view.isVisible = false
        if (panelResumed) service?.resumeHeadsetControls(panelVisible = false)
        return newChat
    }

    fun resumeHeadsetControls() {
        panelResumed = true
        connectService()
        view.keepScreenOn = isOpen && preferences.getBoolean(VoiceSettings.KEEP_VOICE_SCREEN_ON, true)
        service?.resumeHeadsetControls(panelVisible = isOpen)
        controller?.state?.value?.let(::receiveState)
    }

    fun handleHeadsetKey(event: KeyEvent): Boolean =
        controller?.handleHeadsetKey(event, onPermissionNeeded = onMicrophone.takeIf { isOpen }) == true

    private fun requestMicrophone() {
        if (controller?.prepareMicrophone() == true) onMicrophone()
    }

    fun startListening() {
        resumeHeadsetControls()
        controller?.startListening()
    }
    fun showPermissionError() { controller?.showPermissionError() }
    fun onPanelPaused() {
        panelResumed = false
        service?.onPanelPaused()
    }

    private fun removeFromDraft(wordOnly: Boolean) {
        val voice = controller ?: return
        if (!voice.removeFromDraft(wordOnly)) return
        undoNotice?.dismiss()
        val message = if (wordOnly) R.string.voice_word_removed else R.string.voice_phrase_removed
        undoNotice = Snackbar.make(view, activity.getString(message), Snackbar.LENGTH_LONG)
            .setAction(activity.getString(R.string.undo)) { voice.undoDraftEdit() }
        undoNotice?.show()
    }

    private fun render(next: AgentVoiceController.State) {
        if (next.inputLevel != state.inputLevel && next.copy(inputLevel = state.inputLevel) == state) {
            state = next
            inputWave.showLevel(next.inputLevel)
            return
        }
        if (next.showingReply != state.showingReply) {
            undoNotice?.dismiss()
            if (next.showingReply) replyScroll.scrollTo(0, 0)
        }
        state = next
        recording.isVisible = !next.showingReply
        response.isVisible = next.showingReply
        sendButton.isVisible = !next.showingReply
        replyMode.isVisible = next.showingReply
        val surface = if (next.showingReply) R.color.voice_answer_surface else R.color.voice_input_surface
        view.setBackgroundColor(ContextCompat.getColor(activity, surface))
        updateHeading()
        status.text = next.status
        status.isVisible = next.status.isNotEmpty()
        if (prompt.text.toString() != next.draft) {
            prompt.text = next.draft
            transcriptScroll.post {
                val bottom = transcriptScroll.height - transcriptScroll.paddingBottom
                transcriptScroll.scrollTo(0, (prompt.bottom - bottom).coerceAtLeast(0))
            }
        }
        inputWave.showLevel(next.inputLevel)
        microphone.isEnabled = controller != null && next.canStop
        microphone.setImageResource(if (next.dictating) android.R.drawable.ic_media_pause else android.R.drawable.ic_btn_speak_now)
        microphone.contentDescription = activity.getString(if (next.dictating) R.string.voice_stop else R.string.voice_start)
        sendButton.isEnabled = next.canSend
        renderReply()
    }

    private fun updateHeading() {
        val name = if (response.isVisible) agentName else userName
        if (name != null) {
            heading.text = activity.getString(R.string.voice_named_speaker, name)
        } else {
            val label = when {
                response.isVisible -> R.string.voice_assistant
                agentName != null -> R.string.voice_me
                else -> R.string.voice_user
            }
            heading.setText(label)
        }
    }

    private fun renderReply() = with(state) {
        val visual = showingReply && !showText && (waiting || reply.isNotBlank())
        avatar.isVisible = visual
        outputWave.isVisible = visual
        outputWave.animatePlayback(visual && playing)
        answer.isVisible = showText && reply.isNotBlank()
        if (answer.text.toString() != reply) answer.text = reply
        replyMode.setImageResource(
            if (showText) R.drawable.voice_reply_text else R.drawable.ic_shell_speaker
        )
        replyMode.contentDescription = if (showText) activity.getString(R.string.voice_switch_to_audio)
            else activity.getString(R.string.voice_switch_to_text)
        TooltipCompat.setTooltipText(replyMode, replyMode.contentDescription)
    }

    fun applyTextSizes() {
        prompt.textSize = TextSizePreference.DICTATION.read(preferences).toFloat()
        answer.textSize = TextSizePreference.REPLY.read(preferences).toFloat()
    }

    fun updateAvatarSize() {
        val size = activity.resources.getDimensionPixelSize(R.dimen.voice_avatar_size)
        avatar.updateLayoutParams {
            width = size
            height = size
        }
    }

    fun destroy() {
        profileLoad?.cancel()
        undoNotice?.dismiss()
        stateCollection?.cancel()
        if (binding) activity.unbindService(serviceConnection)
        binding = false
        service = null
        scope.cancel()
    }
}
