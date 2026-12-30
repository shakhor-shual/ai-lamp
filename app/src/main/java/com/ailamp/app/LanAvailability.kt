package com.ailamp.app

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import com.chaquo.python.Python
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Advertises the agent while the app process is alive on an explicitly saved Wi-Fi network. */
internal class LanAvailability(private val app: Application) : Application.ActivityLifecycleCallbacks {
    enum class State { NO_WIFI, IDLE, STARTING, AVAILABLE, FAILED }

    val state = MutableStateFlow(State.NO_WIFI)
    val paired = MutableStateFlow(emptyList<LanAgentTransfer.Peer>())
    val requests = MutableStateFlow(emptyList<JSONObject>())
    val offers = MutableStateFlow(emptyList<JSONObject>())
    @Volatile private var foreground: Activity? = null
    private var sending = false
    private var keptAwake: Activity? = null
    private val main = Handler(Looper.getMainLooper())
    private val transferWakeLock by lazy {
        app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AI-Lamp:lan-transfer")
            .apply { setReferenceCounted(false) }
    }
    private val _outgoingHandoff = MutableStateFlow(false)
    val outgoingHandoff: kotlinx.coroutines.flow.StateFlow<Boolean> = _outgoingHandoff
    private var outgoingFinish: kotlinx.coroutines.Job? = null

    private val listenerBridge = LanSigningIdentity { active ->
        main.post {
            sending = active
            if (active) transferWakeLock.acquire(60 * 60 * 1000L)
            else if (transferWakeLock.isHeld) transferWakeLock.release()
            updateScreenWake()
        }
    }.apply {
        onDatabaseHandoff = { running ->
            main.post {
                outgoingFinish?.cancel()
                if (running) {
                    _outgoingHandoff.value = true
                } else {
                    outgoingFinish = scope.launch {
                        withContext(Dispatchers.IO) {
                            withTimeoutOrNull(15_000) {
                                while (!chatWebSocketReady()) delay(200)
                            }
                        }
                        _outgoingHandoff.value = false
                    }
                }
            }
        }
    }
    private var pairingDialog: AlertDialog? = null
    private var lastOfferShown = ""
    private val scope = CoroutineScope(Dispatchers.Main)
    private var activeWifi: LanAgentTransfer.Wifi? = null
    private var activeBindings = emptyList<LanAgentTransfer.Wifi>()
    private var pairingAllowed = false
    private var retryAt = 0L

    init {
        app.registerActivityLifecycleCallbacks(this)
        scope.launch {
            while (true) {
                val status = withContext(Dispatchers.IO) { refresh() }
                paired.value = withContext(Dispatchers.IO) { readPaired() }
                val nextOffers = status?.optJSONArray("offers")?.let { values ->
                    List(values.length(), values::getJSONObject)
                }.orEmpty()
                if (offers.value.map(JSONObject::toString) != nextOffers.map(JSONObject::toString)) {
                    offers.value = nextOffers
                }
                val pending = status?.optJSONArray("pending")
                val nextRequests = pending?.let { values -> List(values.length(), values::getJSONObject) }.orEmpty()
                if (requests.value.map(JSONObject::toString) != nextRequests.map(JSONObject::toString)) {
                    requests.value = nextRequests
                }
                showPairing(status)
                delay(800)
            }
        }
    }

