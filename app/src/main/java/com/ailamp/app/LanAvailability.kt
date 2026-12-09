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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Advertises the agent while the app process is alive on an explicitly saved Wi-Fi network. */
internal class LanAvailability(private val app: Application) : Application.ActivityLifecycleCallbacks {
    enum class State { NO_NETWORKS, OUTSIDE_HOME, STARTING, AVAILABLE, FAILED }

    val state = MutableStateFlow(State.NO_NETWORKS)
    val paired = MutableStateFlow(emptyList<LanAgentTransfer.Peer>())
    val requests = MutableStateFlow(emptyList<JSONObject>())
    val offers = MutableStateFlow(emptyList<JSONObject>())
    @Volatile private var foreground: Activity? = null
    @Volatile private var agentStopped = false
    private var sending = false
    private var keptAwake: Activity? = null
    private val main = Handler(Looper.getMainLooper())
    private val transferWakeLock by lazy {
        app.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AI-Lamp:lan-transfer")
            .apply { setReferenceCounted(false) }
    }
    private val listenerBridge = LanSigningIdentity { active ->
        main.post {
            sending = active
            if (active) transferWakeLock.acquire(60 * 60 * 1000L)
            else if (transferWakeLock.isHeld) transferWakeLock.release()
            updateScreenWake()
        }
    }
    private var pairingDialog: AlertDialog? = null
    private var lastOfferShown = ""
    private val scope = CoroutineScope(Dispatchers.Main)
    private var activeWifi: LanAgentTransfer.Wifi? = null
    private var knownNetwork: android.net.Network? = null
    private var knownSsid: String? = null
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

    fun setAgentStopped(stopped: Boolean) {
        agentStopped = stopped
    }

    private fun refresh(): JSONObject? {
        try {
            val names = LanAgentTransfer.homeNetworks(app)
            val wifi = LanAgentTransfer.wifi(app)
            if (wifi?.network != knownNetwork) {
                knownNetwork = wifi?.network
                knownSsid = null
            }
            val ssid = wifi?.let { LanAgentTransfer.ssid(app, it) }
            if (ssid != null || foreground != null) knownSsid = ssid
            // Wi-Fi identity can be redacted in the background. Reuse it only on the same live network.
            val allowed = !agentStopped && wifi != null && knownSsid in names
            if (activeWifi != null && (!allowed || activeWifi != wifi)) {
                module().callAttr("stop")
                activeWifi = null
            }
            if (!allowed) {
                retryAt = 0
                state.value = if (names.isEmpty()) State.NO_NETWORKS else State.OUTSIDE_HOME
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
                check(module().callAttr("start", app.filesDir.absolutePath, app.cacheDir.absolutePath,
                    wifi.address, wifi.prefix, wifi.port, android.os.Build.MODEL, LanAgentTransfer.id(), listenerBridge,
                    RemoteCredentialCodec()).toBoolean())
                activeWifi = wifi
            }
            state.value = State.AVAILABLE
            return JSONObject(module().callAttr("status").toString())
        } catch (error: Exception) {
            if (state.value != State.FAILED) android.util.Log.w("AI-Lamp", "LAN listener failed", error)
            retryAt = android.os.SystemClock.elapsedRealtime() + 3000
            state.value = State.FAILED
            return null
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
