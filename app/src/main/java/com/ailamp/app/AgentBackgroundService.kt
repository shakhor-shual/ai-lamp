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
    private val appIcon by lazy {
        android.graphics.BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher)
            .let { android.graphics.Bitmap.createScaledBitmap(it, 96, 96, true) }
    }

    private val voice by lazy { AgentVoiceController(ContextCompat.getContextForLanguage(this)) }
    private var voiceBinder: VoiceBinder? = null

    private var headsetInBackground = false

    private fun hasMicrophonePermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    inner class VoiceBinder(val controller: AgentVoiceController) : Binder() {
        fun resumeHeadsetControls(panelVisible: Boolean) {
            val preferences = VoiceSettings.preferences(this@AgentBackgroundService)
            val background = preferences.getBoolean(VoiceSettings.HEADSET_BACKGROUND, false)
            controller.setPanelVisible(panelVisible)
            setBackgroundHeadset(background && hasMicrophonePermission() && isEnabled(this@AgentBackgroundService))
            controller.setHeadsetControls(headsetInBackground || panelVisible && background)
        }

        fun onPanelPaused() {
            controller.setTouchActive(false)
            controller.setPanelVisible(false)
            if (!headsetInBackground) {
                controller.setHeadsetControls(false)
                controller.pauseRecording()
            }
        }

        fun close(): String? {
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
            voiceBinder?.close()
            lan.setAgentStopped(true)
            gatewayJob?.cancel()
            approvalJob?.cancel()
            gatewayReady = false
            scope.launch {
                try {
                    lifecycleLock.withLock {
                        lan.setAgentStopped(true)
                        if (Python.isStarted()) Python.getInstance().getModule("start_gateway").callAttr("stop_gateway")
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.w(TAG, "Could not stop the agent gateway", error)
                } finally {
                    stopSelf(startId)
                }
            }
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
                    startGateway(application as AiLampApplication)
                    withContext(Dispatchers.Main) {
                        if (isEnabled(this@AgentBackgroundService)) {
                            gatewayReady = true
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

    private fun setHeadsetFromNotification(enabled: Boolean) {
        val localized = ContextCompat.getContextForLanguage(this)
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
        val title = if (gatewayReady) R.string.agent_background_running else R.string.agent_background_starting
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_agent_notification)
            .setLargeIcon(appIcon)
            .setContentTitle(localized.getString(title))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (hasMicrophonePermission()) {
            val action = if (headsetInBackground) ACTION_HEADSET_DISABLE else ACTION_HEADSET_ENABLE
            val label = if (headsetInBackground) R.string.agent_headset_disable else R.string.agent_headset_enable
            val headset = PendingIntent.getService(this, 1,
                Intent(this, AgentBackgroundService::class.java).setAction(action), immutable)
            builder.addAction(0, localized.getString(label), headset)
        }
        builder.addAction(0, localized.getString(R.string.agent_background_stop), stop)
        if (approvalCount > 0) {
            val review = PendingIntent.getActivity(this, 1,
                MainActivity.permissionsIntent(this, review = true),
                immutable)
            builder.setContentText(localized.getString(R.string.agent_approval_count, approvalCount))
                .addAction(0, localized.getString(R.string.agent_approval_review), review)
        } else if (headsetInBackground) {
            builder.setContentText(localized.getString(R.string.stt_headset_background))
        } else if (gatewayReady) {
            builder.setContentText(localized.getString(R.string.agent_background_no_approvals))
        }
        return builder.build()
    }

    private suspend fun watchApprovals() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.cancel(8705) // Clear a separate approval notification left by an older build.
        while (scope.isActive) {
            if (Python.isStarted()) {
                val count = AgentVpn.manage(this, "mail_signal").optJSONArray("requests")?.length()
                if (count != null) withContext(Dispatchers.Main) {
                    if (approvalCount != count && isEnabled(this@AgentBackgroundService)) {
                        approvalCount = count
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
        private const val TAG = "AgentBackgroundService"
        private const val CHANNEL_ID = "agent_background_status"
        private const val NOTIFICATION_ID = 8704

        private const val ACTION_STOP = "com.ailamp.app.STOP_AGENT"
        private const val ACTION_HEADSET_ENABLE = "com.ailamp.app.ENABLE_HEADSET"
        private const val ACTION_HEADSET_DISABLE = "com.ailamp.app.DISABLE_HEADSET"
        private val lifecycleLock = Mutex()

        private fun preferences(context: Context) =
            context.getSharedPreferences("agent_background", Context.MODE_PRIVATE)

        fun isEnabled(context: Context) = preferences(context).getBoolean("enabled", false)

        fun initializeDefault(context: Context, freshInstall: Boolean) {
            if (freshInstall && !preferences(context).contains("enabled")) setEnabled(context, true)
        }

        fun setEnabled(context: Context, enabled: Boolean) {
            preferences(context).edit().putBoolean("enabled", enabled).apply()
        }

        @Synchronized
        fun initializePython(app: AiLampApplication) {
            if (!Python.isStarted()) Python.start(AndroidPlatform(app))
        }

        suspend fun startGateway(app: AiLampApplication) = withContext(Dispatchers.IO) {
            lifecycleLock.withLock {
                initializePython(app)
                val python = Python.getInstance()
                app.gatewayPorts.applyToPython(python)
                val gateway = python.getModule("start_gateway")
                val deviceId = runCatching { LanAgentTransfer.id() }.getOrNull()
                val result = gateway.callAttr("start_gateway", app.filesDir.absolutePath, deviceId).toString()
                check(result == "ok" && gateway.callAttr("wait_until_ready", 30).toBoolean()) {
                    "Agent gateway startup failed"
                }
                ensureActive()
                app.lanAvailability.setAgentStopped(false)
            }
        }
    }
}
