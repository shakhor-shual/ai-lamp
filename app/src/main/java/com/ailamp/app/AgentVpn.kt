package com.ailamp.app

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.chaquo.python.Python
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import vn.unlimit.softether.model.AuthMethod
import vn.unlimit.softether.model.Route
import vn.unlimit.softether.SoftEtherVpnService
import vn.unlimit.softether.model.ConnectionConfig
import java.text.DateFormat
import java.util.Date

internal object AgentVpn {
    private val entries = ArrayDeque<String>()
    private val listeners = mutableSetOf<() -> Unit>()
    private var observing = false
    private var state = SoftEtherVpnService.STATE_DISCONNECTED
    private var profileName = ""
    private var udpRequested = false
    private var udpActive = false

    fun udpLabel(context: Context): String = context.getString(when {
        !udpRequested -> R.string.remote_vpn_udp_disabled
        udpActive && connected -> R.string.remote_vpn_udp_active
        connected -> R.string.remote_vpn_udp_inactive
        else -> R.string.remote_vpn_udp_waiting
    })

    val connected: Boolean get() = state == SoftEtherVpnService.STATE_CONNECTED
    val failed: Boolean get() = state == SoftEtherVpnService.STATE_ERROR

    suspend fun manage(context: Context, operation: String, data: JSONObject = JSONObject()): JSONObject =
        withContext(Dispatchers.IO) {
            runCatching {
                val module = Python.getInstance().getModule("remote_connections")
                JSONObject(module.callAttr("manage", context.filesDir.absolutePath, operation,
                    data.toString(), RemoteCredentialCodec()).toString())
            }.getOrElse { JSONObject().put("status", "unavailable") }
        }

    fun preferredProfile(context: Context): String =
        context.getSharedPreferences("vpn_ui", Context.MODE_PRIVATE).getString("preferred_profile", "").orEmpty()

    fun selectProfile(context: Context, id: String) {
        context.getSharedPreferences("vpn_ui", Context.MODE_PRIVATE).edit().putString("preferred_profile", id).apply()
    }

    fun isConfigured(profile: JSONObject): Boolean {
        val settings = profile.optJSONObject("settings") ?: return false
        val slots = profile.optJSONArray("slots") ?: return false
        return profile.optString("kind") == "vpn" &&
            listOf("host", "port", "hub", "username", "routes").all { settings.optString(it).isNotBlank() } &&
            (0 until slots.length()).any { slots.optString(it) == "password" }
    }

    fun config(context: Context, settings: JSONObject, password: String, name: String): ConnectionConfig =
        ConnectionConfig(
            serverHost = settings.getString("host"),
            serverPort = settings.getString("port").toInt(),
            username = settings.getString("username"),
            password = password,
            virtualHub = settings.getString("hub"),
            sessionName = name,
            routes = settings.getString("routes").split(' ').map {
                val (ip, bits) = it.split('/')
                Route(ip, bits.toInt())
            },
            routesV6 = emptyList(),
            useTcp = !settings.optBoolean("udp_acceleration"),
            authMethod = AuthMethod.PASSWORD,
            clientProductName = context.getString(R.string.app_name)
        )

    val active: Boolean
        get() = state != SoftEtherVpnService.STATE_DISCONNECTED && state != SoftEtherVpnService.STATE_ERROR

    fun observe(listener: () -> Unit) {
        listeners.add(listener)
        if (!observing) {
            observing = true
            SoftEtherVpnService.addTrafficListener { snapshot ->
                if (udpActive != snapshot.udpAccelerationActive) {
                    udpActive = snapshot.udpAccelerationActive
                    notifyObservers()
                }
            }
            SoftEtherVpnService.addStateListener { next, address ->
                if (state != next) {
                    state = next
                    val text = next.replace('_', ' ').lowercase()
                    val detail = when (next) {
                        SoftEtherVpnService.STATE_CONNECTED -> address
                        SoftEtherVpnService.STATE_ERROR -> SoftEtherVpnService.lastError.orEmpty()
                        else -> ""
                    }
                    addEntry(listOf(text, detail).filter(String::isNotBlank).joinToString(" — "))
                    notifyObservers()
                }
            }
        }
        listener()
    }

    fun remove(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun start(context: Context, config: ConnectionConfig, pin: String, reconnect: Boolean) {
        if ((context.applicationContext as AiLampApplication).wireGuard.activeMode.value != null) {
            android.widget.Toast.makeText(context, R.string.wireguard_stop_first, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (active) return
        profileName = config.sessionName
        udpRequested = !config.useTcp
        udpActive = false
        entries.clear()
        state = SoftEtherVpnService.STATE_CONNECTING
        addEntry(config.serverHost + ":" + config.serverPort + " / " + config.virtualHub)
        try {
            SoftEtherVpnService.notificationTargetActivity = MainActivity::class.java
            ContextCompat.startForegroundService(context, Intent(context, SoftEtherVpnService::class.java)
                .setAction(SoftEtherVpnService.ACTION_CONNECT)
                .putExtra(SoftEtherVpnService.EXTRA_CONFIG, config)
                .putExtra(SoftEtherVpnService.EXTRA_PIN, pin)
                .putExtra(SoftEtherVpnService.EXTRA_RECONNECT, reconnect))
        } catch (_: IllegalStateException) {
            state = SoftEtherVpnService.STATE_ERROR
            addEntry(context.getString(R.string.remote_vpn_failed))
        } catch (_: SecurityException) {
            state = SoftEtherVpnService.STATE_ERROR
            addEntry(context.getString(R.string.remote_vpn_failed))
        }
        notifyObservers()
    }

    fun stop(context: Context) {
        context.startService(Intent(context, SoftEtherVpnService::class.java)
            .setAction(SoftEtherVpnService.ACTION_DISCONNECT))
    }

    fun label(context: Context): String {
        val label = context.getString(when (state) {
            SoftEtherVpnService.STATE_CONNECTED -> R.string.remote_vpn_connected
            SoftEtherVpnService.STATE_RECONNECTING -> R.string.remote_vpn_retrying
            SoftEtherVpnService.STATE_DISCONNECTED -> R.string.remote_vpn_disconnected
            SoftEtherVpnService.STATE_ERROR -> R.string.remote_vpn_failed
            else -> R.string.remote_vpn_connecting
        })
        return if (profileName.isBlank()) label else "$label · $profileName"
    }

    fun journal() = entries.joinToString("\n")

    private fun addEntry(message: String) {
        if (entries.size == 50) entries.removeFirst()
        entries.addLast(DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date()) + "  " + message)
    }

    private fun notifyObservers() = listeners.toList().forEach { it() }
}
