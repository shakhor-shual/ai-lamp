package com.ailamp.app

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import com.chaquo.python.Python
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.Inet4Address

internal class LanWebAccess(private val app: AiLampApplication) {
    data class Status(val url: String? = null, val failed: Boolean = false)
    private data class Binding(
        val network: Network?, val address: String, val prefixLength: Int, val upstreamPort: Int,
        val allowBrowser: Boolean,
    )

    private val preferences = app.getSharedPreferences("lan_web_access", 0)
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val updates = Channel<Unit>(Channel.CONFLATED)
    private val mutableStatus = MutableStateFlow(Status())
    val status = mutableStatus.asStateFlow()
    fun localAddress(): String? = privateBinding()?.address
    @Volatile var enabled = preferences.getBoolean("enabled", false)
        private set
    @Volatile var allowBrowser = preferences.getBoolean("allow_browser", false)
        private set
    private var observing = false
    @Volatile private var wireGuardAccess = false
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refresh()
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = refresh()
    }

    init {
        preferences.edit().remove("password").apply()
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            var bound: Binding? = null
            for (event in updates) {
                try {
                    val target = desiredBinding()
                    if (target == bound && !mutableStatus.value.failed) continue
                    mutableStatus.value = Status()
                    if (target == null) {
                        if (Python.isStarted()) Python.getInstance().getModule("lan_web_proxy").callAttr("configure")
                        bound = null
                    } else {
                        AgentBackgroundService.initializePython(app)
                        app.remoteAgentManagement.initialize()
                        val url = Python.getInstance().getModule("lan_web_proxy").callAttr(
                            "configure", target.address, target.prefixLength, target.upstreamPort, PORT, target.allowBrowser,
                        ).toString()
                        bound = target
                        if (desiredBinding() == target) mutableStatus.value = Status(url = url)
                        else refresh()
                    }
                } catch (error: Exception) {
                    android.util.Log.w("AILampLanWeb", "Could not configure LAN WebUI", error)
                    bound = null
                    mutableStatus.value = Status(failed = true)
                }
            }
        }
        observeNetwork()
        refresh()
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        preferences.edit().putBoolean("enabled", value).apply()
        observeNetwork()
        refresh()
    }

    fun setWireGuardAccess(active: Boolean) {
        wireGuardAccess = active
        refresh()
    }

    fun setBrowserAllowed(value: Boolean) {
        allowBrowser = value
        preferences.edit().putBoolean("allow_browser", value).apply()
        refresh()
    }

    private fun desiredBinding(): Binding? = when {
        wireGuardAccess -> Binding(null, AgentWireGuard.SERVER_IP, 24, app.gatewayPorts.webUi, allowBrowser = true)
        enabled -> privateBinding()
        else -> null
    }

    private fun observeNetwork() {
        if (enabled == observing || connectivity == null) return
        if (enabled) connectivity.registerDefaultNetworkCallback(callback)
        else connectivity.unregisterNetworkCallback(callback)
        observing = enabled
    }

    private fun refresh() {
        updates.trySend(Unit)
    }

    private fun privateBinding(): Binding? {
        val manager = connectivity ?: return null
        val network = manager.activeNetwork ?: return null
        val caps = manager.getNetworkCapabilities(network) ?: return null
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            !(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
              caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) return null
        return manager.getLinkProperties(network)?.linkAddresses?.firstNotNullOfOrNull { link ->
            val address = link.address as? Inet4Address ?: return@firstNotNullOfOrNull null
            val bytes = address.address
            val first = bytes[0].toInt() and 255
            val second = bytes[1].toInt() and 255
            val privatePrefix = when {
                first == 10 -> 8
                first == 172 && second in 16..31 -> 12
                first == 192 && second == 168 -> 16
                else -> return@firstNotNullOfOrNull null
            }
            if (link.prefixLength < privatePrefix) return@firstNotNullOfOrNull null
            Binding(network, address.hostAddress ?: return@firstNotNullOfOrNull null,
                link.prefixLength, app.gatewayPorts.webUi, allowBrowser)
        }
    }

    companion object {
        private const val PORT = 8768
    }
}
