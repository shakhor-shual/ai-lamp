package com.ailamp.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class AgentBackgroundService : Service() {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var gatewayJob: Job? = null
    private var approvalJob: Job? = null
    private var approvalCount = 0
    private var gatewayReady = false
    private var agentName: String? = null
    private val voice by lazy { AgentVoiceController(ContextCompat.getContextForLanguage(this)) }
    private var voiceBinder: VoiceBinder? = null

    private var headsetInBackground = false
    private var headsetBeforeRemote: Boolean? = null
    private var voicePanelVisible = false
    private val remoteMicrophoneBlocked get() =
        (application as AiLampApplication).remoteAgentManagement.microphoneBlocked.value

    override fun onCreate() {
        super.onCreate()
        scope.launch(Dispatchers.Main.immediate) {
            (application as AiLampApplication).remoteAssistantName.collect {
                if (gatewayReady && isEnabled(this@AgentBackgroundService)) {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
                }
            }
        }
        scope.launch(Dispatchers.Main.immediate) {
            (application as AiLampApplication).remoteAgentManagement.microphoneBlocked.collect { blocked ->
                if (blocked) {
                    headsetBeforeRemote = headsetInBackground
                    voiceBinder?.controller?.pauseForRemoteMicrophone()
                    setBackgroundHeadset(false)
                } else {
                    val restore = headsetBeforeRemote
                    headsetBeforeRemote = null
                    if (restore != null) {
                        val configured = VoiceSettings.preferences(this@AgentBackgroundService)
                            .getBoolean(VoiceSettings.HEADSET_BACKGROUND, false)
                        setBackgroundHeadset(restore && configured && hasMicrophonePermission() &&
                            isEnabled(this@AgentBackgroundService))
                        voiceBinder?.controller?.setHeadsetControls(headsetInBackground || voicePanelVisible && configured)
                    }
                }
            }
        }
    }


    private fun hasMicrophonePermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    inner class VoiceBinder(val controller: AgentVoiceController) : Binder() {
        fun resumeHeadsetControls(panelVisible: Boolean) {
            val preferences = VoiceSettings.preferences(this@AgentBackgroundService)
            val background = preferences.getBoolean(VoiceSettings.HEADSET_BACKGROUND, false)
            voicePanelVisible = panelVisible
            controller.setPanelVisible(panelVisible)
            if (remoteMicrophoneBlocked) return
            setBackgroundHeadset(background && hasMicrophonePermission() && isEnabled(this@AgentBackgroundService))
            controller.setHeadsetControls(headsetInBackground || panelVisible && background)
        }

        fun onPanelPaused() {
            voicePanelVisible = false
            controller.setTouchActive(false)
            controller.setPanelVisible(false)
            if (!headsetInBackground) {
                controller.setHeadsetControls(false)
                controller.pauseRecording()
            }
        }

        fun suspendHeadsetForRemoteChat(): Boolean {
            val state = controller.state.value
            if (state.dictating || state.waiting || state.playing) return false
            setBackgroundHeadset(false)
            controller.setHeadsetControls(false)
            return true
        }

        fun close(): String? {
            voicePanelVisible = false
            val chat = controller.close()
            setBackgroundHeadset(false)
            return chat
        }
    }

    override fun onBind(intent: Intent): Binder =
        voiceBinder ?: VoiceBinder(voice).also { voiceBinder = it }

    override fun onUnbind(intent: Intent?): Boolean {
        if (headsetInBackground) voiceBinder?.onPanelPaused()
        else voiceBinder?.close()
        return super.onUnbind(intent)
    }

    private fun setBackgroundHeadset(enabled: Boolean) {
        if (headsetInBackground == enabled) return
        headsetInBackground = enabled
        if (!isEnabled(this)) return
        try {
            updateForeground()
        } catch (error: RuntimeException) {
            headsetInBackground = false
            Log.w(TAG, "Could not enable background headset controls", error)
        }
    }

    private fun updateForeground() {
        val agentType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val microphoneType = if (headsetInBackground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), agentType or microphoneType)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val lan = (application as AiLampApplication).lanAvailability
        if (intent?.action == ACTION_STOP) {
            setEnabled(this, false)
            lan.setAgentStopped(true)
            leaveForeground(startId)
            voiceBinder?.close()
            stopGatewayInBackground(application as AiLampApplication)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_LEAVE_BACKGROUND) {
            leaveForeground(startId)
            return START_NOT_STICKY
        }
        if (!isEnabled(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_HEADSET_ENABLE -> setHeadsetFromNotification(true)
            ACTION_HEADSET_DISABLE -> setHeadsetFromNotification(false)
        }

        updateForeground()
        if (approvalJob?.isActive != true) approvalJob = scope.launch { watchApprovals() }
        if (gatewayJob?.isActive != true) {
            gatewayJob = scope.launch {
                try {
                    val timeout = if (intent?.getBooleanExtra(EXTRA_HOME_START, false) == true) 120 else 30
                    startGateway(application as AiLampApplication, timeout)
                    val name = VoiceSettings.activeAssistantName(this@AgentBackgroundService)
                    withContext(Dispatchers.Main) {
                        if (isEnabled(this@AgentBackgroundService)) {
                            gatewayReady = true
                            agentName = name
                            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "Could not start the agent gateway", error)
                    stopSelf(startId)
                }
            }
        }
        return START_STICKY
    }

    private fun leaveForeground(startId: Int) {
        gatewayJob?.cancel()
        gatewayJob = null
        approvalJob?.cancel()
        approvalJob = null
        gatewayReady = false
        agentName = null
        approvalCount = 0
        headsetInBackground = false
        voiceBinder?.controller?.setHeadsetControls(false)
        // The voice panel can keep this service bound after stopSelf.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun setHeadsetFromNotification(enabled: Boolean) {
        val localized = ContextCompat.getContextForLanguage(this)
        if (remoteMicrophoneBlocked) {
            Toast.makeText(this, localized.getString(R.string.remote_microphone_paused), Toast.LENGTH_SHORT).show()
            return
        }
        if (enabled && !hasMicrophonePermission()) {
            Toast.makeText(this, localized.getString(R.string.voice_mic_permission), Toast.LENGTH_LONG).show()
            return
        }
        setBackgroundHeadset(enabled)
        if (enabled && !headsetInBackground) {
            Toast.makeText(this, localized.getString(R.string.voice_start_failed), Toast.LENGTH_LONG).show()
            return
        }
        VoiceSettings.preferences(this).edit().putBoolean(VoiceSettings.HEADSET_BACKGROUND, enabled).apply()
        val binder = voiceBinder ?: VoiceBinder(voice).also { voiceBinder = it }
        binder.controller.setHeadsetControls(enabled)
    }

    private fun notification(): android.app.Notification {
        val localized = ContextCompat.getContextForLanguage(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, localized.getString(R.string.agent_background),
                    NotificationManager.IMPORTANCE_DEFAULT).apply {
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                    setSound(null, null)
                    enableVibration(false)
                }
            )
        }
        val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            immutable)
        val stop = PendingIntent.getService(this, 0,
            Intent(this, AgentBackgroundService::class.java).setAction(ACTION_STOP), immutable)
        val remoteName = (application as AiLampApplication).remoteAssistantName.value
        val title = (remoteName ?: agentName)?.let { localized.getString(R.string.agent_notification_name, it) }
            ?: localized.getString(if (gatewayReady) R.string.agent_notification_unnamed else R.string.agent_background_starting)
        val hasMicrophone = hasMicrophonePermission()
        val headset = if (hasMicrophone) {
            PendingIntent.getService(this, 1, Intent(this, AgentBackgroundService::class.java)
                .setAction(if (headsetInBackground) ACTION_HEADSET_DISABLE else ACTION_HEADSET_ENABLE), immutable)
        } else {
            PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.HEADSET_MIC_PERMISSION, true), immutable)
        }
        val headsetLabel = localized.getString(when {
            !hasMicrophone -> R.string.agent_headset_allow_microphone
            headsetInBackground -> R.string.agent_headset_disable
            else -> R.string.agent_headset_enable
        })
        val approvals = if (approvalCount > 0) PendingIntent.getActivity(this, 1,
            MainActivity.permissionsIntent(this, review = true), immutable) else null

        fun content(expanded: Boolean) = RemoteViews(packageName, R.layout.agent_notification).apply {
            setTextViewText(R.id.agent_notification_title, title)
            setViewVisibility(R.id.agent_notification_cloud, if (remoteName != null) View.VISIBLE else View.GONE)
            setOnClickPendingIntent(R.id.agent_notification_title, open)
            setOnClickPendingIntent(R.id.agent_notification_cloud, open)
            setOnClickPendingIntent(R.id.agent_notification_stop, stop)
            setContentDescription(R.id.agent_notification_stop, localized.getString(R.string.agent_background_stop))
            setImageViewResource(R.id.agent_notification_headset,
                if (headsetInBackground && hasMicrophone) R.drawable.ic_notification_headset
                else R.drawable.ic_notification_headset_off)
            setContentDescription(R.id.agent_notification_headset, headsetLabel)
            setOnClickPendingIntent(R.id.agent_notification_headset, headset)
            val showApprovals = expanded && approvals != null
            setViewVisibility(R.id.agent_notification_approvals, if (showApprovals) View.VISIBLE else View.GONE)
            if (showApprovals) {
                setTextViewText(R.id.agent_notification_approvals, localized.getString(R.string.agent_approval_count, approvalCount))
                setOnClickPendingIntent(R.id.agent_notification_approvals, approvals)
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_agent_notification)
            .setColor(ContextCompat.getColor(this, R.color.shell_accent))
            .setColorized(true)
            .setContentTitle(title)
            .setContentText(if (approvals != null) localized.getString(R.string.agent_approval_count, approvalCount) else null)
            .setContentIntent(open)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomContentView(content(expanded = false))
            .setCustomBigContentView(content(expanded = true))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    private suspend fun watchApprovals() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.cancel(8705) // Clear a separate approval notification left by an older build.
        while (scope.isActive) {
            if (Python.isStarted()) {
                val count = AgentVpn.manage(this, "mail_signal").optJSONArray("requests")?.length()
                val name = VoiceSettings.activeAssistantName(this@AgentBackgroundService)
                withContext(Dispatchers.Main) {
                    if (isEnabled(this@AgentBackgroundService) &&
                        ((count != null && approvalCount != count) || name != agentName)) {
                        if (count != null) approvalCount = count
                        agentName = name
                        manager.notify(NOTIFICATION_ID, notification())
                    }
                }
            }
            delay(1500)
        }
    }

    override fun onDestroy() {
        voiceBinder?.controller?.destroy()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_HOME_START = "com.ailamp.app.HOME_START"
        private const val TAG = "AgentBackgroundService"
        private const val CHANNEL_ID = "agent_background_status"
        private const val NOTIFICATION_ID = 8704

        private const val ACTION_STOP = "com.ailamp.app.STOP_AGENT"
        private const val ACTION_LEAVE_BACKGROUND = "com.ailamp.app.LEAVE_BACKGROUND"
        private const val ACTION_HEADSET_ENABLE = "com.ailamp.app.ENABLE_HEADSET"
        private const val ACTION_HEADSET_DISABLE = "com.ailamp.app.DISABLE_HEADSET"
        private val lifecycleLock = Mutex()
        private val shutdownScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        @Volatile private var shutdown: Job? = null

        private fun preferences(context: Context) =
            context.getSharedPreferences("agent_background", Context.MODE_PRIVATE)

        fun isEnabled(context: Context) = preferences(context).getBoolean("enabled", false)

        fun initializeDefault(context: Context, freshInstall: Boolean) {
            if (freshInstall && !preferences(context).contains("enabled")) setEnabled(context, true)
        }

        fun setEnabled(context: Context, enabled: Boolean) {
            preferences(context).edit().putBoolean("enabled", enabled).apply()
        }

        fun leaveBackground(context: Context) {
            context.startService(Intent(context, AgentBackgroundService::class.java).setAction(ACTION_LEAVE_BACKGROUND))
        }

        private fun stopGatewayInBackground(app: AiLampApplication) {
            if (shutdown?.isActive == true) return
            shutdown = shutdownScope.launch {
                try {
                    lifecycleLock.withLock {
                        app.lanAvailability.setAgentStopped(true)
                        if (Python.isStarted()) Python.getInstance().getModule("start_gateway").callAttr("stop_gateway")
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "Could not stop the agent gateway", error)
                }
            }
        }

        @Synchronized
        fun initializePython(app: AiLampApplication) {
            if (!Python.isStarted()) Python.start(AndroidPlatform(app))
        }

        suspend fun startGateway(app: AiLampApplication, timeoutSeconds: Int = 30) = withContext(Dispatchers.IO) {
            shutdown?.join()
            lifecycleLock.withLock {
                initializePython(app)
                val python = Python.getInstance()
                app.gatewayPorts.applyToPython(python)
                val gateway = python.getModule("start_gateway")
                val deviceId = runCatching { LanAgentTransfer.id() }.getOrNull()
                val result = gateway.callAttr("start_gateway", app.filesDir.absolutePath, deviceId).toString()
                check(result == "ok" && gateway.callAttr("wait_until_ready", timeoutSeconds).toBoolean()) {
                    "Agent gateway startup failed"
                }
                ensureActive()
                app.lanAvailability.setAgentStopped(false)
            }
        }
    }
}
