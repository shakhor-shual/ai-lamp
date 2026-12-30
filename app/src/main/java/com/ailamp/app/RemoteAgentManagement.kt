package com.ailamp.app

import androidx.annotation.Keep
import com.chaquo.python.Python
import com.chaquo.python.Kwarg
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

    @Keep
    fun publicKey(): String = LanAgentTransfer.publicKey()

    @Keep
    fun signPairResponse(nonce: String): String = LanAgentTransfer.signPairResponse(nonce)

    @Keep
    fun discoveryName(): String = android.os.Build.MODEL

    @Keep
    fun wireGuardPeer(deviceId: String, action: String, payload: String): String =
        app.wireGuard.managedPeer(deviceId, action, JSONObject(payload)).toString()

    @Keep
    fun receivePresence(deviceId: String, name: String, address: String, payload: String) {
        app.groupRegistry.receive(deviceId, name, address, payload)
    }

    @Keep
    fun membershipRemoved(payload: String) {
        app.groupRegistry.membershipRemoved(payload)
    }

    @Keep
    fun localGroupId(): String = UserFamily.read(app).getString("user_uuid")

    @Synchronized
    fun initialize() {
        val module = Python.getInstance().getModule("remote_management")
        module.callAttr("initialize", app.filesDir.absolutePath,
            File(app.noBackupFilesDir, "remote-management-devices.json").absolutePath,
            LanAgentTransfer.id(), this)
        val preferences = app.getSharedPreferences("remote_chat_devices", 0)
        if (!preferences.getBoolean("group_membership_migrated", false)) {
            for ((key, value) in preferences.all) {
                val id = key.removePrefix("forgotten:")
                if (key.startsWith("forgotten:") && value == true && id.matches(Regex("[a-f0-9]{64}"))) {
                    module.callAttr("local_revoke", id)
                }
            }
            preferences.edit().putBoolean("group_membership_migrated", true).apply()
        }
    }

    fun selectProfile(agentId: String): Boolean =
        Python.getInstance().getModule("start_gateway")
            .callAttr("switch_agent_profile", app.filesDir.absolutePath, agentId).toBoolean()
            .also { if (it) app.groupRegistry.announce() }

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

    suspend fun copyProfile(
        agentId: String, source: LanAgentTransfer.Peer, port: Int? = null,
        progress: (Int) -> Unit = {}, beforeSwitch: suspend () -> Unit = {},
    ): Boolean = app.lanAvailability.tryProfileChange {
        withContext(Dispatchers.IO) {
            val wifi = LanAgentTransfer.forAddress(app, source.address)
                ?: throw java.io.IOException("Device network unavailable")
            check(RemoteAgentClient.parseAddress(source.address)?.host == source.address &&
                source.id != LanAgentTransfer.id())
            val archive = File.createTempFile("alamp-profile-", ".bundle", app.cacheDir)
            try {
                LanAgentTransfer.download(wifi.copy(port = port ?: wifi.port), source, archive,
                    { wifi in LanAgentTransfer.interfaces(app) }, agentId, progress)
                val gateway = Python.getInstance().getModule("start_gateway")
                val outcome = JSONObject(gateway.callAttr("import_agent", app.filesDir.absolutePath,
                    archive.absolutePath, null, null, RemoteCredentialCodec(),
                    Kwarg("add_profile", true), Kwarg("expected_profile", agentId)).toString())
                check(outcome.getString("status") in setOf("added", "exists") &&
                    outcome.getString("id") == agentId)
                beforeSwitch()
                selectProfile(agentId)
            } finally {
                archive.delete()
            }
        }
    }

    @Keep
    fun copyAndSwitchProfile(agentId: String, sourceId: String, address: String, port: Int,
                             progress: com.chaquo.python.PyObject): Boolean = runBlocking {
        copyProfile(agentId, LanAgentTransfer.Peer(address, address, sourceId), port.takeIf { it > 0 },
            progress = { progress.call(it) })
            .also { if (it) announceSelection(agentId) }
    }

    @Keep
    fun archivePort(): Int = LanAgentTransfer.wifi(app)?.port ?: 0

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
    fun profilePermissions(operation: String, payload: String, assistantId: String): String =
        Python.getInstance().getModule("remote_connections").callAttr("manage", app.filesDir.absolutePath,
            operation, payload, RemoteCredentialCodec(), assistantId).toString()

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