    private fun refresh(): JSONObject? {
        try {
            val bindings = LanAgentTransfer.interfaces(app)
            val wifi = bindings.firstOrNull()
            val pairing = wifi != null && foreground is LanTransferActivity
            val allowed = wifi != null
            if (activeWifi != null && (!allowed || activeWifi?.port != wifi?.port)) {
                android.util.Log.i("AILampLanTransfer", "Stopping discovery listener: port=${activeWifi?.port} " +
                    "reason=${if (allowed) "port-changed" else "no-eligible-interface"}")
                module().callAttr("stop")
                activeWifi = null
            }
            if (!allowed) {
                retryAt = 0
                state.value = if (wifi == null) State.NO_WIFI else State.IDLE
                return null
            }
            if (!Python.isStarted()) {
                state.value = State.STARTING
                return null
            }
            if (activeWifi == null) {
                if (android.os.SystemClock.elapsedRealtime() < retryAt) return null
                state.value = State.STARTING
                checkNotNull(wifi)
                VoiceSettings.seedPortable(app)
                check(module().callAttr("start_interfaces", app.filesDir.absolutePath, app.cacheDir.absolutePath,
                    LanAgentTransfer.bindingsJson(bindings), wifi.port, android.os.Build.MODEL, LanAgentTransfer.id(), listenerBridge,
                    RemoteCredentialCodec(), java.io.File(app.applicationInfo.nativeLibraryDir,
                        "libsqlite_rsync.so").absolutePath, pairing).toBoolean())
                android.util.Log.i("AILampLanTransfer", "Discovery listening: port=${wifi.port} addresses=${bindings.map { it.address }}")
                activeWifi = wifi
                activeBindings = bindings
                pairingAllowed = pairing
            } else if (pairingAllowed != pairing) {
                module().callAttr("set_pairing_allowed", pairing)
                pairingAllowed = pairing
            }
            if (activeBindings != bindings) {
                module().callAttr("update_bindings_json", LanAgentTransfer.bindingsJson(bindings))
                android.util.Log.i("AILampLanTransfer", "Discovery bindings changed: addresses=${bindings.map { it.address }}")
                activeBindings = bindings
                activeWifi = wifi
            }
            state.value = State.AVAILABLE
            return JSONObject(module().callAttr("status").toString())
        } catch (error: Exception) {
            if (state.value != State.FAILED) android.util.Log.w("AILampLanTransfer", "Discovery listener failed", error)
            retryAt = android.os.SystemClock.elapsedRealtime() + 3000
            state.value = State.FAILED
            return null
        }
    }

    private val chatHandoff = Mutex()
    class ActiveDeviceUnavailable(message: String) : java.io.IOException(message)

    suspend fun <T> withProfileChange(change: suspend () -> T): T = chatHandoff.withLock { change() }
    suspend fun <T> tryProfileChange(change: suspend () -> T): T {
        check(chatHandoff.tryLock()) { "An assistant operation is already in progress" }
        try {
            return change()
        } finally {
            chatHandoff.unlock()
        }
    }

    private val _chatHandoffRunning = MutableStateFlow(false)
    val chatHandoffRunning: kotlinx.coroutines.flow.StateFlow<Boolean> = _chatHandoffRunning

    private val _activeLocally = MutableStateFlow(false)
    val activeLocally: kotlinx.coroutines.flow.StateFlow<Boolean> = _activeLocally
    private val offlineEdits by lazy {
        app.getSharedPreferences("agent-sync-offline", android.content.Context.MODE_PRIVATE)
    }

    suspend fun hasReachablePairedDevice(discoverIfMissing: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (LanAgentTransfer.interfaces(app).isEmpty()) return@withContext false
        if (state.value != State.AVAILABLE) return@withContext false
        val peers = readPaired()
        if (peers.isEmpty()) return@withContext false
        val responding = coroutineScope {
            peers.map { peer ->
                async { LanAgentTransfer.probeAny(app, peer.address)?.id == peer.id }
            }.awaitAll().any { it }
        }
        if (responding || !discoverIfMissing) return@withContext responding
        val pairedIds = peers.map { it.id }.toSet()
        val found = LanAgentTransfer.discoverAll(app).firstOrNull { it.id in pairedIds }
        if (found != null) updatePeerAddress(found)
        found != null
    }

