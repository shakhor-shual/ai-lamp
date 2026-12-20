package com.ailamp.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Typeface
import android.os.IBinder
import android.os.SystemClock
import android.graphics.Bitmap
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.KeyEvent
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class VoiceChatPanel(
    private val activity: AppCompatActivity,
    val view: VoiceChatGestureLayout,
    private val onClose: () -> Unit,
    private val onMicrophone: () -> Unit,
    private val onVoiceState: (AgentVoiceController.State, Boolean) -> Unit,
    private val readRemoteAvatar: suspend (VoiceChatTransport.RemoteTarget) -> Bitmap?,
) {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val preferences = VoiceSettings.preferences(activity)
    private val heading = view.findViewById<TextView>(R.id.voice_chat_heading)
    private val recording = view.findViewById<View>(R.id.voice_chat_recording)
    private val response = view.findViewById<View>(R.id.voice_chat_reply)
    private val transcriptScroll = view.findViewById<ScrollView>(R.id.voice_chat_transcript_scroll)
    private val prompt = view.findViewById<TextView>(R.id.voice_chat_prompt)
    private val replyScroll = view.findViewById<ScrollView>(R.id.voice_chat_reply_scroll)
    private val answer = view.findViewById<TextView>(R.id.voice_chat_answer)
    private val avatar = view.findViewById<ImageView>(R.id.voice_chat_avatar)
    private val headerWave = view.findViewById<VoiceWaveView>(R.id.voice_chat_header_wave)
    private val pauseProgress = view.findViewById<ProgressBar>(R.id.voice_chat_pause_progress)
    private val microphone = view.findViewById<ImageButton>(R.id.voice_chat_mic)
    private val sendButton = view.findViewById<ImageButton>(R.id.voice_chat_send)
    private val replyAudio = view.findViewById<ImageButton>(R.id.voice_chat_reply_audio)
    private val dock = view.findViewById<VoiceControlDock>(R.id.voice_chat_dock)
    private val buttonSurfaces = listOf(
        dock,
        view.findViewById<View>(R.id.voice_chat_close),
        view.findViewById<View>(R.id.voice_chat_help),
        view.findViewById<View>(R.id.voice_chat_settings),
    )
    private data class VoiceProfile(val agentName: String?, val avatar: Bitmap?, val userName: String?)

    private var profileLoad: Job? = null
    private var agentName: String? = null
    private var userName: String? = null
    private var undoNotice: Snackbar? = null
    private var binding = false
    private var remoteTarget: VoiceChatTransport.RemoteTarget? = null
    private var requestedChat: String? = null
    private var panelResumed = false
    private var service: AgentBackgroundService.VoiceBinder? = null
    private val controller get() = service?.controller
    private var stateCollection: Job? = null
    private var pauseAnimation: Job? = null
    private var state = AgentVoiceController.State()
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val connection = binder as AgentBackgroundService.VoiceBinder
            service = connection
            val voice = connection.controller
            voice.selectHeadsetChat(requestedChat)
            if (isOpen) voice.open(requestedChat, remoteTarget)
            if (panelResumed) resumeHeadsetControls()
            stateCollection?.cancel()
            stateCollection = scope.launch { voice.state.collect(::receiveState) }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            stateCollection?.cancel()
            service = null
            render(AgentVoiceController.State(
                status = activity.getString(R.string.voice_gateway_unavailable), assistantStatus = true,
            ))
        }
    }

    val isOpen get() = view.isVisible

    fun prepareRemoteChat(): Boolean = !isOpen && service?.suspendHeadsetForRemoteChat() != false

    init {
        view.findViewById<View>(R.id.voice_chat_close).setOnClickListener { onClose() }
        val help = view.findViewById<View>(R.id.voice_chat_help)
        TooltipCompat.setTooltipText(help, help.contentDescription)
        help.setOnClickListener {
            controller?.setTouchActive(true)
            AlertDialog.Builder(activity)
                .setTitle(R.string.voice_chat_help)
                .setMessage(R.string.voice_chat_help_message)
                .setPositiveButton(android.R.string.ok, null)
                .setOnDismissListener { controller?.setTouchActive(false) }
                .show()
        }
        TooltipCompat.setTooltipText(sendButton, sendButton.contentDescription)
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
        replyAudio.setOnClickListener { controller?.toggleReplyAudio() }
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
            render(AgentVoiceController.State(
                status = activity.getString(R.string.voice_gateway_unavailable), assistantStatus = true,
            ))
        }
    }

    private fun receiveState(next: AgentVoiceController.State) {
        if (isOpen) render(next)
        onVoiceState(next, panelResumed)
    }

    fun open(chat: String?, resumeDraft: Boolean = false, remote: VoiceChatTransport.RemoteTarget? = null) {
        remoteTarget = remote
        if (!resumeDraft) selectHeadsetChat(chat)
        agentName = null
        userName = null
        applyControlsAppearance()
        view.keepScreenOn = preferences.getBoolean(VoiceSettings.KEEP_VOICE_SCREEN_ON, true)
        view.isVisible = true
        controller?.let { voice ->
            if (!resumeDraft) voice.open(chat, remote)
            voice.setPanelVisible(panelResumed)
            voice.acknowledgeDraftPanel()
        }
        render(controller?.state?.value ?: AgentVoiceController.State())
        resumeHeadsetControls()
        avatar.setImageResource(R.drawable.voice_agent_avatar)
        profileLoad?.cancel()
        profileLoad = scope.launch {
            val profile = if (remote == null) withContext(Dispatchers.IO) { readVoiceProfile() }
                else VoiceProfile(remote.name, readRemoteAvatar(remote), null)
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

    fun resetForProfileChange() {
        requestedChat = null
        service?.close()
        state = AgentVoiceController.State()
        close(restoreHeadset = false)
    }

    fun close(restoreHeadset: Boolean = true): String? {
        profileLoad?.cancel()
        profileLoad = null
        undoNotice?.dismiss()
        val newChat = controller?.takeCreatedChat()
        if (remoteTarget != null) controller?.close()
        if (isOpen) controller?.discardPanelDraft()
        remoteTarget = null
        controller?.setPanelVisible(false)
        renderPause(0L, 0L)
        headerWave.animatePlayback(false)
        view.keepScreenOn = false
        view.isVisible = false
        if (restoreHeadset && panelResumed) service?.resumeHeadsetControls(panelVisible = false)
        return newChat
    }

    fun restoreHeadsetAfterProfileChange() {
        if (panelResumed) resumeHeadsetControls()
    }

    fun resumeHeadsetControls() {
        panelResumed = true
        connectService()
        view.keepScreenOn = isOpen && preferences.getBoolean(VoiceSettings.KEEP_VOICE_SCREEN_ON, true)
        if (remoteTarget != null) {
            controller?.setPanelVisible(isOpen)
        } else {
            service?.resumeHeadsetControls(panelVisible = isOpen)
        }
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
            headerWave.showLevel(next.inputLevel)
            return
        }
        if (next.showingReply != state.showingReply) {
            undoNotice?.dismiss()
            if (next.showingReply) replyScroll.scrollTo(0, 0)
        }
        if (next.silenceDeadline != state.silenceDeadline || next.silenceDuration != state.silenceDuration) {
            renderPause(next.silenceDeadline, next.silenceDuration)
        }
        state = next
        recording.isVisible = !next.showingReply
        response.isVisible = next.showingReply
        sendButton.isVisible = !next.showingReply
        replyAudio.isVisible = next.showingReply
        val surface = when {
            remoteTarget != null && next.showingReply -> R.color.remote_voice_answer
            remoteTarget != null -> R.color.remote_surface
            next.showingReply -> R.color.voice_answer_surface
            else -> R.color.voice_input_surface
        }
        view.setBackgroundColor(ContextCompat.getColor(activity, surface))
        updateHeading()
        if (prompt.text.toString() != next.draft) {
            prompt.text = next.draft
            transcriptScroll.post {
                val bottom = transcriptScroll.height - transcriptScroll.paddingBottom
                transcriptScroll.scrollTo(0, (prompt.bottom - bottom).coerceAtLeast(0))
            }
        }
        microphone.isEnabled = controller != null && next.canStop
        microphone.setImageResource(if (next.dictating) android.R.drawable.ic_media_pause else android.R.drawable.ic_btn_speak_now)
        microphone.contentDescription = activity.getString(if (next.dictating) R.string.voice_stop else R.string.voice_start)
        sendButton.isEnabled = next.canSend
        renderReply()
    }

    private fun renderPause(deadline: Long, duration: Long) {
        pauseAnimation?.cancel()
        pauseProgress.isVisible = deadline > 0L && duration > 0L
        if (!pauseProgress.isVisible) return
        pauseAnimation = scope.launch {
            while (true) {
                val remaining = (deadline - SystemClock.elapsedRealtime()).coerceIn(0L, duration)
                pauseProgress.progress = (remaining * pauseProgress.max / duration).toInt()
                if (remaining == 0L) break
                delay(minOf(50L, remaining))
            }
        }
    }

    private fun updateHeading() {
        val assistant = state.showingReply || state.assistantStatus
        val name = if (assistant) agentName else userName
        val title = if (name != null) {
            activity.getString(R.string.voice_named_speaker, name)
        } else {
            activity.getString(when {
                assistant -> R.string.voice_assistant
                agentName != null -> R.string.voice_me
                else -> R.string.voice_user
            })
        }
        val speaking = state.showingReply && state.playing
        val status = state.status.takeUnless { speaking && it == activity.getString(R.string.voice_waiting) }.orEmpty()
        headerWave.isVisible = status.isEmpty() && (speaking || state.dictating)
        headerWave.showLevel(state.inputLevel)
        headerWave.animatePlayback(headerWave.isVisible && speaking)
        heading.text = if (status.isEmpty()) title else TextUtils.concat(title, " ",
            SpannableString(status).apply {
                setSpan(RelativeSizeSpan(0.8f), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(StyleSpan(Typeface.ITALIC), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            },
        )
        TooltipCompat.setTooltipText(heading, status.takeIf { it.isNotEmpty() })
    }

    private fun renderReply() = with(state) {
        replyScroll.isVisible = showingReply && reply.isNotBlank()
        if (answer.text.toString() != reply) answer.text = reply
        replyAudio.setImageResource(
            if (replyAudioEnabled) R.drawable.ic_shell_speaker else R.drawable.voice_reply_muted
        )
        replyAudio.contentDescription = activity.getString(
            if (replyAudioEnabled) R.string.voice_disable_reply_audio else R.string.voice_enable_reply_audio,
        )
        TooltipCompat.setTooltipText(replyAudio, replyAudio.contentDescription)
    }

    fun applyDisplaySettings() {
        applyTextSizes()
        view.keepScreenOn = isOpen && preferences.getBoolean(VoiceSettings.KEEP_VOICE_SCREEN_ON, true)
        applyControlsAppearance()
    }

    private fun applyControlsAppearance() {
        dock.applyAppearance()
        val transparency = preferences.getInt(VoiceSettings.DOCK_TRANSPARENCY, 0)
            .coerceIn(0, VoiceSettings.DOCK_MAX_TRANSPARENCY)
        val opacity = 1f - transparency / 100f
        buttonSurfaces.forEach { it.alpha = opacity }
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
