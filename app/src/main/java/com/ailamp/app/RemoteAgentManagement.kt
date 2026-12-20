package com.ailamp.app

import androidx.annotation.Keep
import com.chaquo.python.Python
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class RemoteAgentManagement(private val app: AiLampApplication) {
    private val selections = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val remoteSelections = selections.asSharedFlow()

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val microphoneLeases = mutableMapOf<String, Runnable>()
    private val microphoneState = kotlinx.coroutines.flow.MutableStateFlow(false)
    val microphoneBlocked = microphoneState.asStateFlow()

    @Keep
    fun microphoneLease(session: String, hold: Boolean) {
        handler.post {
            microphoneLeases.remove(session)?.let(handler::removeCallbacks)
            if (hold) {
                val expire = Runnable {
                    microphoneLeases.remove(session)
                    microphoneState.value = microphoneLeases.isNotEmpty()
                }
                microphoneLeases[session] = expire
                handler.postDelayed(expire, 35_000L)
            }
            microphoneState.value = microphoneLeases.isNotEmpty()
        }
    }

    fun initialize() {
        Python.getInstance().getModule("remote_management").callAttr(
            "initialize", app.filesDir.absolutePath,
            File(app.noBackupFilesDir, "remote-management-devices.json").absolutePath,
            LanAgentTransfer.id(), this,
        )
    }

    fun selectProfile(agentId: String): Boolean =
        Python.getInstance().getModule("start_gateway")
            .callAttr("switch_agent_profile", app.filesDir.absolutePath, agentId).toBoolean()

    @Keep
    fun switchProfile(agentId: String): Boolean = runBlocking {
        app.lanAvailability.withProfileChange {
            val gateway = Python.getInstance().getModule("start_gateway")
            val profiles = JSONArray(gateway.callAttr("list_agent_profiles", app.filesDir.absolutePath).toString())
            val alreadyActive = (0 until profiles.length()).any {
                profiles.getJSONObject(it).let { row -> row.getString("id") == agentId && row.getBoolean("active") }
            }
            if (alreadyActive) true
            else selectProfile(agentId).also { if (it) announceSelection(agentId) }
        }
    }

    @Keep
    fun languageFields(language: String?): String =
        VoiceSettings.speechLanguageFields(app, language).toString()

    @Keep
    fun profileVoice(path: String, payload: String?): String {
        val directory = File(path)
        if (payload != null) {
            val changes = JSONObject(payload)
            check(VoiceSettings.savePortableVoice(app, directory, changes.keys().asSequence()
                .map { it to changes.opt(it) }.toList()))
        }
        return VoiceSettings.portableVoice(app, directory).toString()
    }

    @Keep
    fun profilePermissions(operation: String, payload: String): String =
        Python.getInstance().getModule("remote_connections").callAttr("manage", app.filesDir.absolutePath,
            operation, payload, RemoteCredentialCodec()).toString()

    @Keep
    fun deleteProfile(agentId: String): Boolean = runBlocking {
        app.lanAvailability.withProfileChange {
            val gateway = Python.getInstance().getModule("start_gateway")
            val switched = gateway.callAttr("delete_agent_profile", app.filesDir.absolutePath, agentId).toBoolean()
            if (switched) {
                val profiles = JSONArray(gateway.callAttr("list_agent_profiles", app.filesDir.absolutePath).toString())
                for (i in 0 until profiles.length()) {
                    val profile = profiles.getJSONObject(i)
                    if (profile.getBoolean("active")) {
                        announceSelection(profile.getString("id"))
                        break
                    }
                }
            }
            true
        }
    }

    private fun announceSelection(agentId: String) {
        MainActivity.invalidateRemoteProfilePage(app)
        selections.tryEmit(agentId)
    }
}