    /** Return true when the gateway was restarted with the new database. */
    suspend fun prepareChat(writing: Boolean = false): Boolean = chatHandoff.withLock {
        withContext(Dispatchers.IO) {
            if (!Python.isStarted()) return@withContext false
            val sync = Python.getInstance().getModule("agent_sync_android")
            val localId = LanAgentTransfer.id()
            val agentId = sync.callAttr("current_agent")?.toString() ?: return@withContext false
            val owner = sync.callAttr("status", app.filesDir.absolutePath)?.toString()
            val role = sync.callAttr("runtime_role", app.filesDir.absolutePath, localId)?.toString()
            // The foreground check reconciles peers. Sending from the confirmed
            // leader only needs the local role check, not another subnet scan.
            if (writing && role == "master") return@withContext false
            val pairedDevices = readPaired()
            val wifi = LanAgentTransfer.wifi(app)
            val visible = if (wifi == null || pairedDevices.isEmpty()) emptyList() else {
                val known = coroutineScope {
                    pairedDevices.map { peer ->
                        async { LanAgentTransfer.probeAny(app, peer.address)?.takeIf { it.id == peer.id } }
                    }.awaitAll().filterNotNull()
                }
                if (known.size == pairedDevices.size || role == "master") known
                else {
                    val pairedIds = pairedDevices.map { it.id }.toSet()
                    val discovered = LanAgentTransfer.discoverAll(app).filter { it.id in pairedIds }
                    discovered.forEach { updatePeerAddress(it) }
                    (known + discovered).distinctBy { it.id }
                }
            }
            val matching = if (wifi == null) emptyList() else visible.mapNotNull { peer ->
                val route = LanAgentTransfer.forAddress(app, peer.address) ?: return@mapNotNull null
                val mode = LanAgentTransfer.transferMode(route, peer, agentId)
                if (mode.synchronize) peer to mode.runtimeRole else null
            }
            if (matching.isEmpty()) {
                val gateway = Python.getInstance().getModule("start_gateway")
                val changed = gateway.callAttr("change_runtime_role", app.filesDir.absolutePath, "local").toBoolean()
                if (changed) check(gateway.callAttr("wait_until_ready", 15.0).toBoolean())
                _activeLocally.value = true
                if (writing && owner != null) offlineEdits.edit().putBoolean(agentId, true).apply()
                return@withContext changed
            }
            val otherMasters = matching.filter { (_, state) -> state == "master" || state == "local" }
            val unavailable = app.getString(R.string.archive_lan_owner_unavailable)
            if (otherMasters.size > 1 || otherMasters.any { (peer, _) -> peer.id != owner }) {
                throw ActiveDeviceUnavailable(unavailable)
            }
            if (role == "master") {
                _activeLocally.value = false
                return@withContext false
            }
            if (owner == localId && otherMasters.isEmpty()
                && matching.all { (_, state) -> state == "passive" }) {
                val gateway = Python.getInstance().getModule("start_gateway")
                val changed = gateway.callAttr("change_runtime_role", app.filesDir.absolutePath, "network").toBoolean()
                if (changed) check(gateway.callAttr("wait_until_ready", 15.0).toBoolean())
                _activeLocally.value = false
                return@withContext changed
            }
            val peer = matching.firstOrNull { (peer, _) -> peer.id == owner }?.first
                ?: throw ActiveDeviceUnavailable(unavailable)
            val route = LanAgentTransfer.forAddress(app, peer.address)
                ?: throw ActiveDeviceUnavailable(unavailable)
            receiveAgentLocked(route, peer, agentId, roleOnly = offlineEdits.getBoolean(agentId, false))
        }
    }

    suspend fun receiveAgent(wifi: LanAgentTransfer.Wifi, peer: LanAgentTransfer.Peer, agentId: String): Boolean =
        chatHandoff.withLock {
            withContext(Dispatchers.IO) { receiveAgentLocked(wifi, peer, agentId) }
        }

    private suspend fun receiveAgentLocked(wifi: LanAgentTransfer.Wifi, peer: LanAgentTransfer.Peer, agentId: String, roleOnly: Boolean = false): Boolean {
        val python = Python.getInstance()
        val sync = python.getModule("agent_sync_android")
        LanAgentTransfer.exchangeFamily(app, wifi, peer)
        val request = LanAgentTransfer.databaseRequest(wifi, peer)
        val executable = java.io.File(app.applicationInfo.nativeLibraryDir, "libsqlite_rsync.so")
        _chatHandoffRunning.value = true
        try {
            check(sync.callAttr("receive", app.filesDir.absolutePath, executable.absolutePath,
                wifi.address, peer.address, wifi.port, LanAgentTransfer.id(), peer.id, request,
                listenerBridge, RemoteCredentialCodec(), roleOnly).toBoolean())
            offlineEdits.edit().remove(agentId).apply()
            _activeLocally.value = false
            val gateway = python.getModule("start_gateway")
            check(gateway.callAttr("wait_until_ready", 15.0).toBoolean())
            val ready = withTimeoutOrNull(15_000) {
                while (!chatWebSocketReady()) delay(200)
                true
            }
            if (ready != true) throw java.io.IOException(app.getString(R.string.voice_gateway_unavailable))
            return true
        } finally {
            _chatHandoffRunning.value = false
        }
    }

    private fun chatWebSocketReady(): Boolean {
        val ports = (app as AiLampApplication).gatewayPorts
        val connection = java.net.URL("http://127.0.0.1:${ports.health}/health")
            .openConnection() as java.net.HttpURLConnection
        connection.connectTimeout = 800
        connection.readTimeout = 800
        return try {
            val health = connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
            health.optBoolean("ready") || health.optString("websocket") == "running"
        } catch (_: java.io.IOException) {
            false
        } catch (_: org.json.JSONException) {
            false
        } finally {
            connection.disconnect()
        }
    }

    suspend fun decide(id: String, allowed: Boolean, block: Boolean): Boolean = withContext(Dispatchers.IO) {
        try {
            module().callAttr("decide", id, allowed, block).toBoolean()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }

    private fun readPaired(): List<LanAgentTransfer.Peer> = runCatching {
        val records = JSONObject(java.io.File(app.noBackupFilesDir, "lan-transfer-peers.json").readText())
        records.keys().asSequence().map { id ->
            val record = records.optJSONObject(id)
            LanAgentTransfer.Peer(record?.optString("address").orEmpty(),
                record?.optString("name") ?: records.optString(id), id)
        }.toList()
    }.getOrDefault(emptyList())

    suspend fun remember(peer: LanAgentTransfer.Peer): Boolean = withContext(Dispatchers.IO) {
        module().callAttr("remember", peer.id, peer.name, peer.address).toBoolean()
    }

    suspend fun updatePeerAddress(peer: LanAgentTransfer.Peer): Unit = withContext(Dispatchers.IO) {
        try {
            if (module().callAttr("update_peer_address", peer.id, peer.address).toBoolean()) {
                paired.value = readPaired()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            android.util.Log.w("AI-Lamp", "Could not save LAN peer address", error)
        }
    }

    suspend fun forget(id: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val result = module().callAttr("forget", app.filesDir.absolutePath, id).toBoolean()
            paired.value = readPaired()
            result
        } catch (_: Exception) {
            false
        }
    }

    suspend fun offerState(id: String, state: String): Boolean = withContext(Dispatchers.IO) {
        module().callAttr("offer_state", id, state).toBoolean()
    }

    private fun module() = Python.getInstance().getModule("lan_transfer")

    private fun showPairing(status: JSONObject?) {
        val activity = foreground as? androidx.appcompat.app.AppCompatActivity ?: return
        if (activity.isFinishing || activity.isDestroyed || pairingDialog != null) return
        val offer = status?.optJSONArray("offers")?.optJSONObject(0)
        if (activity !is LanTransferActivity && offer != null && offer.optString("id") != lastOfferShown) {
            lastOfferShown = offer.optString("id")
            val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.archive_lan_screen_title)
                .setMessage(activity.getString(R.string.archive_lan_offer_received, offer.optString("name")))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.archive_lan_continue) { _, _ ->
                    if (activity is MainActivity) activity.openLanTransferScreen()
                    else activity.startActivity(android.content.Intent(activity, LanTransferActivity::class.java))
                }.create()
            pairingDialog = dialog
            dialog.setOnDismissListener { if (pairingDialog === dialog) pairingDialog = null }
            dialog.show()
            return
        }
        if (activity !is LanTransferActivity) return
        val request = status?.optJSONArray("pending")?.optJSONObject(0) ?: return
        val name = request.optString("name")
        val address = request.optString("address")
        fun respond(allowed: Boolean, block: Boolean = false) {
            scope.launch {
                if (!decide(request.getString("id"), allowed, block) && foreground === activity) {
                    android.widget.Toast.makeText(activity, R.string.archive_lan_failed,
                        android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.archive_lan_stage_pair)
            .setMessage(activity.getString(R.string.archive_lan_pair_request, name, address))
            .setNeutralButton(R.string.archive_lan_pair_block) { _, _ -> respond(false, block = true) }
            .setNegativeButton(R.string.remote_mail_reject) { _, _ -> respond(false) }
            .setPositiveButton(R.string.archive_lan_allow) { _, _ -> respond(true) }
            .setCancelable(false)
            .create()
        pairingDialog = dialog
        dialog.setOnDismissListener { if (pairingDialog === dialog) pairingDialog = null }
        dialog.show()
    }

    private fun updateScreenWake() {
        val target = foreground?.takeIf { sending }
        if (keptAwake === target) return
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        keptAwake?.window?.clearFlags(flag)
        keptAwake = null
        if (target != null && target.window.attributes.flags and flag == 0) {
            target.window.addFlags(flag)
            keptAwake = target
        }
    }

    override fun onActivityResumed(activity: Activity) {
        foreground = activity
        (app as AiLampApplication).let {
            it.trustedWifi.refreshSsid()
            it.refreshLanAccess()
        }
        updateScreenWake()
    }

    override fun onActivityPaused(activity: Activity) {
        if (foreground === activity) {
            foreground = null
            updateScreenWake()
            pairingDialog?.dismiss()
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
